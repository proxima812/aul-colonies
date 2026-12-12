package net.aulcolonies.integration.fabric;

import com.mojang.brigadier.Command;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.governance.Faction;
import net.aulcolonies.governance.OfficePowers;
import net.aulcolonies.governance.State;
import net.aulcolonies.governance.States;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.village.VillageNames;
import net.aulcolonies.village.VillageState;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Optional;
import java.util.UUID;

/**
 * Фракции в игре (G16): цвет и имя государства или одиночного поселения. Записи фракций лежат в том же вложении мира
 * {@code aul_colonies:states}, что и реестр государств ({@link VillageStates}), ключ — {@link States#factionId}.
 *
 * <p>Цвет выбирается при первом обходе жителей поселения ({@link #ensure}) и сохраняется: начальный по UUID фракции, затем
 * первый, которого нет у уже окрашенных соседей в {@link Faction#NEIGHBOUR_DISTANCE} блоках. Тег жителя получает строку с именем
 * фракции её цветом ({@link #tag}); сводка у колокола и строка при входе на территорию называют фракцию. Переименовать может
 * раис-игрок государства, мэр-игрок одиночной деревни ({@link OfficePowers.Power#FACTION}) или оператор:
 * {@code /aul faction name <имя>}. Серверный поток.
 */
public final class VillageFactions {
    /** Ключ перевода строки фракции в теге: ru_ru — {@code %1$s} (кириллица), иначе {@code %2$s} (латиница). */
    public static final String NAME_KEY = "faction.aul_colonies.name";

    private VillageFactions() {}

    /** Фракция поселения: сохранённая или ещё не окрашенная (цвет по UUID, без имени). */
    public static Faction of(States registry, UUID village) {
        var id = registry.factionId(village);
        return registry.faction(id).orElseGet(() -> new Faction(id, Faction.initial(id), Optional.empty()));
    }

    public static Faction of(MinecraftServer server, VillageId village) {
        return of(VillageStates.read(server), village.value());
    }

    /**
     * Цвет фракции поселения, если она ещё не окрашена: начальный по UUID или следующий, которого нет у окрашенных соседей
     * (поселения других фракций в том же измерении, центр не дальше {@link Faction#NEIGHBOUR_DISTANCE} от любого поселения этой
     * фракции). Запись появляется один раз и дальше не меняется.
     */
    static void ensure(MinecraftServer server, VillageManager villages, Village village) {
        if (!villages.writable()) return;
        var before = VillageStates.read(server);
        var id = before.factionId(village.id().value());
        if (before.faction(id).isPresent() || before.factions().size() >= States.MAX_FACTIONS) return;
        var side = before.side(village.id().value());
        var own = new ArrayList<Village>();
        for (var member : side) villages.find(new VillageId(member)).ifPresent(own::add);
        if (own.isEmpty()) own.add(village);
        var taken = EnumSet.noneOf(Faction.Color.class);
        long reach = (long) Faction.NEIGHBOUR_DISTANCE * Faction.NEIGHBOUR_DISTANCE;
        for (var other : villages.villages()) {
            if (other.state() != VillageState.ACTIVE || side.contains(other.id().value())) continue;
            boolean near = false;
            for (var mine : own) {
                if (!mine.center().dimension().equals(other.center().dimension())) continue;
                long dx = (long) other.center().x() - mine.center().x(), dz = (long) other.center().z() - mine.center().z();
                if (dx * dx + dz * dz <= reach) { near = true; break; }
            }
            if (near) before.faction(before.factionId(other.id().value())).ifPresent(faction -> taken.add(faction.color()));
        }
        var faction = new Faction(id, Faction.pick(id, taken), Optional.empty());
        VillageStates.write(server, before, before.with(faction));
        ModConstants.LOGGER.info("[AUL Colonies] Faction {} of village {}: color {} (neighbours {})", id, village.id().value(),
                faction.color(), taken);
    }

    // ---- Текст ----

    /** Поселение, по которому фракция называется без своего имени: столица государства или само одиночное поселение. */
    private static VillageId namesake(States registry, UUID village) {
        return new VillageId(registry.of(village).map(State::capital).orElse(village));
    }

    /** Имя фракции поселения на языке игрока, в кавычках для имени по поселению. */
    public static String name(Entity viewer, States registry, UUID village) {
        var faction = of(registry, village);
        return faction.name().orElseGet(() -> PlayerText.village(viewer, namesake(registry, village)));
    }

    /** Имя фракции её цветом для чата. */
    public static MutableComponent title(Entity viewer, States registry, UUID village) {
        var faction = of(registry, village);
        return Component.literal(name(viewer, registry, village)).withStyle(Style.EMPTY.withColor(TextColor.fromRgb(faction.color().rgb())));
    }

