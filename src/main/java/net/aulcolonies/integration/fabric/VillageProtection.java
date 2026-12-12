package net.aulcolonies.integration.fabric;

import net.aulcolonies.AulColoniesMod;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.Explosion;

import java.util.List;
import java.util.Optional;

/**
 * Защита территории деревни (M1, затем M2 и оборона): единая проверка «позиция внутри охраняемой территории».
 * Охраняет только ACTIVE-деревня — её центр загружен; DORMANT и ABANDONED не защищают ничего. Граница — тот же
 * горизонтальный круг, что у {@code VillageManager.findContaining}, по блокам. Вызывается из серверного потока.
 */
public final class VillageProtection {
    private VillageProtection() {}

    /** Деревня, чья загруженная территория содержит позицию; пусто, если мод выключен или сессии нет. */
    public static Optional<Village> guardingVillage(ServerLevel level, BlockPos pos) {
        var session = session(level);
        return session.isEmpty() ? Optional.empty() : guardingVillage(session.get(), level, pos);
    }

    private static Optional<Village> guardingVillage(ServerSession session, ServerLevel level, BlockPos pos) {
        var point = new VillageLocation(level.dimension().identifier().toString(), pos.getX(), pos.getY(), pos.getZ());
        return session.villages().findContaining(point).filter(village -> village.state() == VillageState.ACTIVE);
    }

    /**
     * Убирает из списка разрушаемых взрывом блоков позиции охраняемых территорий: блок не ломается, не поджигается
     * и не срабатывает (TNT, кнопки). Взрыв снаружи, задевающий край, теряет только блоки внутри круга.
     * Возвращает тот же список, если ничего не изменилось.
     */
    public static List<BlockPos> explosionBlocks(Explosion explosion, ServerLevel level, List<BlockPos> positions) {
        if (positions.isEmpty() || !guardsExplosion(explosion)) return positions;
        var session = explosionSession(level);
        if (session == null) return positions;
        List<BlockPos> kept = null;
        for (int i = 0; i < positions.size(); i++) {
            var pos = positions.get(i);
            boolean guarded = guardingVillage(session, level, pos).isPresent();
            if (guarded && kept == null) kept = new java.util.ArrayList<>(positions.subList(0, i));
            else if (!guarded && kept != null) kept.add(pos);
        }
        return kept == null ? positions : kept;
    }

    /**
     * Сущность на охраняемой территории, которую взрыв не трогает: рамки и картины, стойки для брони, жители.
     * Такую сущность взрыв не ранит и не отбрасывает.
     */
    public static boolean ignoresExplosion(Explosion explosion, ServerLevel level, Entity entity) {
        if (!(entity instanceof HangingEntity || entity instanceof ArmorStand || entity instanceof Villager)) return false;
        if (!guardsExplosion(explosion)) return false;
        var session = explosionSession(level);
        return session != null && guardingVillage(session, level, entity.blockPosition()).isPresent();
    }

    /** Заряд ветра только нажимает кнопки и открывает двери; его мод не трогает. */
    private static boolean guardsExplosion(Explosion explosion) {
        return explosion.getBlockInteraction() != Explosion.BlockInteraction.TRIGGER_BLOCK;
    }

    private static ServerSession explosionSession(ServerLevel level) {
        var session = session(level);
        if (session.isEmpty() || !session.get().config().protection().explosions()) return null;
        return session.get().villages().count(level.dimension().identifier().toString()) == 0 ? null : session.get();
    }

    private static Optional<ServerSession> session(ServerLevel level) {
        var bootstrap = AulColoniesMod.bootstrap();
        var session = bootstrap.session(level.getServer());
        return session.filter(value -> value.config().general().enabled());
    }
}
