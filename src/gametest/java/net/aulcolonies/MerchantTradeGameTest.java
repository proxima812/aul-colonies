package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.MaterialRequest;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.village.Village;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

import java.util.List;

/**
 * Торговля между деревнями (P9, {@code VillageTrade}, {@code MerchantWork}): торговец берёт сессию из общего бутстрапа
 * мода, поэтому сценарии идут в среде {@link RealRealm#ENVIRONMENT}. Две деревни радиусом 8 в 40 блоках. У продавца на
 * складе 64 стекла (излишек), покупателю стекло нужно от игрока (нехватка стройки), у него 10 изумрудов. Закреплённый
 * торговец продавца (ИИ — после первого обхода жителей) везёт стекло, сдаёт его на склад покупателя, берёт оплату и
 * приносит её домой. Сначала у покупателя нет изумрудов — сделки нет, ничего не движется; на тике 500 изумруды появляются.
 */
public final class MerchantTradeGameTest {
    /** Своя среда (отдельный пакет): в общем пакете настоящей сессии торговец нашёл бы покупателя из соседнего сценария прилавка. */
    private static final String REALM = "aul_colonies_test:merchant_session";
    private static final int TICKS = 3000;

    @GameTest(structure = ColonyArena.COLONY, environment = REALM, maxTicks = TICKS + 100, skyAccess = true)
    public void merchantCarriesSurplusGlassToTheNeighbourAndBringsEmeraldsHome(GameTestHelper helper) {
        var scene = scene(helper, TICKS + 100);
        int price = 64 / 16;
        // Сначала у покупателя нет изумрудов: сделки нет, ничего не движется.
        helper.runAtTickTime(500, () -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(count(scene.seller, Items.GLASS) == 64 && count(scene.buyer, Items.GLASS) == 0
                            && scene.merchant.getInventory().countItem(Items.GLASS) == 0 && noTradeReservations(scene),
                    "Nothing moves without emeralds: seller " + count(scene.seller, Items.GLASS) + ", buyer " + count(scene.buyer, Items.GLASS)
                            + ", stage " + stage(scene));
            ModConstants.LOGGER.info("[AUL Colonies test] No emeralds, no trade: merchant stage {}", stage(scene));
            scene.buyer.setItem(0, new ItemStack(Items.EMERALD, 10));
        }));
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(helper.getTick() > 500, "Emeralds come at tick 500");
            long sold = count(scene.seller, Items.GLASS);
            long bought = count(scene.buyer, Items.GLASS);
            helper.assertTrue(bought == 64 && sold == 0, "Glass moved to the buyer: buyer " + bought + ", seller " + sold + ", merchant "
                    + ColonyArena.contents(scene.merchant.getInventory()) + ", stage " + stage(scene) + ", at " + helper.relativePos(scene.merchant.blockPosition()));
            helper.assertTrue(count(scene.buyer, Items.EMERALD) == 10 - price && count(scene.seller, Items.EMERALD) == price,
                    "Payment " + price + " emeralds: buyer " + count(scene.buyer, Items.EMERALD) + ", seller " + count(scene.seller, Items.EMERALD));
            helper.assertTrue(scene.merchant.getInventory().countItem(Items.GLASS) == 0 && scene.merchant.getInventory().countItem(Items.EMERALD) == 0,
                    "The merchant carries nothing: " + ColonyArena.contents(scene.merchant.getInventory()));
            helper.assertTrue(noTradeReservations(scene), "Trade reservations released");
            ModConstants.LOGGER.info("[AUL Colonies test] Merchant trade: 64 glass delivered, {} emeralds home by tick {}", price, helper.getTick());
            scene.finish(helper);
        }));
    }

    private static String stage(Scene scene) {
        return scene.realm().session().citizens().jobStage(scene.merchant().getUUID()).orElse("none");
    }

    // --- вспомогательное ---

    private record Scene(RealRealm.Realm realm, Village sellerVillage, Village buyerVillage, ChestBlockEntity seller, ChestBlockEntity buyer, Villager merchant) {
        void finish(GameTestHelper helper) {
            ColonyArena.release(helper);
            RealRealm.release(helper.getLevel().getServer());
        }
    }

    private static Scene scene(GameTestHelper helper, int maxTicks) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.daylight(helper, maxTicks);
        ColonyArena.floor(helper, 64, 64, Blocks.GRASS_BLOCK);
        var realm = RealRealm.acquire(server, maxTicks);
        var sellerVillage = ColonyArena.village(helper, 12, 32, 8);
        var buyerVillage = ColonyArena.village(helper, 52, 32, 8);
        realm.session().villages().register(sellerVillage);
        realm.session().villages().register(buyerVillage);
        var seller = chest(helper, realm, sellerVillage, new BlockPos(12, ColonyArena.GROUND, 36));
        var buyer = chest(helper, realm, buyerVillage, new BlockPos(52, ColonyArena.GROUND, 36));
        seller.setItem(0, new ItemStack(Items.GLASS, 64));
        var merchant = ColonyArena.villager(helper, 14, 30, false);
        CitizenRoles.set(merchant, Profession.MERCHANT);
        CitizenRoles.setPinned(merchant, true);
        CitizenRoles.setHome(merchant, sellerVillage.id());
        // ИИ — после первого обхода жителей (тик 40), чтобы торговец не ушёл с территории раньше.
        helper.runAtTickTime(41, () -> merchant.setNoAi(false));
        helper.runAtTickTime(2, () -> ColonyArena.checked(helper, () -> {
            realm.economy().submitConstruction(buyerVillage.id(), "test", List.of(new MaterialRequest("need", "minecraft:glass", 64, 500)));
            var buyerPlan = realm.economy().requests().evaluate(server, realm.session(), realm.economy(), buyerVillage);
            helper.assertTrue(buyerPlan.isPresent() && buyerPlan.get().plan().player().getOrDefault("minecraft:glass", 0L) == 64,
                    "The buyer asks players for 64 glass: " + buyerPlan.map(snapshot -> snapshot.plan().player()));
            helper.assertTrue(realm.economy().requests().evaluate(server, realm.session(), realm.economy(), sellerVillage).isPresent(), "The seller plan is computed");
        }));
        return new Scene(realm, sellerVillage, buyerVillage, seller, buyer, merchant);
    }

    private static ChestBlockEntity chest(GameTestHelper helper, RealRealm.Realm realm, Village village, BlockPos rel) {
        var level = helper.getLevel();
        helper.setBlock(rel, Blocks.CHEST);
        var pos = helper.absolutePos(rel);
        helper.assertTrue(SettlementContainers.register(level, village, realm.session().warehouses(), pos).outcome().success(), "Chest must be registered");
        return (ChestBlockEntity) level.getBlockEntity(pos);
    }

    private static long count(ChestBlockEntity chest, net.minecraft.world.item.Item item) {
        long total = 0;
        for (int slot = 0; slot < chest.getContainerSize(); slot++) if (chest.getItem(slot).is(item)) total += chest.getItem(slot).getCount();
        return total;
    }

    private static boolean noTradeReservations(Scene scene) {
        for (var village : List.of(scene.sellerVillage(), scene.buyerVillage())) {
            if (scene.realm().economy().ledger(village.id()).reservations().stream().anyMatch(entry -> entry.owner().startsWith("task:trade:"))) return false;
        }
        return true;
    }
}
