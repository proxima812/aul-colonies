package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageNames;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Разведчик (J4): обходит окрестности поселения по загруженной местности и заполняет карту {@link VillageSurvey}. Цель —
 * ближайший к разведчику загруженный чанк зоны разведки, который ещё не осмотрен или осмотрен давно
 * ({@link VillageSurvey#next}). Разведчик идёт к нему отрезками по {@link #LEG} блоков (как переселенец P11), а дойдя,
 * осматривает этот чанк и загруженных соседей и записывает карту на чанк центра. Путь через незагруженную местность и
 * застрявший переход откладывают цель на {@link #SKIP_TICKS} тиков: чанки не загружаются и не генерируются. Ничего не
 * берёт со склада и не несёт груза. Состояние — только в памяти; после рестарта обход продолжается по сохранённой карте.
 *
 * <p><b>Поход (J5).</b> Пока у поселения идёт основание дочерней деревни ({@link VillageFounding#expedition}), разведчик
 * идёт впереди к центру нового поселения, осматривает место заново и ждёт там, пока поход не закончится (склад поставлен
 * или поселение заброшено), затем возвращается на свою территорию и продолжает обход. Недостижимый поход разведчик
 * пропускает до его конца.
 */
final class ScoutWork implements CitizenJob {
    private static final int LEG = 24;
    /** Дошёл: в целевом чанке или не дальше этого от его центра. */
    private static final int ARRIVE = 6;
    /** У центра нового поселения разведчик держится не дальше этого. */
    private static final int HOLD = 8;
    /** Без сближения на блок за столько рабочих тиков цель откладывается. */
    private static final int STALL_TICKS = 300;
    /** Предел одного перехода к цели. */
    private static final int TRIP_TICKS = 6000;
    private static final int SKIP_TICKS = 2400;
    private static final int RETRY_TICKS = 400;

    private enum Stage { PLAN, TRAVEL, WAIT, LEAD, HOLD, RETURN }

    private enum Walk { ARRIVED, WALKING, STUCK }

    private Stage stage = Stage.PLAN;
    private String reason = "";
    private long retryAt;
    private ChunkPos target;
    /** Поход, который ведёт разведчик (J5). */
    private VillageId expedition;
    /** Поход, до которого разведчик не дошёл: не ведёт его снова, пока он не закончится. */
    private VillageId missed;
    private double best;
    private int stalled;
    private int trip;
    private long lastTick;
    private final Map<Long, Long> skip = new HashMap<>();
    private final ConstructionSites sites;

    ScoutWork(ConstructionSites sites) {
        this.sites = sites;
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (CitizenJob.offDuty(level, villager)) return;
        long now = level.getGameTime();
        skip.values().removeIf(until -> until < now);
        switch (stage) {
            case WAIT -> { if (now >= retryAt) stage = Stage.PLAN; }
            case PLAN -> plan(level, villager, village, warehouses, now);
            case TRAVEL -> travel(level, villager, village, now);
            case LEAD, HOLD -> lead(level, villager, village, warehouses, now);
            case RETURN -> back(level, villager, village, now);
        }
    }

    private void plan(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var march = march(village, warehouses, now);
        if (march.isPresent()) {
            expedition = march.get().id();
            startWalk();
            reason = "";
            stage = Stage.LEAD;
            ModConstants.LOGGER.debug("[AUL Colonies] Village {}: scout {} leads the expedition to village {}", village.id().value(),
                    villager.getUUID(), expedition.value());
            return;
        }
        var map = VillageSurvey.read(level, village);
        if (map.isEmpty()) { waitFor(now, "центр поселения не загружен"); return; }
        var next = VillageSurvey.next(level, village, map.get(), villager.getBlockX(), villager.getBlockZ(), now, skip.keySet());
        if (next.isEmpty()) { waitFor(now, "окрестности осмотрены"); return; }
        target = next.get();
        startWalk();
        reason = "";
        stage = Stage.TRAVEL;
    }

    /** Идущий поход поселения, который разведчик ещё не пропустил; реестр своей сессии, как у переселенца P11. */
    private Optional<Village> march(Village village, WarehouseJournal warehouses, long now) {
        var villages = sites.villages();
        if (villages == null) return Optional.empty();
        var march = VillageFounding.expedition(villages.villages(), warehouses, village, now, VillageFounding.EXPEDITION_REACH);
        if (march.isEmpty() || !march.get().id().equals(missed)) {
            missed = null;
            return march;
        }
        return Optional.empty();
    }

    private void travel(ServerLevel level, Villager villager, Village village, long now) {
        if (level.getChunkSource().getChunkNow(target.x, target.z) == null) { postpone(villager, now, "цель выгружена"); return; }
        if (villager.chunkPosition().equals(target)) { survey(level, villager, village, target, now); return; }
        switch (walk(level, villager, target.getMiddleBlockX(), target.getMiddleBlockZ(), ARRIVE, now)) {
            case ARRIVED -> survey(level, villager, village, target, now);
            case STUCK -> postpone(villager, now, reason);
            case WALKING -> {}
        }
    }

    /**
     * Поход: идёт к центру нового поселения, а дойдя, осматривает место и держится рядом. Поход закончился (склад
     * поставлен, поселение заброшено или исчезло) — возвращается домой.
     */
    private void lead(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var villages = sites.villages();
        var child = villages == null || expedition == null ? null : villages.find(expedition).orElse(null);
        if (child == null || !VillageFounding.pending(child, warehouses, now)) {
            ModConstants.LOGGER.debug("[AUL Colonies] Scout {}: expedition {} is over, returning home", villager.getUUID(),
                    expedition == null ? null : expedition.value());
            homeward(villager);
            return;
        }
        var center = child.center();
        if (stage == Stage.HOLD) {
            double dx = center.x() + 0.5 - villager.getX(), dz = center.z() + 0.5 - villager.getZ();
            if (dx * dx + dz * dz > (double) HOLD * HOLD) { startWalk(); stage = Stage.LEAD; }
            return;
        }
        switch (walk(level, villager, center.x(), center.z(), ARRIVE, now)) {
            case ARRIVED -> {
                release(villager);
                // Разведчик впереди: место осматривается заново, карта родителя получает свежие клетки.
                survey(level, villager, village, new ChunkPos(center.x() >> 4, center.z() >> 4), now);
                reason = "ждёт поход";
                stage = Stage.HOLD;
            }
            case STUCK -> {
                missed = expedition;
                homeward(villager);
            }
            case WALKING -> {}
        }
    }

    private void homeward(Villager villager) {
        release(villager);
        expedition = null;
        startWalk();
        stage = Stage.RETURN;
    }

    /** Возврат на свою территорию после похода; застрявший путь не держит разведчика — обход продолжается. */
    private void back(ServerLevel level, Villager villager, Village village, long now) {
        if (CitizenController.inside(village, villager.getBlockX(), villager.getBlockZ())
                || walk(level, villager, village.center().x(), village.center().z(), ARRIVE, now) != Walk.WALKING) {
            release(villager);
            reason = "";
            stage = Stage.PLAN;
        }
    }

    /**
     * Шаг пути к точке отрезками по {@link #LEG} блоков по загруженной местности. {@link Walk#STUCK} — путь через
     * незагруженную местность, нет сближения {@link #STALL_TICKS} рабочих тиков или переход дольше {@link #TRIP_TICKS};
     * причина — в {@link #reason}.
     */
    private Walk walk(ServerLevel level, Villager villager, int x0, int z0, double arrive, long now) {
        double dx = x0 + 0.5 - villager.getX(), dz = z0 + 0.5 - villager.getZ();
        double length = Math.sqrt(dx * dx + dz * dz);
        if (length <= arrive) return Walk.ARRIVED;
        // Пауза (ночь, торговля, очередь обновлений) начинает отсчёт сближения заново: житель мог уйти домой.
        if (now - lastTick > 100) { best = Double.MAX_VALUE; stalled = 0; }
        lastTick = now;
        if (++trip > TRIP_TICKS) { reason = "не пройти к цели"; return Walk.STUCK; }
        if (length < best - 1.0) {
            best = length;
            stalled = 0;
        } else if (++stalled > STALL_TICKS) {
            reason = "не пройти к цели";
            return Walk.STUCK;
        }
        var brain = villager.getBrain();
        if (brain.hasMemoryValue(MemoryModuleType.WALK_TARGET) && now % 40 != 0) return Walk.WALKING;
        double step = Math.min(LEG, length);
        int x = (int) Math.floor(villager.getX() + dx / Math.max(1, length) * step);
        int z = (int) Math.floor(villager.getZ() + dz / Math.max(1, length) * step);
        var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        if (chunk == null) { reason = "путь через незагруженную местность"; return Walk.STUCK; }
        int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1;
        brain.setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(new BlockPos(x, y, z), SPEED, 1));
        return Walk.WALKING;
    }

    private void startWalk() {
        best = Double.MAX_VALUE;
        stalled = 0;
        trip = 0;
    }

    /**
     * Осматривает чанк {@code around} и загруженных соседей зоны разведки, ещё не осмотренных недавно, и сохраняет карту.
     * После обычного осмотра разведчик берёт следующую цель; в походе — остаётся на месте.
     */
    private void survey(ServerLevel level, Villager villager, Village village, ChunkPos around, long now) {
        var map = VillageSurvey.read(level, village);
        if (map.isEmpty()) {
            if (stage == Stage.TRAVEL) waitFor(now, "центр поселения не загружен");
            return;
        }
        var updated = map.get();
        var villages = new ArrayList<>(registry());
        int surveyed = 0;
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            int chunkX = around.x + dx, chunkZ = around.z + dz;
            if (!VillageSurvey.inRing(village, chunkX, chunkZ) || updated.fresh(chunkX, chunkZ, now)) continue;
            var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
            if (chunk == null) continue;
            updated = updated.with(VillageSurvey.survey(chunk, village, villages, now));
            surveyed++;
        }
        boolean written = VillageSurvey.write(level, village, updated);
        ModConstants.LOGGER.debug("[AUL Colonies] Village {}: scout {} surveyed {} chunks around {}, map {} cells", village.id().value(),
                villager.getUUID(), surveyed, around, updated.size());
        if (stage != Stage.TRAVEL) return;
        if (!written) { waitFor(now, "центр поселения не загружен"); return; }
        release(villager);
        target = null;
        stage = Stage.PLAN;
    }

    /** Реестр поселений своей сессии (как у переселенца P11); не подключён — чужих поселений карта не отмечает. */
    private java.util.List<Village> registry() {
        var villages = sites.villages();
        return villages == null ? java.util.List.of() : villages.villages();
    }

    private void postpone(Villager villager, long now, String why) {
        if (target != null) skip.put(target.toLong(), now + SKIP_TICKS);
        release(villager);
        target = null;
        reason = why;
        stage = Stage.PLAN;
    }

    private void waitFor(long now, String why) {
        reason = why;
        retryAt = now + RETRY_TICKS;
        stage = Stage.WAIT;
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage == Stage.TRAVEL; }

    @Override
    public String stage() {
        var text = new StringBuilder(stage.name().toLowerCase(Locale.ROOT));
        if (target != null && stage == Stage.TRAVEL) text.append(" → чанк ").append(target.x).append(", ").append(target.z);
        if (expedition != null) text.append(" → ").append(VillageNames.village(expedition));
        if (!reason.isEmpty()) text.append(" (").append(reason).append(')');
        return text.toString();
    }
}
