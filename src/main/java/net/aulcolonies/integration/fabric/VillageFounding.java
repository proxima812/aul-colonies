package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.PlotPlanner;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.village.VillageTier;
import com.mojang.serialization.Codec;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.phys.AABB;

import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Основание дочерней деревни (P11). Раз в {@link #CHECK_TICKS} тиков деревня уровня «село» и выше без свободных кроватей
 * ({@link #ready}), у которой на складе есть свободный сундук, ищет место в {@link #DISTANCES} блоках по восьми направлениям:
 * все чанки вокруг загружены (без принудительной загрузки), центр вне всех территорий с запасом {@link #MARGIN}, под
 * {@link VillageDevelopment#BLUEPRINT} находится участок ({@link VillagePlots#select}). Новое поселение записывается в
 * реестр без колокола и с меткой {@link #FOUNDED} на чанке центра: мод опознаёт свои поселения по записи. Колокол приносит
 * игрок, вешает строитель ({@link BellWork}). Один свободный взрослый становится переселенцем
 * ({@link SettlerWork}: несёт сундук для склада), ещё один-два без роли идут следом с тегом переселения
 * ({@link VillageMigration}). Дальше поселение растёт само существующими механиками.
 *
 * <p>Состояния основания в памяти нет: идущее основание опознаётся по реестру — недавнее поселение рядом без склада
 * ({@link #pending}); переселенец в пути после рестарта подхватывается обходом {@link #ADOPT_TICKS}.
 */
public final class VillageFounding {
    public static final int CHECK_TICKS = 6000;
    private static final int ADOPT_TICKS = 400;
    /** Расстояния от центра родителя до центра нового поселения. */
    static final int[] DISTANCES = {176, 192, 208};
    /** Запас от чужих территорий для центра нового поселения. */
    static final int MARGIN = 32;
    /** Выборов участка за одну проверку: выбор дорогой, остальные направления — на следующей проверке. */
    private static final int MAX_PLOT_ATTEMPTS = 4;
    private static final int MAX_MIGRANTS = 2;
    private static final int ANNOUNCE_RADIUS = 256;

    /**
     * Метка «основано модом» на чанке центра дочернего поселения (вложение Fabric Data Attachment, сохраняется вместе с чанком,
     * без новой схемы сохранений — как {@link VillageElections#TYPE}). Только такому поселению нужен колокол ({@link BellPost}):
     * ванильные деревни находятся по колоколу, а у поселений без метки колокола никто не ждёт.
     */
    public static final AttachmentType<Boolean> FOUNDED = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "founded"), builder -> builder.persistent(Codec.BOOL));

    private final ModBootstrap bootstrap;
    /** Расстояния этого экземпляра; в игре всегда {@link #DISTANCES}. */
    private final int[] distances;
    private int ticks;

    private VillageFounding(ModBootstrap bootstrap, int[] distances) {
        this.bootstrap = bootstrap;
        this.distances = distances.clone();
        if (this.distances.length == 0) throw new IllegalArgumentException("No founding distances");
        java.util.Arrays.sort(this.distances);
    }

    /**
     * Отдельный экземпляр для изолированной сессии (Game Tests): ведёт поселения своего {@code bootstrap}, тикается вызовом
     * {@link #tick} и ищет место на заданных расстояниях — арена теста меньше {@link #DISTANCES}. Игра использует
     * {@link #register}.
     */
    public static VillageFounding create(ModBootstrap bootstrap, int... distances) {
        return new VillageFounding(java.util.Objects.requireNonNull(bootstrap, "bootstrap"), distances);
    }

    /** Регистрирует тип вложения до загрузки миров. */
    public static void initialize() {}

    /** Поселение основано модом (P11), и чанк его центра загружен с меткой. */
    static boolean founded(ServerLevel level, Village village) {
        var chunk = level.getChunkSource().getChunkNow(village.center().x() >> 4, village.center().z() >> 4);
        return chunk != null && chunk.getAttached(FOUNDED) != null;
    }

    public static void register(ModBootstrap bootstrap) {
        var instances = new IdentityHashMap<MinecraftServer, VillageFounding>();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> instances.put(server, new VillageFounding(bootstrap, DISTANCES)));
        ServerLifecycleEvents.SERVER_STOPPED.register(instances::remove);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var instance = instances.get(server);
            if (instance != null) instance.tick(server);
        });
    }

    /**
     * Деревня готова основать дочернюю: по последнему решению плана развития территория загружена, свободных кроватей нет,
     * а уровень по жителям и домам — «село» или выше. Пока это так, план запросов держит норму сундука {@code need:expedition}.
     */
    public static boolean ready(ServerLevel level, Village village, Optional<VillageDevelopment.Plan> plan) {
        if (plan.isEmpty() || !plan.get().input().territoryLoaded()) return false;
        var input = plan.get().input();
        if (input.freeBeds() > 0 || input.residents() < VillageTier.LARGE_VILLAGE.residents()) return false;
        return VillageTier.of(input.residents(), BuildingMarkers.of(level, village).size()).compareTo(VillageTier.LARGE_VILLAGE) >= 0;
    }

    public void tick(MinecraftServer server) {
        ticks++;
        var session = bootstrap.session(server);
        if (session.isEmpty() || !bootstrap.config().general().enabled() || !session.get().citizens().enabled()) return;
        if (ticks % ADOPT_TICKS == 0) adopt(server, session.get());
        if (ticks % CHECK_TICKS != CHECK_TICKS / 3) return;
        var development = bootstrap.development(server);
        var economy = bootstrap.economy(server);
        if (development.isEmpty() || economy.isEmpty() || !session.get().villages().writable() || !session.get().warehouses().writable()) return;
        for (var village : session.get().villages().villages()) {
            if (village.state() != VillageState.ACTIVE) continue;
            var level = CitizenController.level(server, village);
            if (level == null || !ready(level, village, development.get().plan(village.id()))) continue;
            try {
                found(server, session.get(), economy.get(), level, village);
            } catch (RuntimeException e) {
                ModConstants.LOGGER.error("[AUL Colonies] Founding check failed for village {}", village.id().value(), e);
            }
        }
    }

    private void found(MinecraftServer server, ServerSession session, VillageEconomy economy, ServerLevel level, Village parent) {
        if (pending(session, parent, level.getGameTime())) return;
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, parent, session.warehouses()));
        if (economy.ledger(parent.id()).free(SettlerWork.CHEST, stock) < 1) return;
        var free = freeAdults(level, parent);
        if (free.size() < 2) return;
        var settler = free.getFirst();
        var migrants = free.subList(1, free.size()).stream()
                .filter(villager -> CitizenRoles.get(villager).orElse(Profession.UNASSIGNED) == Profession.UNASSIGNED).limit(MAX_MIGRANTS).toList();
        if (migrants.isEmpty()) return;
        var site = site(server, session, level, parent);
        if (site == null) return;
        var child = new Village(VillageId.create(), site, parent.radius(), Set.of(), VillageState.ACTIVE, level.getGameTime());
        try {
            session.villages().register(child);
        } catch (IllegalArgumentException e) {
            ModConstants.LOGGER.warn("[AUL Colonies] Village {}: founding site {} rejected: {}", parent.id().value(), site, e.getMessage());
            return;
        }
        var centerChunk = level.getChunkSource().getChunkNow(site.x() >> 4, site.z() >> 4);
        if (centerChunk != null) centerChunk.setAttached(FOUNDED, true);
        // G15: дочерняя деревня входит в государство основателя (у одиночного основателя оно появляется).
        VillageStates.founded(level, session, economy, parent, child);
        // Роль переселенца закреплена: планировщик её не меняет, пока основание не закончится.
        CitizenRoles.set(settler, Profession.SETTLER);
        CitizenRoles.setPinned(settler, true);
        settler.addTag(SettlerWork.TAG + child.id().value());
        for (var migrant : migrants) migrant.addTag(VillageMigration.TAG + child.id().value());
        ModConstants.LOGGER.info("[AUL Colonies] Village {} founds village {} at {}: settler {}, migrants {}", parent.id().value(),
                child.id().value(), site, settler.getUUID(), migrants.stream().map(Villager::getUUID).toList());
        announce(level, parent.center(), player -> PlayerText.t(player,
                "Жители деревни " + PlayerText.village(player, parent.id()) + " отправились основать поселение "
                        + PlayerText.village(player, child.id()) + ": переселенец несёт сундук для склада.",
                "Villagers of " + PlayerText.village(player, parent.id()) + " set out to found settlement "
                        + PlayerText.village(player, child.id()) + ": the settler carries a chest for its storage."));
    }

    /**
     * Основание уже идёт: в пределах {@link #DISTANCES} от родителя есть незаброшенное поселение моложе
     * {@link SettlerWork#GIVE_UP_TICKS} тиков без зарегистрированных контейнеров склада.
     */
    private boolean pending(ServerSession session, Village parent, long now) {
        long reach = distances[distances.length - 1] + 16L;
        for (var other : session.villages().villages()) {
            if (other.id().equals(parent.id()) || other.state() == VillageState.ABANDONED
                    || !other.center().dimension().equals(parent.center().dimension())) continue;
            long dx = other.center().x() - parent.center().x(), dz = other.center().z() - parent.center().z();
            if (dx * dx + dz * dz > reach * reach || now - other.createdAtGameTick() > SettlerWork.GIVE_UP_TICKS) continue;
            if (session.warehouses().containers().forVillage(other.id().value()).isEmpty()) return true;
        }
        return false;
    }

    /** Свободные взрослые: роль не закреплена, не мэр, не nitwit, не уходят; сначала жители без роли. */
    private static List<Villager> freeAdults(ServerLevel level, Village parent) {
        return CitizenController.residents(level, parent).stream()
                .filter(villager -> !CitizenRoles.pinned(villager) && !villager.getTags().contains(VillageGovernance.MAYOR_TAG)
                        && !VillageMigration.migrating(villager) && !SettlerWork.settling(villager)
                        && !villager.getVillagerData().profession().is(VillagerProfession.NITWIT))
                .sorted(Comparator.<Villager, Boolean>comparing(villager -> CitizenRoles.get(villager).orElse(Profession.UNASSIGNED) != Profession.UNASSIGNED)
                        .thenComparing(Villager::getUUID))
                .toList();
    }

    /** Место нового поселения: центр поверхности, где под первый дом находится участок; {@code null} — места нет. */
    private VillageLocation site(MinecraftServer server, ServerSession session, ServerLevel level, Village parent) {
        var blueprint = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(VillageDevelopment.BLUEPRINT);
        if (blueprint == null) return null;
        int radius = parent.radius();
        var dimension = parent.center().dimension();
        var villages = session.villages().villages();
        var terrain = VillagePlots.terrain(level);
        int attempts = 0;
        for (int distance : distances) {
            for (int direction = 0; direction < 8; direction++) {
                double angle = Math.PI / 4 * direction;
                int x = parent.center().x() + (int) Math.round(Math.cos(angle) * distance);
                int z = parent.center().z() + (int) Math.round(Math.sin(angle) * distance);
                if (!loaded(level, x, z, radius + VillagePlots.MARGIN) || claimed(villages, dimension, x, z)) continue;
                var column = terrain.column(x, z);
                if (column == null || column.liquid()) continue;
                if (attempts++ >= MAX_PLOT_ATTEMPTS) return null;
                var selection = VillagePlots.select(level, blueprint, x, z, radius, session.warehouses(), PlotPlanner.Settings.DEFAULT);
                if (selection.result().plot().isPresent()) return new VillageLocation(dimension, x, column.ground() + 1, z);
            }
        }
        return null;
    }

    /** Все чанки квадрата вокруг точки загружены; ничего не загружает. */
    private static boolean loaded(ServerLevel level, int x, int z, int reach) {
        for (int chunkZ = (z - reach) >> 4; chunkZ <= (z + reach) >> 4; chunkZ++) {
            for (int chunkX = (x - reach) >> 4; chunkX <= (x + reach) >> 4; chunkX++) {
                if (level.getChunkSource().getChunkNow(chunkX, chunkZ) == null) return false;
            }
        }
        return true;
    }

    /** Точка внутри территории какого-либо поселения этого измерения или ближе {@link #MARGIN} к её краю. */
    static boolean claimed(List<Village> villages, String dimension, int x, int z) {
        for (var village : villages) {
            if (!village.center().dimension().equals(dimension)) continue;
            long dx = (long) village.center().x() - x, dz = (long) village.center().z() - z;
            long reach = (long) village.radius() + MARGIN;
            if (dx * dx + dz * dz <= reach * reach) return true;
        }
        return false;
    }

    /**
     * Переселенцы в пути вне всех обходов (после рестарта или выгрузки) снова получают работу под домашней деревней.
     * Ищутся вокруг активных поселений на расстоянии пути основания.
     */
    private void adopt(MinecraftServer server, ServerSession session) {
        for (var village : session.villages().villages()) {
            if (village.state() != VillageState.ACTIVE) continue;
            var level = CitizenController.level(server, village);
            if (level == null || !CitizenController.centerLoaded(level, village)) continue;
            var center = village.center();
            long reach = (long) village.radius() * 2 + distances[distances.length - 1];
            var box = new AABB(center.x() - reach, center.y() - 64, center.z() - reach, center.x() + reach + 1, center.y() + 64, center.z() + reach + 1);
            for (var villager : level.getEntitiesOfClass(Villager.class, box, villager -> villager.isAlive() && SettlerWork.settling(villager))) {
                session.citizens().adopt(level, villager);
            }
        }
    }

    /** Сообщение игрокам измерения в {@link #ANNOUNCE_RADIUS} блоках от точки, на языке каждого. */
    static void announce(ServerLevel level, VillageLocation near, Function<ServerPlayer, String> text) {
        for (var player : level.players()) {
            double dx = player.getX() - near.x(), dz = player.getZ() - near.z();
            if (dx * dx + dz * dz > (double) ANNOUNCE_RADIUS * ANNOUNCE_RADIUS) continue;
            player.sendSystemMessage(Component.literal(text.apply(player)).withStyle(ChatFormatting.GOLD));
        }
    }
}
