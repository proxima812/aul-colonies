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

/**
 * Лекарь: наиболее раненому взрослому жителю — регенерация от золотого яблока, а без яблок — зелье лечения со склада
 * (M6, варит алхимик). Зелье действует как выпитое: мгновенное лечение, пустая бутылка остаётся у лекаря.
 */
final class HealerWork implements CitizenJob {
    /** ID зелья лечения в учёте зелий склада ({@link AlchemistWork#potions}). */
    static final String HEALING_POTION = "minecraft:healing";

    private final ConstructionSites sites;
    private final JobSupply supply = new JobSupply();
    private final WalkProgress walk = new WalkProgress();
    private Villager patient;
    private long retry;

    HealerWork(ConstructionSites sites) { this.sites = sites; }

    private static boolean hurt(Villager v) {
        return v.isAlive() && v.getMaxHealth() - v.getHealth() >= 4 && !v.hasEffect(MobEffects.REGENERATION);
    }

    static boolean needed(List<Villager> residents, long apples, long potions) {
        return residents.stream().anyMatch(HealerWork::hurt)
                && (apples > 0 || potions > 0 || residents.stream().anyMatch(v -> net.aulcolonies.citizen.CitizenRoles.get(v).orElse(null) == net.aulcolonies.citizen.Profession.HEALER
                        && remedy(v)));
    }

    /** В инвентаре есть золотое яблоко или зелье лечения. */
    private static boolean remedy(Villager v) { return v.getInventory().countItem(Items.GOLDEN_APPLE) > 0 || potionSlot(v) >= 0; }

    private static int potionSlot(Villager v) {
        var inventory = v.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) if (AlchemistWork.healing(inventory.getItem(slot))) return slot;
        return -1;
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
            if (!remedy(worker)) {
                if (!supply.start(level, worker, village, warehouses, sites, Items.GOLDEN_APPLE, 1)) {
                    supply.start(level, worker, village, warehouses, sites, Items.POTION, 1, AlchemistWork.HEALING);
                }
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
        if (worker.getInventory().countItem(Items.GOLDEN_APPLE) > 0) {
            if (patient.addEffect(new MobEffectInstance(MobEffects.REGENERATION, 100, 1))) worker.getInventory().removeItemType(Items.GOLDEN_APPLE, 1);
        } else if (potionSlot(worker) >= 0) {
            var potion = worker.getInventory().removeItem(potionSlot(worker), 1);
            var contents = potion.get(net.minecraft.core.component.DataComponents.POTION_CONTENTS);
            if (contents != null) contents.applyToLivingEntity(patient, 1.0f);
            level.playSound(null, patient.blockPosition(), net.minecraft.sounds.SoundEvents.GENERIC_DRINK.value(),
                    net.minecraft.sounds.SoundSource.NEUTRAL, 1, 1);
            var bottle = worker.getInventory().addItem(new net.minecraft.world.item.ItemStack(Items.GLASS_BOTTLE));
            if (!bottle.isEmpty()) net.minecraft.world.level.block.Block.popResource(level, worker.blockPosition(), bottle);
            worker.getInventory().setChanged();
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
