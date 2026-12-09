package net.aulcolonies.integration.fabric;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.serialization.Codec;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.SiteCheck;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageNames;
import net.aulcolonies.village.VillageTier;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Дом игрока и налог (P8). Деньги — настоящие изумруды в сундуках склада: положенные игроком изумруды зачисляются на его
 * счёт в этой деревне (вложение {@code aul_colonies:account}, см. {@link VillageReputation}), а покупка и налог списываются
 * со счёта, не перемещая предметы. Купить можно дом, построенный модом (с меткой постройки), стоя внутри:
 * {@code /aul house buy}; цена — {@link #PRICE_PER_BED} изумрудов за кровать. Раз в {@link #TAX_DAYS} игровых дней налог —
 * кровать × (1 + номер уровня поселения); не хватает на счёте — дом через игровой день возвращается деревне.
 */
public final class PlayerHousing {
    public static final int PRICE_PER_BED = 8;
    public static final int TAX_DAYS = 7;
    public static final AttachmentType<Map<String, Integer>> ACCOUNT = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "account"),
            builder -> builder.persistent(Codec.unboundedMap(Codec.STRING, Codec.INT)).copyOnDeath());
    static final String OWNER = BuildingMarkers.TAG + ".owner.";
    static final String PAID = BuildingMarkers.TAG + ".paid.";
    static final String OVERDUE = BuildingMarkers.TAG + ".overdue";
    private static final int CHECK_TICKS = 1200;
    private static int ticks;

    private PlayerHousing() {}

    /** Регистрирует тип вложения до загрузки миров. */
    public static void initialize() {}

    public static int balance(ServerPlayer player, VillageId village) {
        return player.getAttachedOrElse(ACCOUNT, Map.of()).getOrDefault(village.value().toString(), 0);
    }

    /** Изменение счёта; не уходит ниже нуля. Возвращает новое значение. */
    public static int adjust(ServerPlayer player, VillageId village, int delta) {
        var account = new HashMap<>(player.getAttachedOrElse(ACCOUNT, Map.of()));
        int next = Math.max(0, account.getOrDefault(village.value().toString(), 0) + delta);
        account.put(village.value().toString(), next);
        player.setAttached(ACCOUNT, Map.copyOf(account));
        return next;
    }

    public static void register(ModBootstrap bootstrap) {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks % CHECK_TICKS == 0) taxes(bootstrap, server);
        });
    }

    public static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        return Commands.literal("house")
                .then(Commands.literal("buy").executes(context -> buy(context.getSource(), bootstrap)))
                .then(Commands.literal("info").executes(context -> info(context.getSource(), bootstrap)));
    }

    private record Here(Village village, BuildingMarkers.Building building, int beds) {}

    /** Дом мода, внутри которого стоит игрок. */
    private static Optional<Here> here(ServerPlayer player, ModBootstrap bootstrap) {
        var session = bootstrap.session(player.level().getServer());
        if (session.isEmpty() || !(player.level() instanceof ServerLevel level)) return Optional.empty();
        var library = BlueprintLibrary.load(level.getServer().getResourceManager());
        var pos = player.blockPosition();
        for (var village : session.get().villages().villages()) {
            if (!village.center().dimension().equals(level.dimension().identifier().toString())
                    || !CitizenController.inside(village, pos.getX(), pos.getZ())) continue;
            for (var building : BuildingMarkers.of(level, village)) {
                var blueprint = library.find(building.blueprint());
                if (blueprint == null) continue;
                var size = SiteCheck.bounds(blueprint.blueprint(), building.transform()).max();
                var origin = building.origin();
                if (pos.getX() >= origin.getX() && pos.getX() <= origin.getX() + size.x() && pos.getZ() >= origin.getZ()
                        && pos.getZ() <= origin.getZ() + size.z() && pos.getY() >= origin.getY() && pos.getY() <= origin.getY() + size.y()) {
                    return Optional.of(new Here(village, building, VillageDevelopment.beds(blueprint)));
                }
            }
        }
        return Optional.empty();
    }

    static Optional<String> owner(BuildingMarkers.Building building) {
        return building.marker().getTags().stream().filter(tag -> tag.startsWith(OWNER)).map(tag -> tag.substring(OWNER.length())).findFirst();
    }

    private static int buy(CommandSourceStack source, ModBootstrap bootstrap) {
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            source.sendFailure(Component.literal("AUL Colonies: купить дом может только игрок."));
            return 0;
        }
        var here = here(player, bootstrap);
        if (here.isEmpty()) {
            source.sendFailure(Component.literal(PlayerText.t(player, "AUL Colonies: встаньте внутри дома, построенного деревней.",
                    "AUL Colonies: stand inside a house built by the village.")));
            return 0;
        }
        var house = here.get();
        var name = PlayerText.village(player, house.village().id());
        if (owner(house.building()).isPresent()) {
            source.sendFailure(Component.literal(name + PlayerText.t(player, ": у этого дома уже есть хозяин.", ": this house already has an owner.")));
            return 0;
        }
        if (!net.aulcolonies.village.Reputation.trades(VillageReputation.get(player, house.village().id()))) {
            source.sendFailure(Component.literal(name + PlayerText.t(player, ": деревня не продаёт дома изгоям.", ": the village does not sell houses to outcasts.")));
            return 0;
        }
        int price = Math.max(1, house.beds()) * PRICE_PER_BED;
        int balance = balance(player, house.village().id());
        if (balance < price) {
            source.sendFailure(Component.literal(name + PlayerText.t(player, ": дом стоит " + price + " изумрудов, на вашем счёте " + balance
                    + ". Положите изумруды в сундук склада — они зачисляются на счёт.", ": the house costs " + price + " emeralds, your balance is "
                    + balance + ". Put emeralds into a warehouse chest to credit your account.")));
            return 0;
        }
        adjust(player, house.village().id(), -price);
        var marker = house.building().marker();
        marker.addTag(OWNER + player.getUUID());
        marker.addTag(PAID + day(player.level().getGameTime()));
        source.sendSuccess(() -> Component.literal(name + PlayerText.t(player, ": дом ваш за " + price + " изумрудов. Налог раз в " + TAX_DAYS
                + " дней списывается со счёта.", ": the house is yours for " + price + " emeralds. Tax is charged every " + TAX_DAYS + " days."))
                .withStyle(ChatFormatting.GREEN), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int info(CommandSourceStack source, ModBootstrap bootstrap) {
        if (!(source.getEntity() instanceof ServerPlayer player)) return 0;
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty() || !(player.level() instanceof ServerLevel level)) return 0;
        var found = false;
        for (var village : session.get().villages().villages()) {
            int balance = balance(player, village.id());
            long houses = village.center().dimension().equals(level.dimension().identifier().toString())
                    ? BuildingMarkers.of(level, village).stream().filter(b -> owner(b).filter(player.getStringUUID()::equals).isPresent()).count() : 0;
            if (balance == 0 && houses == 0) continue;
            found = true;
            source.sendSuccess(() -> Component.literal(PlayerText.village(player, village.id()) + PlayerText.t(player,
                    ": счёт " + balance + " изумрудов, домов " + houses, ": balance " + balance + " emeralds, houses " + houses)), false);
        }
        if (!found) source.sendSuccess(() -> Component.literal(PlayerText.t(player, "AUL Colonies: ни счетов, ни домов в деревнях пока нет.",
                "AUL Colonies: no village accounts or houses yet.")), false);
        return Command.SINGLE_SUCCESS;
    }

    static long day(long gameTime) { return gameTime / 24000; }

    /** Испорченный тег метки не должен ронять тик сервера: такие значения пропускаются. */
    private static java.util.UUID uuid(String value) {
        try {
            return java.util.UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static long number(String value, long fallback) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Налог с домов онлайн-игроков в загруженных деревнях: раз в {@link #TAX_DAYS} дней; долг больше дня — дом уходит деревне. */
    private static void taxes(ModBootstrap bootstrap, MinecraftServer server) {
        var session = bootstrap.session(server);
        if (session.isEmpty()) return;
        for (var village : session.get().villages().villages()) {
            var level = CitizenController.level(server, village);
            if (level == null) continue;
            long today = day(level.getGameTime());
            int residents = -1;
            for (var building : BuildingMarkers.of(level, village)) {
                var owner = owner(building);
                if (owner.isEmpty()) continue;
                var ownerId = uuid(owner.get());
                var player = ownerId == null ? null : server.getPlayerList().getPlayer(ownerId);
                if (player == null) continue;
                var marker = building.marker();
                long paid = marker.getTags().stream().filter(tag -> tag.startsWith(PAID)).mapToLong(tag -> number(tag.substring(PAID.length()), today))
                        .max().orElse(today);
                if (today - paid < TAX_DAYS) continue;
                if (residents < 0) residents = CitizenController.residents(level, village).size();
                var library = BlueprintLibrary.load(server.getResourceManager());
                var blueprint = library.find(building.blueprint());
                int beds = blueprint == null ? 1 : Math.max(1, VillageDevelopment.beds(blueprint));
                int tax = beds * (1 + VillageTier.of(residents, BuildingMarkers.of(level, village).size()).ordinal());
                var name = PlayerText.village(player, village.id());
                if (balance(player, village.id()) >= tax) {
                    adjust(player, village.id(), -tax);
                    marker.getTags().removeIf(tag -> tag.startsWith(PAID) || tag.equals(OVERDUE));
                    marker.addTag(PAID + today);
                    player.sendSystemMessage(Component.literal(name + PlayerText.t(player, ": налог за дом " + tax + " изумрудов списан со счёта.",
                            ": house tax of " + tax + " emeralds charged.")).withStyle(ChatFormatting.GRAY));
                } else if (!marker.getTags().contains(OVERDUE)) {
                    marker.addTag(OVERDUE);
                    player.sendSystemMessage(Component.literal(name + PlayerText.t(player, ": налог за дом " + tax
                            + " изумрудов, на счёте мало. Пополните счёт в течение дня, иначе дом вернётся деревне.", ": house tax is " + tax
                            + " emeralds, your balance is too low. Top it up within a day or the house returns to the village."))
                            .withStyle(ChatFormatting.GOLD));
                } else if (today - paid >= TAX_DAYS + 1) {
                    marker.getTags().removeIf(tag -> tag.startsWith(OWNER) || tag.startsWith(PAID) || tag.equals(OVERDUE));
                    player.sendSystemMessage(Component.literal(name + PlayerText.t(player, ": налог не уплачен — дом вернулся деревне.",
                            ": tax unpaid — the house returned to the village.")).withStyle(ChatFormatting.RED));
                }
            }
        }
    }
}
