package net.aulcolonies.integration.fabric;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.phys.Vec3;

/**
 * Ограничение одного перехода к цели. Переход прекращается, если житель за {@link #STALL_TICKS} рабочих тиков
 * не приблизился к цели хотя бы на блок или истёк общий срок {@link #TIMEOUT}. Причина не важна: стена, вода,
 * обрыв или путь, перекрытый уже во время движения. Ванильную память CANT_REACH_WALK_TARGET_SINCE не используем:
 * для твёрдой цели (бревно, сундук) путь никогда не «достигает» самого блока.
 */
final class WalkProgress {
    static final int TIMEOUT = 600;
    static final int STALL_TICKS = 160;
    /** Пауза дольше этой (ночь, торговля, очередь бюджета обновлений) начинает отсчёт сближения заново. */
    private static final long PAUSE_RESET = 100;

    private int ticks;
    private int stalled;
    private double best;
    private long lastTick;

    void start(ServerLevel level) {
        ticks = 0;
        stalled = 0;
        best = Double.MAX_VALUE;
        lastTick = level.getGameTime();
    }

    /** Учитывает один рабочий тик перехода; {@code true} — цель пора признать временно недостижимой. */
    boolean failed(ServerLevel level, Villager villager, BlockPos target) {
        long now = level.getGameTime();
        if (now - lastTick > PAUSE_RESET) {
            stalled = 0;
            best = Double.MAX_VALUE;
        }
        lastTick = now;
        if (++ticks > TIMEOUT) return true;
        double distance = Math.sqrt(villager.distanceToSqr(Vec3.atCenterOf(target)));
        if (distance < best - 1.0) {
            best = distance;
            stalled = 0;
            return false;
        }
        return ++stalled > STALL_TICKS;
    }
}