    /**
     * Строка тега жителя: имя фракции его домашнего поселения её цветом. Имя по поселению — переводимая строка с кириллицей и
     * латиницей (клиент без мода видит латиницу), имя от главы — как введено. Без домашнего поселения — пусто.
     */
    public static Optional<Component> tag(MinecraftServer server, Villager villager) {
        var home = CitizenRoles.home(villager);
        if (home.isEmpty()) return Optional.empty();
        var registry = VillageStates.read(server);
        var faction = of(registry, home.get().value());
        Component text = faction.name().<Component>map(Component::literal).orElseGet(() -> {
            var name = VillageNames.village(namesake(registry, home.get().value()));
            return Component.translatableWithFallback(NAME_KEY, "%2$s", name, VillageNames.latin(name));
        });
        return Optional.of(Component.empty().append(text).withStyle(Style.EMPTY.withColor(TextColor.fromRgb(faction.color().rgb()))));
    }

    /** Строка сводки у колокола: фракция, её цвет, кто может переименовать. */
    static Component summary(ServerPlayer viewer, MinecraftServer server, Village village) {
        var registry = VillageStates.read(server);
        var faction = of(registry, village.id().value());
        boolean state = registry.of(village.id().value()).isPresent();
        return Component.literal(PlayerText.t(viewer, "Фракция ", "Faction ")).withStyle(ChatFormatting.GRAY)
                .append(title(viewer, registry, village.id().value()))
                .append(Component.literal(PlayerText.t(viewer,
                        " — цвет " + faction.color().label(true) + (state ? ", фракция государства" : ", одиночная деревня")
                                + "; имя меняет " + (state ? "раис-игрок" : "мэр-игрок") + ": /aul faction name <имя>",
                        " — color " + faction.color().label(false) + (state ? ", the state's faction" : ", a lone village")
                                + "; the " + (state ? "player rais" : "player mayor") + " renames it: /aul faction name <name>"))
                        .withStyle(ChatFormatting.GRAY));
    }

    /**
     * Добавка к строке при входе на территорию (P2): имя фракции её цветом. У одиночной деревни без своего имени фракция
     * называется как деревня — тогда цветом фракции окрашивается само имя деревни.
     */
    static MutableComponent greeting(ServerPlayer viewer, MinecraftServer server, VillageId village) {
        var registry = VillageStates.read(server);
        var faction = of(registry, village.value());
        var style = Style.EMPTY.withColor(TextColor.fromRgb(faction.color().rgb()));
        var line = Component.literal(PlayerText.village(viewer, village));
        if (faction.name().isEmpty() && registry.of(village.value()).isEmpty()) return line.withStyle(style);
        return line.withStyle(ChatFormatting.GOLD).append(Component.literal(" · ").withStyle(ChatFormatting.WHITE))
                .append(Component.literal(name(viewer, registry, village.value())).withStyle(style));
    }

    // ---- Команды ----

    private static Optional<Village> standing(ServerPlayer player, ModBootstrap bootstrap) {
        var session = bootstrap.session(player.level().getServer());
        if (session.isEmpty() || !bootstrap.config().general().enabled()) {
            tell(player, ChatFormatting.RED, "AUL Colonies: серверная сессия ещё не запущена.", "AUL Colonies: the server session has not started yet.");
            return Optional.empty();
        }
        var village = session.get().villages().findContaining(new VillageLocation(player.level().dimension().identifier().toString(),
                player.getBlockX(), player.getBlockY(), player.getBlockZ())).filter(found -> found.state() == VillageState.ACTIVE);
        if (village.isEmpty()) tell(player, ChatFormatting.RED, "Встаньте на территорию деревни.", "Stand on a village's territory.");
        return village;
    }

    private static void tell(ServerPlayer player, ChatFormatting color, String ru, String en) {
        player.sendSystemMessage(Component.literal(PlayerText.t(player, ru, en)).withStyle(color));
    }

