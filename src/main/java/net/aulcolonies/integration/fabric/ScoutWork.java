package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.Village;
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

/**
 * Разведчик (J4): обходит окрестности поселения по загруженной местности и заполняет карту {@link VillageSurvey}. Цель —
 * ближайший к разведчику загруженный чанк зоны разведки, который ещё не осмотрен или осмотрен давно
 * ({@link VillageSurvey#next}). Разведчик идёт к нему отрезками по {@link #LEG} блоков (как переселенец P11), а дойдя,
 * осматривает этот чанк и загруженных соседей и записывает карту на чанк центра. Путь через незагруженную местность и
 * застрявший переход откладывают цель на {@link #SKIP_TICKS} тиков: чанки не загружаются и не генерируются. Ничего не
 * берёт со склада и не несёт груза. Состояние — только в памяти; после рестарта обход продолжается по сохранённой карте.
 */
final class ScoutWork implements CitizenJob {
    private static final int LEG = 24;
    /** Дошёл: в целевом чанке или не дальше этого от его центра. */
    private static final int ARRIVE = 6;
    /** Без сближения на блок за столько рабочих тиков цель откладывается. */
    private static final int STALL_TICKS = 300;
    /** Предел одного перехода к цели. */
    private static final int TRIP_TICKS = 6000;
    private static final int SKIP_TICKS = 2400;
    private static final int RETRY_TICKS = 400;

    private enum Stage { PLAN, TRAVEL, WAIT }

    private Stage stage = Stage.PLAN;
    private String reason = "";
    private long retryAt;
    private ChunkPos target;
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
            case PLAN -> plan(level, villager, village, now);
            case TRAVEL -> travel(level, villager, village, now);
        }
    }

    private void plan(ServerLevel level, Villager villager, Village village, long now) {
        var map = VillageSurvey.read(level, village);
        if (map.isEmpty()) { waitFor(now, "центр поселения не загружен"); return; }
        var next = VillageSurvey.next(level, village, map.get(), villager.getBlockX(), villager.getBlockZ(), now, skip.keySet());
        if (next.isEmpty()) { waitFor(now, "окрестности осмотрены"); return; }
        target = next.get();
        best = Double.MAX_VALUE;
        stalled = 0;
        trip = 0;
        reason = "";
        stage = Stage.TRAVEL;
    }

    private void travel(ServerLevel level, Villager villager, Village village, long now) {
        int x0 = target.getMiddleBlockX(), z0 = target.getMiddleBlockZ();
        if (level.getChunkSource().getChunkNow(target.x, target.z) == null) { postpone(villager, now, "цель выгружена"); return; }
        double dx = x0 + 0.5 - villager.getX(), dz = z0 + 0.5 - villager.getZ();
        double length = Math.sqrt(dx * dx + dz * dz);
        if (length <= ARRIVE || villager.chunkPosition().equals(target)) { survey(level, villager, village, now); return; }
        // Пауза (ночь, торговля, очередь обновлений) начинает отсчёт сближения заново: житель мог уйти домой.
        if (now - lastTick > 100) { best = Double.MAX_VALUE; stalled = 0; }
        lastTick = now;
        if (++trip > TRIP_TICKS) { postpone(villager, now, "не пройти к цели"); return; }
        if (length < best - 1.0) {
            best = length;
            stalled = 0;
        } else if (++stalled > STALL_TICKS) {
            postpone(villager, now, "не пройти к цели");
            return;
        }
        var brain = villager.getBrain();
        if (brain.hasMemoryValue(MemoryModuleType.WALK_TARGET) && now % 40 != 0) return;
        double step = Math.min(LEG, length);
        int x = (int) Math.floor(villager.getX() + dx / Math.max(1, length) * step);
        int z = (int) Math.floor(villager.getZ() + dz / Math.max(1, length) * step);
        var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        if (chunk == null) { postpone(villager, now, "путь через незагруженную местность"); return; }
        int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1;
        brain.setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(new BlockPos(x, y, z), SPEED, 1));
    }

    /** Осматривает целевой чанк и загруженных соседей зоны разведки, ещё не осмотренных недавно, и сохраняет карту. */
    private void survey(ServerLevel level, Villager villager, Village village, long now) {
        var map = VillageSurvey.read(level, village);
        if (map.isEmpty()) { waitFor(now, "центр поселения не загружен"); return; }
        var updated = map.get();
        var villages = new ArrayList<>(registry());
        int surveyed = 0;
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            int chunkX = target.x + dx, chunkZ = target.z + dz;
            if (!VillageSurvey.inRing(village, chunkX, chunkZ) || updated.fresh(chunkX, chunkZ, now)) continue;
            var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
            if (chunk == null) continue;
            updated = updated.with(VillageSurvey.survey(chunk, village, villages, now));
            surveyed++;
        }
        if (!VillageSurvey.write(level, village, updated)) { waitFor(now, "центр поселения не загружен"); return; }
        ModConstants.LOGGER.debug("[AUL Colonies] Village {}: scout {} surveyed {} chunks around {}, map {} cells", village.id().value(),
                villager.getUUID(), surveyed, target, updated.size());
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
        if (target != null) text.append(" → чанк ").append(target.x).append(", ").append(target.z);
        if (!reason.isEmpty()) text.append(" (").append(reason).append(')');
        return text.toString();
    }
}
