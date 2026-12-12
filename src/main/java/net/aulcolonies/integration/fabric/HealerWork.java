package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Items;

import java.util.Comparator;
import java.util.List;

final class HealerWork implements CitizenJob {
    private final ConstructionSites sites;
    private final JobSupply supply = new JobSupply();
    private final WalkProgress walk = new WalkProgress();
    private Villager patient;
    private long retry;

    HealerWork(ConstructionSites sites) { this.sites = sites; }

    private static boolean hurt(Villager v) {
        return v.isAlive() && v.getMaxHealth() - v.getHealth() >= 4 && !v.hasEffect(MobEffects.REGENERATION);
    }

    static boolean needed(List<Villager> residents, long apples) {
        return residents.stream().anyMatch(HealerWork::hurt)
                && (apples > 0 || residents.stream().anyMatch(v -> net.aulcolonies.citizen.CitizenRoles.get(v).orElse(null) == net.aulcolonies.citizen.Profession.HEALER
                        && v.getInventory().countItem(Items.GOLDEN_APPLE) > 0));
    }

    public void tick(ServerLevel level, Villager worker, Village village, WarehouseJournal warehouses) {
        long now = level.getGameTime();
        if (CitizenJob.offDuty(level, worker) || now < retry) return;
        if (supply.walking()) {
            supply.tick(level, worker, village, warehouses);
            if (!supply.walking()) retry = now + 20;
            return;
        }
        if (patient == null) {
            retry = now + 40;
            var next = CitizenController.residents(level, village).stream().filter(HealerWork::hurt)
                    .min(Comparator.comparingDouble(Villager::getHealth)).orElse(null);
            if (next == null) return;
            if (worker.getInventory().countItem(Items.GOLDEN_APPLE) == 0) {
                supply.start(level, worker, village, warehouses, sites, Items.GOLDEN_APPLE, 1);
                return;
            }
            patient = next;
            walk.start(level);
            retry = now;
        }
        if (!hurt(patient) || patient.isRemoved() || patient.level() != level
                || !CitizenController.inside(village, patient.getBlockX(), patient.getBlockZ())
                || walk.failed(level, worker, patient.blockPosition())) {
            release(worker);
            retry = now + 100;
            return;
        }
        if (!CitizenJob.close(worker, patient.blockPosition(), 2.5) || !worker.hasLineOfSight(patient)) {
            CitizenJob.walk(worker, patient.blockPosition(), 1);
            return;
        }
        if (worker.getInventory().countItem(Items.GOLDEN_APPLE) > 0
                && patient.addEffect(new MobEffectInstance(MobEffects.REGENERATION, 100, 1))) {
            worker.getInventory().removeItemType(Items.GOLDEN_APPLE, 1);
        }
        release(worker);
        retry = now + 100;
    }

    public void release(Villager worker) {
        supply.release();
        patient = null;
        CitizenJob.super.release(worker);
    }

    public String stage() { return supply.walking() ? "SUPPLY" : patient == null ? "SEARCH" : "TREAT"; }
}