    /** {@code /aul faction}: фракция деревни, где стоит игрок, — имя, цвет, поселения, ключ и кто может переименовать. */
    public static int show(ServerPlayer player, ModBootstrap bootstrap) {
        var village = standing(player, bootstrap);
        if (village.isEmpty()) return 0;
        var server = player.level().getServer();
        var registry = VillageStates.read(server);
        var id = village.get().id().value();
        var faction = of(registry, id);
        var state = registry.of(id);
        player.sendSystemMessage(Component.literal(PlayerText.t(player, "Фракция ", "Faction ")).withStyle(ChatFormatting.GOLD)
                .append(title(player, registry, id))
                .append(Component.literal(PlayerText.t(player, " — цвет " + faction.color().label(true), " — color " + faction.color().label(false))
                        + (registry.faction(faction.id()).isPresent() ? "" : PlayerText.t(player, " (ещё не закреплён)", " (not fixed yet)"))
                        + "; id " + faction.id()).withStyle(ChatFormatting.GOLD)));
        var members = new ArrayList<String>();
        for (var member : registry.side(id)) members.add(PlayerText.village(player, new VillageId(member)));
        members.sort(String::compareTo);
        player.sendSystemMessage(Component.literal(state.map(value -> PlayerText.t(player,
                        "Фракция государства " + VillageStates.title(player, value) + ": " + String.join(", ", members),
                        "Faction of the state " + VillageStates.title(player, value) + ": " + String.join(", ", members)))
                .orElseGet(() -> PlayerText.t(player, "Одиночная деревня " + PlayerText.village(player, village.get().id()) + ".",
                        "A lone village " + PlayerText.village(player, village.get().id()) + "."))));
        tell(player, ChatFormatting.GRAY, "Имя фракции меняет " + (state.isPresent() ? "раис-игрок государства" : "мэр-игрок деревни")
                        + ": /aul faction name <имя> (до " + Faction.MAX_NAME + " символов), /aul faction name — вернуть имя по "
                        + (state.isPresent() ? "столице" : "деревне") + ". Цвет закрепляется при первом обходе и не повторяет цвет соседей.",
                "The " + (state.isPresent() ? "player rais of the state" : "player mayor of the village") + " renames the faction: /aul faction name <name> (up to "
                        + Faction.MAX_NAME + " characters); /aul faction name resets it to the " + (state.isPresent() ? "capital's" : "village's")
                        + " name. The color is fixed at the first census and differs from the neighbours'.");
        return Command.SINGLE_SUCCESS;
    }

    /**
     * {@code /aul faction name [имя]}: глава-игрок стороны — раис-игрок государства или мэр-игрок одиночной деревни — или
     * оператор ({@code operator}) задаёт имя фракции деревни, где стоит; без имени — имя по столице или по деревне.
     */
    public static int rename(ServerPlayer player, ModBootstrap bootstrap, String input, boolean operator) {
        var village = standing(player, bootstrap);
        if (village.isEmpty()) return 0;
        var server = player.level().getServer();
        var before = VillageStates.read(server);
        var id = village.get().id().value();
        var state = before.of(id);
        boolean head = state.isPresent()
                ? state.get().rais().filter(State.Rais::player).map(State.Rais::holder).filter(player.getUUID()::equals).isPresent()
                : player.level() instanceof ServerLevel level
                && OfficePowers.allows(VillageElections.playerMayor(level, village.get()), player.getUUID(), OfficePowers.Power.FACTION);
        if (!head && !operator) {
            tell(player, ChatFormatting.RED, state.isPresent()
                            ? "Имя фракции государства меняет раис-игрок; вы не раис государства " + VillageStates.title(player, state.get()) + "."
                            : "Имя фракции деревни меняет её мэр-игрок; вы не мэр " + PlayerText.village(player, village.get().id()) + ".",
                    state.isPresent()
                            ? "The state's faction is renamed by its player rais; you are not the rais of " + VillageStates.title(player, state.get()) + "."
                            : "The village's faction is renamed by its player mayor; you are not the mayor of " + PlayerText.village(player, village.get().id()) + ".");
            return 0;
        }
        var name = Faction.clean(input);
        if (input != null && !input.isBlank() && name.isEmpty()) {
            tell(player, ChatFormatting.RED, "Пустое имя.", "Empty name.");
            return 0;
        }
        var current = of(before, id);
        var after = before.with(current.withName(name));
        if (after == before && before.faction(current.id()).isEmpty()) {
            tell(player, ChatFormatting.RED, "Фракций в мире слишком много (" + States.MAX_FACTIONS + "): имя сохранить некуда.",
                    "Too many factions in the world (" + States.MAX_FACTIONS + "): the name cannot be saved.");
            return 0;
        }
        VillageStates.write(server, before, after);
        ModConstants.LOGGER.info("[AUL Colonies] Faction {} renamed to {} by {}", current.id(), name.orElse("<default>"), player.getUUID());
        player.sendSystemMessage(Component.literal(PlayerText.t(player, "Фракция теперь называется ", "The faction is now called "))
                .withStyle(ChatFormatting.GREEN).append(title(player, after, id))
                .append(Component.literal(PlayerText.t(player, ". Теги жителей обновятся при ближайшем обходе.", ". Resident tags update at the next census."))
                        .withStyle(ChatFormatting.GREEN)));
        return Command.SINGLE_SUCCESS;
    }
}
