package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.PlotPlanner;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.village.VillageTier;
import net.aulcolonies.warehouse.WarehouseJournal;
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
 * Основание дочерней деревни (P11) походом за новым местом (J5). Раз в {@link #CHECK_TICKS} тиков деревня уровня «село» и
 * выше без свободных кроватей ({@link #ready}), у которой на складе есть свободный сундук, ищет место: сначала лучшие места
 * карты разведчика ({@link VillageSurvey#sites}), затем — запасной путь P11 — {@link #DISTANCES} блоков по восьми
 * направлениям. Для любого места все чанки вокруг загружены (без принудительной загрузки), центр вне всех территорий с
 * запасом {@link #MARGIN}, не в воде, под {@link VillageDevelopment#BLUEPRINT} находится участок ({@link VillagePlots#select}).
 * Новое поселение записывается в
 * реестр без колокола и с меткой {@link #FOUNDED} на чанке центра: мод опознаёт свои поселения по записи. Колокол приносит
 * игрок, вешает строитель ({@link BellWork}). Один свободный взрослый становится переселенцем
 * ({@link SettlerWork}: несёт сундук для склада), ещё один-два без роли идут следом с тегом переселения
 * ({@link VillageMigration}). Разведчик родителя идёт впереди и ждёт на месте до конца похода ({@link ScoutWork}).
 * Дальше поселение растёт само существующими механиками.
 *
 * <p>Состояния основания в памяти нет: идущий поход опознаётся по реестру — недавнее поселение рядом без склада
 * ({@link #expedition}); переселенец в пути после рестарта подхватывается обходом {@link #ADOPT_TICKS}. Поход, который
 * никто не довёл (переселенец погиб или потерян), списывает проверка {@link #expire}: поселение помечается заброшенным,
 * и спутники возвращаются домой.
 */
public final class VillageFounding {
    public static final int CHECK_TICKS = 6000;
    private static final int ADOPT_TICKS = 400;
    /** Расстояния от центра родителя до центра нового поселения. */
    static final int[] DISTANCES = {176, 192, 208};
    /** Запас от чужих территорий для центра нового поселения. */
    static final int MARGIN = 32;
    /** Выборов участка за одну проверку: выбор дорогой, остальные места — на следующей проверке. */
    private static final int MAX_PLOT_ATTEMPTS = 4;
    /** Мест карты разведчика, которые рассматриваются за проверку (выборов участка — не больше {@link #MAX_PLOT_ATTEMPTS}). */
    private static final int SURVEY_SITES = 8;
    /**
     * Дальность поиска идущего похода от центра родителя в игре: дальше самого дальнего места основания — по карте
     * ({@link VillageSurvey#RANGE}) и по направлениям ({@link #DISTANCES}).
     */
    static final int EXPEDITION_REACH = Math.max(VillageSurvey.RANGE, DISTANCES[DISTANCES.length - 1]) + 16;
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
        expire(server, session.get());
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
        if (expedition(session.villages().villages(), session.warehouses(), parent, level.getGameTime(), reach()).isPresent()) return;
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
        var child = new Village(VillageId.create(), site.location(), parent.radius(), Set.of(), VillageState.ACTIVE, level.getGameTime());
        try {
            session.villages().register(child);
        } catch (IllegalArgumentException e) {
            ModConstants.LOGGER.warn("[AUL Colonies] Village {}: founding site {} rejected: {}", parent.id().value(), site, e.getMessage());
            return;
        }
        var centerChunk = level.getChunkSource().getChunkNow(site.location().x() >> 4, site.location().z() >> 4);
        if (centerChunk != null) centerChunk.setAttached(FOUNDED, true);
        // G15: дочерняя деревня входит в государство основателя (у одиночного основателя оно появляется).
        VillageStates.founded(level, session, economy, parent, child);
        // Роль переселенца закреплена: планировщик её не меняет, пока основание не закончится.
        CitizenRoles.set(settler, Profession.SETTLER);
        CitizenRoles.setPinned(settler, true);
        settler.addTag(SettlerWork.TAG + child.id().value());
        for (var migrant : migrants) migrant.addTag(VillageMigration.TAG + child.id().value());
        ModConstants.LOGGER.info("[AUL Colonies] Village {} founds village {} at {} ({}): settler {}, migrants {}", parent.id().value(),
                child.id().value(), site.location(), site.surveyed() ? "scout map" : "fallback direction", settler.getUUID(),
                migrants.stream().map(Villager::getUUID).toList());
        announce(level, parent.center(), player -> PlayerText.t(player,
                "Жители деревни " + PlayerText.village(player, parent.id()) + " отправились основать поселение "
                        + PlayerText.village(player, child.id()) + (site.surveyed() ? " на месте, найденном разведчиком" : "")
                        + ": переселенец несёт сундук для склада.",
                "Villagers of " + PlayerText.village(player, parent.id()) + " set out to found settlement "
                        + PlayerText.village(player, child.id()) + (site.surveyed() ? " at a site found by the scout" : "")
                        + ": the settler carries a chest for its storage."));
    }

    /** Дальность поиска идущего похода этого экземпляра: дальше самого дальнего места по карте и по направлениям. */
    private int reach() {
        return Math.max(VillageSurvey.RANGE, distances[distances.length - 1]) + 16;
    }

    /**
     * Идущий поход родителя (J5): ближайшее незаброшенное поселение в {@code reach} блоках от его центра, которое ещё
     * основывается ({@link #pending}). Пусто — похода нет. Связь «родитель — дочь» не хранится: у двух родителей рядом
     * поход общий.
     */
    static Optional<Village> expedition(List<Village> villages, WarehouseJournal warehouses, Village parent, long now, int reach) {
        Village best = null;
        long bestDistance = Long.MAX_VALUE;
        for (var other : villages) {
            if (other.id().equals(parent.id()) || !other.center().dimension().equals(parent.center().dimension())) continue;
            long dx = other.center().x() - parent.center().x(), dz = other.center().z() - parent.center().z();
            long distance = dx * dx + dz * dz;
            if (distance > (long) reach * reach || distance >= bestDistance || !pending(other, warehouses, now)) continue;
            best = other;
            bestDistance = distance;
        }
        return Optional.ofNullable(best);
    }

    /** Поселение ещё основывается: не заброшено, моложе {@link SettlerWork#GIVE_UP_TICKS} тиков, и склада у него нет. */
    static boolean pending(Village village, WarehouseJournal warehouses, long now) {
        return village.state() != VillageState.ABANDONED && now - village.createdAtGameTick() <= SettlerWork.GIVE_UP_TICKS
                && warehouses.containers().forVillage(village.id().value()).isEmpty();
    }

    /**
     * Сорванный поход, который никто не довёл (переселенец погиб или потерян, J5): поселение с меткой {@link #FOUNDED},
     * старше {@link SettlerWork#GIVE_UP_TICKS} с запасом одной проверки и без склада, помечается заброшенным. Спутники и
     * разведчик видят это и возвращаются домой. Поселения без метки (ванильные, созданные командой) не трогаются; метка
     * читается только с загруженного чанка центра.
     */
    private void expire(MinecraftServer server, ServerSession session) {
        for (var village : List.copyOf(session.villages().villages())) {
            if (village.state() == VillageState.ABANDONED) continue;
            var level = CitizenController.level(server, village);
            if (level == null || level.getGameTime() - village.createdAtGameTick() <= SettlerWork.GIVE_UP_TICKS + CHECK_TICKS) continue;
            if (!session.warehouses().containers().forVillage(village.id().value()).isEmpty() || !founded(level, village)) continue;
            session.villages().changeState(village.id(), VillageState.ABANDONED);
            ModConstants.LOGGER.info("[AUL Colonies] Founding of village {} expired without storage", village.id().value());
            announce(level, village.center(), player -> PlayerText.t(player,
                    "Основание поселения " + PlayerText.village(player, village.id()) + " не удалось: поход не дошёл, жители возвращаются домой.",
                    "Founding of settlement " + PlayerText.village(player, village.id()) + " failed: the expedition did not arrive, villagers return home."));
        }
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

    /** Найденное место: центр на поверхности; {@code surveyed} — место с карты разведчика, а не запасное направление. */
    private record Site(VillageLocation location, boolean surveyed) {}

    /**
     * Место нового поселения: центр поверхности, где под первый дом находится участок; {@code null} — места нет. Сначала
     * лучшие места карты разведчика (J5), затем направления P11; выборов участка на всё — не больше {@link #MAX_PLOT_ATTEMPTS}.
     */
    private Site site(MinecraftServer server, ServerSession session, ServerLevel level, Village parent) {
        var blueprint = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(VillageDevelopment.BLUEPRINT);
        if (blueprint == null) return null;
        var villages = session.villages().villages();
        var terrain = VillagePlots.terrain(level);
        int[] attempts = {0};
        for (var mapped : VillageSurvey.sites(level, parent, villages, SURVEY_SITES)) {
            var location = check(session, level, parent, blueprint, terrain, villages, mapped.x(), mapped.z(), attempts);
            if (location != null) return new Site(location, true);
            if (attempts[0] >= MAX_PLOT_ATTEMPTS) return null;
        }
        for (int distance : distances) {
            for (int direction = 0; direction < 8; direction++) {
                double angle = Math.PI / 4 * direction;
                int x = parent.center().x() + (int) Math.round(Math.cos(angle) * distance);
                int z = parent.center().z() + (int) Math.round(Math.sin(angle) * distance);
                var location = check(session, level, parent, blueprint, terrain, villages, x, z, attempts);
                if (location != null) return new Site(location, false);
                if (attempts[0] >= MAX_PLOT_ATTEMPTS) return null;
            }
        }
        return null;
    }

    /**
     * Точка как центр нового поселения: чанки вокруг загружены, точка не занята ({@link #claimed}), колонна не в воде, под
     * {@link VillageDevelopment#BLUEPRINT} находится участок. Каждый выбор участка увеличивает {@code attempts[0]}.
     */
    private static VillageLocation check(ServerSession session, ServerLevel level, Village parent, ResolvedBlueprint blueprint,
                                         PlotPlanner.Terrain terrain, List<Village> villages, int x, int z, int[] attempts) {
        int radius = parent.radius();
        var dimension = parent.center().dimension();
        if (!loaded(level, x, z, radius + VillagePlots.MARGIN) || claimed(villages, dimension, x, z)) return null;
        var column = terrain.column(x, z);
        if (column == null || column.liquid()) return null;
        attempts[0]++;
        var selection = VillagePlots.select(level, blueprint, x, z, radius, session.warehouses(), PlotPlanner.Settings.DEFAULT);
        return selection.result().plot().isPresent() ? new VillageLocation(dimension, x, column.ground() + 1, z) : null;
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
            long reach = (long) village.radius() * 2 + reach();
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
