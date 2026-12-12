package net.aulcolonies;

import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.MaterialRequest;
import net.aulcolonies.integration.fabric.PlayerHousing;
import net.aulcolonies.integration.fabric.PlayerWork;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageReputation;
import net.aulcolonies.village.Reputation;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.BlockHitResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Механики игрока в настоящем игровом пути: P3 склад из именного сундука, P5 прилавок, P6 репутация, P7 работа на стройке,
 * P8 счёт, дом и налог. Игрок — серверный фейковый игрок Game Test; события вызываются теми же Fabric-событиями, что и в игре
 * (установка блока из предмета проходит через {@code BlockItemMixin}). Обработчики мода работают с настоящим бутстрапом,
 * поэтому сценарии идут в своей среде и берут подменённую сессию ({@link RealRealm}); у каждого своё поселение в своей арене.
 */
public final class PlayerMechanicsGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String REALM = RealRealm.ENVIRONMENT;
    private static final String EMERALD = "minecraft:emerald";
    private static final BlockPos CENTER = new BlockPos(24, 1, 24);
    private static final int RADIUS = 16;
    private static final String COTTAGE = "aul_colonies:small_cottage";
    /** Тиков между шагами с проверкой сундука: обработчик репутации смотрит на закрытые сундуки раз в 20 тиков. */
    private static final int STEP = 30;

    // --- P3: склад из переименованного сундука ---

    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void namedChestOnTheTerritoryBecomesAWarehouse(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        var player = scene.player();
        var registry = scene.realm.session().warehouses().containers();
        scene.at(5, () -> {
            var named = scene.place(player, "Склад", new BlockPos(24, 1, 24));
            helper.assertTrue(registry.at(scene.location(named)).isPresent(), "Chest named «Склад» must be registered");
            helper.assertTrue(registry.at(scene.location(named)).orElseThrow().villageId().equals(scene.village.id().value()),
                    "It must belong to the village of the territory");
            // Регистр букв и пробелы по краям значения не имеют; английское имя тоже подходит.
            var shouting = scene.place(player, "  СКЛАД деревни ", new BlockPos(20, 1, 24));
            var english = scene.place(player, "Warehouse", new BlockPos(28, 1, 24));
            helper.assertTrue(registry.at(scene.location(shouting)).isPresent() && registry.at(scene.location(english)).isPresent(),
                    "Case, spaces and the English name must not matter");
            var plain = scene.place(player, null, new BlockPos(24, 1, 30));
            var other = scene.place(player, "Сундук", new BlockPos(20, 1, 30));
            helper.assertTrue(registry.at(scene.location(plain)).isEmpty() && registry.at(scene.location(other)).isEmpty(),
                    "A chest without a name or with another name is not a warehouse");
            var outside = scene.place(player, "Склад", new BlockPos(44, 1, 24));
            helper.assertTrue(registry.at(scene.location(outside)).isEmpty(), "A named chest outside every village is not registered");
            helper.assertTrue(registry.forVillage(scene.village.id().value()).size() == 3, "Exactly three warehouses of the village: " + registry.forVillage(scene.village.id().value()));
            scene.pass();
        });
    }

    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void plainChestNextToAWarehouseExtendsItToADoubleChest(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        var player = scene.player();
        var registry = scene.realm.session().warehouses().containers();
        scene.at(5, () -> {
            var first = scene.place(player, "Склад", new BlockPos(24, 1, 24));
            helper.assertTrue(registry.at(scene.location(first)).isPresent(), "Warehouse chest registered");
            var second = scene.place(player, null, new BlockPos(25, 1, 24));
            var one = registry.at(scene.location(first));
            var two = registry.at(scene.location(second));
            helper.assertTrue(one.isPresent() && two.isPresent() && one.equals(two),
                    "A chest attached to a warehouse chest is the second half of the same container: " + one + " / " + two);
            scene.pass();
        });
    }

    // --- P5: прилавок склада ---

    /**
     * В сундуке 3 изумруда и 24 алмаза, деревне нужно 64 стекла (запрос к игроку). Игрок открывает прилавок Shift+ПКМ пустой
     * рукой: «16 стекла → 1 изумруд» не больше 3 раз и «1 изумруд → 8 алмазов». Обе сделки идут через ванильное меню торговли;
     * сверка по предметам сундука и игрока: ничего не появилось и не пропало.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void counterBuysNeededGlassAndSellsSurplusThroughTheTradeMenu(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        var player = scene.player();
        var chestPos = new BlockPos(24, 1, 24);
        var chest = scene.chest(chestPos);
        chest.setItem(0, new ItemStack(Items.EMERALD, 3));
        chest.setItem(1, new ItemStack(Items.DIAMOND, 24));
        scene.at(5, () -> {
            // Ровно одна партия: Shift+клик по результату в ваниле повторяет сделку, пока хватает оплаты.
            scene.give(player, new ItemStack(Items.GLASS, 16));
            scene.needs("minecraft:glass", 64);
            var before = scene.totals(chest, player);
            var plan = scene.plan();
            helper.assertTrue(plan.plan().player().getOrDefault("minecraft:glass", 0L) == 64, "The plan asks the player for glass: " + plan.plan().player());
            scene.useChest(player, chestPos, true);
            var menu = scene.menu(player);
            var offers = menu.getOffers();
            int buy = scene.offer(offers, Items.GLASS, true);
            int sell = scene.offer(offers, Items.DIAMOND, false);
            helper.assertTrue(offers.get(buy).getCostA().getCount() == 16 && offers.get(buy).getResult().is(Items.EMERALD)
                    && offers.get(buy).getResult().getCount() == 1 && offers.get(buy).getMaxUses() == 3,
                    "16 glass → 1 emerald, at most 3 times (3 emeralds in the chest): " + describe(offers));
            helper.assertTrue(offers.get(sell).getCostA().getCount() == 1 && offers.get(sell).getResult().getCount() == 8,
                    "1 emerald → 8 diamonds: " + describe(offers));

            trade(helper, menu, player, buy);
            helper.assertTrue(count(chest, Items.GLASS) == 16 && count(chest, Items.EMERALD) == 2 && count(player.getInventory(), Items.EMERALD) == 1
                            && count(player.getInventory(), Items.GLASS) == 0,
                    "Selling glass: the chest took 16 glass and paid 1 emerald: chest " + scene.totals(chest) + ", player " + scene.totals(player.getInventory())
                            + ", menu slots " + menu.slots.stream().limit(3).map(slot -> slot.getItem().toString()).toList());
            // Окно получило новые числа: стекла нужно ещё 48, платить можно двумя изумрудами.
            var after = menu.getOffers();
            helper.assertTrue(after.get(scene.offer(after, Items.GLASS, true)).getMaxUses() == 2, "Offers follow the chest: " + describe(after));

            trade(helper, menu, player, scene.offer(after, Items.DIAMOND, false));
            helper.assertTrue(count(chest, Items.DIAMOND) == 16 && count(player.getInventory(), Items.DIAMOND) == 8
                            && count(chest, Items.EMERALD) == 3 && count(player.getInventory(), Items.EMERALD) == 0,
                    "Buying diamonds: the chest sold 8 and took the emerald: " + scene.totals(chest, player));
            helper.assertTrue(scene.totals(chest, player).equals(before), "Nothing appeared or vanished: " + before + " → " + scene.totals(chest, player));
            helper.assertTrue(VillageReputation.get(player, scene.village.id()) == Reputation.HELP_TRADE,
                    "Selling the village what it needs gives +2: " + VillageReputation.get(player, scene.village.id()));
            ModConstants.LOGGER.info("[AUL Colonies test] Market: offers {}; after both trades chest {} / player {}", describe(offers), scene.totals(chest),
                    scene.totals(player.getInventory()));
            player.closeContainer();
            scene.pass();
        });
    }

    /**
     * Репутация у прилавка (P6): партия алмазов за изумруд у нейтрального игрока — 8 (восьмая часть стопки), у друга
     * (репутация ≥ 20) — 12, у почётного гостя (≥ 50) — 16; изгою (≤ −50) деревня ничего не продаёт, но нужное у него
     * покупает.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void counterSellsBiggerBatchesToFriendsAndNothingToOutcasts(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        var chestPos = new BlockPos(24, 1, 24);
        var chest = scene.chest(chestPos);
        chest.setItem(0, new ItemStack(Items.EMERALD, 3));
        chest.setItem(1, new ItemStack(Items.DIAMOND, 24));
        var neutral = scene.player();
        var friend = scene.player();
        var honored = scene.player();
        var outcast = scene.player();
        scene.at(5, () -> {
            scene.needs("minecraft:glass", 64);
            scene.plan();
            VillageReputation.add(friend, scene.level, scene.village, 25, "test");
            VillageReputation.add(honored, scene.level, scene.village, 60, "test");
            VillageReputation.add(outcast, scene.level, scene.village, -60, "test");
            var batches = new java.util.LinkedHashMap<String, Integer>();
            for (var entry : List.of(Map.entry("neutral", neutral), Map.entry("friend", friend), Map.entry("honored", honored), Map.entry("outcast", outcast))) {
                var player = entry.getValue();
                scene.useChest(player, chestPos, true);
                var offers = scene.menu(player).getOffers();
                int diamonds = -1;
                boolean buysGlass = false;
                for (var offer : offers) {
                    if (offer.getResult().is(Items.DIAMOND)) diamonds = offer.getResult().getCount();
                    if (offer.getCostA().is(Items.GLASS)) buysGlass = true;
                }
                helper.assertTrue(buysGlass, "The village buys needed glass from every player, " + entry.getKey() + ": " + describe(offers));
                batches.put(entry.getKey(), diamonds);
                player.closeContainer();
            }
            helper.assertTrue(batches.equals(Map.of("neutral", 8, "friend", 12, "honored", 16, "outcast", -1)),
                    "Diamond batches per emerald by reputation (−1 — no offer): " + batches);
            ModConstants.LOGGER.info("[AUL Colonies test] Reputation at the counter: diamonds per emerald {}", batches);
            scene.pass();
        });
    }

    /** Пока окно открыто, предложения идут за сундуком: изумруды унесли — покупка стекла пропала в том же тике. */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void counterOffersAreRecalculatedWhenTheChestEmpties(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        var player = scene.player();
        var chestPos = new BlockPos(24, 1, 24);
        var chest = scene.chest(chestPos);
        chest.setItem(0, new ItemStack(Items.EMERALD, 3));
        scene.at(5, () -> {
            scene.needs("minecraft:glass", 64);
            scene.plan();
            scene.useChest(player, chestPos, true);
            var menu = scene.menu(player);
            helper.assertTrue(menu.getOffers().size() == 1 && menu.getOffers().getFirst().getCostA().is(Items.GLASS),
                    "A single offer for the glass the village needs: " + describe(menu.getOffers()));
            // Сундук опустел (курьер, другой игрок, воронка): изумрудов для платы нет.
            chest.setItem(0, ItemStack.EMPTY);
        });
        scene.at(8, () -> {
            var menu = scene.menu(player);
            helper.assertTrue(menu.getOffers().isEmpty(), "Offers must be recalculated against the empty chest: " + describe(menu.getOffers()));
            player.closeContainer();
            scene.pass();
        });
    }

    // --- P6: репутация ---

    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void firstHitIsForgivenSecondCostsTenAndMonsterKillGivesOne(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        var player = scene.player();
        scene.at(5, () -> {
            var golem = helper.spawn(EntityType.IRON_GOLEM, new BlockPos(26, 1, 26));
            golem.setNoAi(true);
            var id = scene.village.id();
            hit(scene, player, golem);
            helper.assertTrue(VillageReputation.get(player, id) == 0, "The first hit is a warning: " + VillageReputation.get(player, id));
            hit(scene, player, golem);
            helper.assertTrue(VillageReputation.get(player, id) == Reputation.HIT, "The second hit costs 10: " + VillageReputation.get(player, id));
            hit(scene, player, golem);
            helper.assertTrue(VillageReputation.get(player, id) == 2 * Reputation.HIT, "Every next hit costs 10: " + VillageReputation.get(player, id));

            var zombie = helper.spawn(EntityType.ZOMBIE, new BlockPos(22, 1, 22));
            zombie.setNoAi(true);
            ServerLivingEntityEvents.AFTER_DEATH.invoker().afterDeath(zombie, scene.level.damageSources().playerAttack(player));
            helper.assertTrue(VillageReputation.get(player, id) == 2 * Reputation.HIT + Reputation.KILL_MONSTER,
                    "A hostile mob killed on the territory gives +1: " + VillageReputation.get(player, id));
            // Вне территории удар жителя ничего не меняет.
            var far = helper.spawn(EntityType.IRON_GOLEM, new BlockPos(46, 1, 46));
            far.setNoAi(true);
            hit(scene, player, far);
            hit(scene, player, far);
            helper.assertTrue(VillageReputation.get(player, id) == 2 * Reputation.HIT + Reputation.KILL_MONSTER, "Outside the territory nothing changes");
            // Репутация лежит во вложении игрока и копируется при смерти: настоящая гарантия сохранности (кодек вложения).
            helper.assertTrue(VillageReputation.TYPE.isPersistent() && VillageReputation.TYPE.copyOnDeath(), "Reputation survives death and restart");
            scene.pass();
        });
    }

    /**
     * Из склада взяли 16 брёвен (стоимость 1 изумруд) и вернули через 30 тиков; затем положили 32 бревна сверх взятого.
     * Взятое и возвращённое взаимно гасятся, подарок даёт +2 после окна возврата в 30 секунд.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 800)
    public void takenLogsReturnedInTimeCostNothingAndAGiftScoresPlusTwo(GameTestHelper helper) {
        var scene = new Scene(helper, 800);
        var player = scene.player();
        var chestPos = new BlockPos(24, 1, 24);
        var chest = scene.chest(chestPos);
        chest.setItem(0, new ItemStack(Items.OAK_LOG, 64));
        var id = scene.village.id();
        scene.at(5, () -> {
            scene.give(player, new ItemStack(Items.OAK_LOG, 32));
            scene.useChest(player, chestPos, false);
            move(helper, chest, player.getInventory(), Items.OAK_LOG, 16);
        });
        scene.at(5 + STEP, () -> {
            scene.useChest(player, chestPos, false);
            move(helper, player.getInventory(), chest, Items.OAK_LOG, 16);
        });
        scene.at(5 + 2 * STEP, () -> {
            scene.useChest(player, chestPos, false);
            move(helper, player.getInventory(), chest, Items.OAK_LOG, 32);
        });
        scene.at(5 + 3 * STEP, () -> helper.assertTrue(VillageReputation.get(player, id) == 0, "Inside the 30-second window nothing is settled yet"));
        for (int tick = 5 + 3 * STEP + 1; tick < 790; tick++) {
            scene.at(tick, () -> {
                if (VillageReputation.get(player, id) == 0) return;
                helper.assertTrue(VillageReputation.get(player, id) == 2 * Reputation.GIFT_PER_EMERALD,
                        "Returned logs cancel out, 32 extra logs are a gift worth +2: " + VillageReputation.get(player, id));
                ModConstants.LOGGER.info("[AUL Colonies test] Reputation return and gift: +2 settled at tick {}", helper.getTick());
                scene.pass();
            });
        }
    }

    @GameTest(structure = ARENA, environment = REALM, maxTicks = 800)
    public void takenLogsNotReturnedWithinThirtySecondsAreTheft(GameTestHelper helper) {
        var scene = new Scene(helper, 800);
        var player = scene.player();
        var chestPos = new BlockPos(24, 1, 24);
        var chest = scene.chest(chestPos);
        chest.setItem(0, new ItemStack(Items.OAK_LOG, 64));
        var id = scene.village.id();
        scene.at(5, () -> {
            scene.useChest(player, chestPos, false);
            move(helper, chest, player.getInventory(), Items.OAK_LOG, 16);
        });
        scene.at(5 + STEP, () -> helper.assertTrue(VillageReputation.get(player, id) == 0, "The window is still open: nothing settled"));
        for (int tick = 5 + STEP + 1; tick < 790; tick++) {
            scene.at(tick, () -> {
                if (VillageReputation.get(player, id) == 0) return;
                helper.assertTrue(VillageReputation.get(player, id) == Reputation.THEFT_PER_EMERALD,
                        "16 logs are worth one emerald: theft costs 2: " + VillageReputation.get(player, id));
                helper.assertTrue(count(player.getInventory(), Items.OAK_LOG) == 16 && count(chest, Items.OAK_LOG) == 48, "Items stay where they are");
                ModConstants.LOGGER.info("[AUL Colonies test] Reputation theft: -2 settled at tick {}", helper.getTick());
                scene.pass();
            });
        }
    }

    // --- P7: работа игрока на стройке ---

    /** Стройка 7×7 в центре территории; склад материалов — на краю, вне площадки. */
    private static final BlockPos ORIGIN = new BlockPos(21, 1, 20);
    private static final BlockPos SITE_CHEST = new BlockPos(14, 1, 14);

    /**
     * Открытая стройка дома: игрок ставит булыжник в клетки чертежа. Блок не по чертежу не засчитывается; сломать и поставить
     * заново — не новая работа; на 16-м блоке +1 репутации.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void blueprintBlocksInAnOpenSiteAreCreditedOnceAndGiveReputation(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        var player = scene.player();
        scene.chest(SITE_CHEST);
        scene.at(5, () -> {
            stand(scene, player, new BlockPos(24, 1, 30));
            scene.openSite();
            var id = scene.village.id();
            var cells = cobbleCells();
            helper.assertTrue(cells.size() >= 20, "The cottage has a cobblestone ring: " + cells.size());
            for (int i = 0; i < 5; i++) scene.placeCobble(player, cells.get(i));
            helper.assertTrue(wages(player, id) == 5, "Five blueprint blocks: " + wages(player, id));
            // Клетка чертежа, где нужны еловые доски, а не булыжник.
            scene.placeCobble(player, new BlockPos(2, 0, 2));
            helper.assertTrue(wages(player, id) == 5, "A block that is not in the blueprint is not work: " + wages(player, id));
            // Сломать и поставить заново — не новая работа.
            helper.setBlock(ORIGIN.offset(cells.get(0).getX(), cells.get(0).getY(), cells.get(0).getZ()), Blocks.AIR);
            scene.placeCobble(player, cells.get(0));
            helper.assertTrue(wages(player, id) == 5, "Re-placing the same cell is paid once: " + wages(player, id));
            for (int i = 5; i < 15; i++) scene.placeCobble(player, cells.get(i));
            helper.assertTrue(wages(player, id) == 15 && VillageReputation.get(player, id) == 0, "15 blocks, no reputation yet");
            scene.placeCobble(player, cells.get(15));
            helper.assertTrue(wages(player, id) == 16 && VillageReputation.get(player, id) == 1,
                    "The 16th block gives +1 reputation: wages " + wages(player, id) + ", reputation " + VillageReputation.get(player, id));
            scene.pass();
        });
    }

    /** Выплата у прилавка: без изумрудов — сообщение и долг сохранён; с изумрудами — 1 изумруд за 16 блоков из сундука. */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void wagesArePaidInEmeraldsAtTheCounterAndTheDebtStays(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        var player = scene.player();
        var chestPos = new BlockPos(24, 1, 24);
        var chest = scene.chest(chestPos);
        var id = scene.village.id();
        player.setAttached(PlayerWork.TYPE, Map.of(id.value().toString(), 16));
        scene.at(5, () -> {
            scene.useChest(player, chestPos, true);
            helper.assertTrue(wages(player, id) == 16 && count(player.getInventory(), Items.EMERALD) == 0,
                    "No emeralds in the chest: no payment, the debt stays");
            chest.setItem(0, new ItemStack(Items.EMERALD, 2));
            scene.useChest(player, chestPos, true);
            helper.assertTrue(count(player.getInventory(), Items.EMERALD) == 1 && count(chest, Items.EMERALD) == 1 && wages(player, id) == 0,
                    "16 blocks → 1 emerald from the chest: player " + count(player.getInventory(), Items.EMERALD) + ", chest "
                            + count(chest, Items.EMERALD) + ", wages " + wages(player, id));
            // Выплата упала в руку: убираем её в основной инвентарь, прилавок открывается только пустой рукой.
            var reward = player.getMainHandItem().copy();
            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            scene.give(player, reward);
            scene.useChest(player, chestPos, true);
            helper.assertTrue(count(player.getInventory(), Items.EMERALD) == 1 && count(chest, Items.EMERALD) == 1, "Nothing more is owed");
            scene.pass();
        });
    }

    // --- язык сообщений игроку ---

    /**
     * Сообщения склада, выплаты у прилавка и покупки дома на языке клиента: игроку {@code en_us} — без кириллицы, игроку
     * {@code ru_ru} — по-русски. Игроки вошли на сервер ({@link CapturingPlayer#joined}) и запоминают сообщения.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void warehouseCounterAndHouseMessagesFollowTheClientLanguage(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        var id = scene.village.id();
        var english = CapturingPlayer.joined(scene.level, "Ann", "en_us");
        var russian = CapturingPlayer.joined(scene.level, "Boris", "ru_ru");
        scene.at(5, () -> {
            try {
                stand(scene, english, new BlockPos(22, 1, 22));
                stand(scene, russian, new BlockPos(22, 1, 26));
                english.take();
                russian.take();
                var en = new ArrayList<String>();
                var ru = new ArrayList<String>();
                // Склад из переименованного сундука.
                scene.place(english, "Warehouse", new BlockPos(26, 1, 24));
                scene.place(russian, "Склад", new BlockPos(26, 1, 28));
                var enStorage = english.take();
                var ruStorage = russian.take();
                helper.assertTrue(enStorage.stream().anyMatch(line -> line.startsWith("The chest is now a warehouse of \"")), "English warehouse message: " + enStorage);
                helper.assertTrue(ruStorage.stream().anyMatch(line -> line.startsWith("Сундук стал складом деревни «")), "Russian warehouse message: " + ruStorage);
                en.addAll(enStorage);
                ru.addAll(ruStorage);
                // Выплата за стройку у прилавка: сначала без изумрудов, потом с ними.
                var chestPos = new BlockPos(24, 1, 24);
                var chest = scene.chest(chestPos);
                english.setAttached(PlayerWork.TYPE, Map.of(id.value().toString(), 16));
                russian.setAttached(PlayerWork.TYPE, Map.of(id.value().toString(), 16));
                english.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                russian.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                scene.useChest(english, chestPos, true);
                english.closeContainer();
                scene.useChest(russian, chestPos, true);
                russian.closeContainer();
                chest.setItem(0, new ItemStack(Items.EMERALD, 2));
                scene.useChest(english, chestPos, true);
                english.closeContainer();
                scene.useChest(russian, chestPos, true);
                russian.closeContainer();
                var enWages = english.take();
                var ruWages = russian.take();
                helper.assertTrue(enWages.stream().anyMatch(line -> line.contains("no emeralds in this chest to pay for 16 construction blocks"))
                        && enWages.stream().anyMatch(line -> line.contains("construction wages — emeralds: 1")), "English wages: " + enWages);
                helper.assertTrue(ruWages.stream().anyMatch(line -> line.contains("в этом сундуке нет изумрудов"))
                        && ruWages.stream().anyMatch(line -> line.contains("плата за работу на стройке — изумрудов: 1")), "Russian wages: " + ruWages);
                en.addAll(enWages);
                ru.addAll(ruWages);
                // Окно прилавка с излишками склада: заголовок на языке клиента.
                chest.setItem(1, new ItemStack(Items.DIAMOND, 24));
                scene.plan();
                english.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                russian.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                scene.useChest(english, chestPos, true);
                english.closeContainer();
                scene.useChest(russian, chestPos, true);
                russian.closeContainer();
                var enMenu = english.take();
                var ruMenu = russian.take();
                helper.assertTrue(enMenu.stream().anyMatch(line -> line.startsWith("menu: Warehouse \"")) && ruMenu.stream().anyMatch(line -> line.startsWith("menu: Склад «")),
                        "Counter window titles: " + enMenu + " / " + ruMenu);
                en.addAll(enMenu);
                // Покупка дома вне дома деревни — отказ на языке клиента.
                try {
                    scene.server.getCommands().getDispatcher().execute("aul house buy", english.createCommandSourceStack());
                    scene.server.getCommands().getDispatcher().execute("aul house buy", russian.createCommandSourceStack());
                } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                    helper.fail("aul house buy failed to run: " + e.getMessage());
                }
                var enHouse = english.take();
                var ruHouse = russian.take();
                helper.assertTrue(!enHouse.isEmpty() && !ruHouse.isEmpty() && ruHouse.stream().allMatch(PlayerMechanicsGameTest::cyrillic), "House replies: " + enHouse + " / " + ruHouse);
                en.addAll(enHouse);
                ru.addAll(ruHouse);
                helper.assertTrue(en.stream().noneMatch(PlayerMechanicsGameTest::cyrillic), "No Cyrillic for the English client: " + en);
                ModConstants.LOGGER.info("[AUL Colonies test] English player messages: {}", en);
            } finally {
                english.leave();
                russian.leave();
            }
            scene.pass();
        });
    }

    /**
     * Работа на стройке на языке клиента: строка над хотбаром после блока чертежа и сообщение о репутации на 16-м блоке —
     * игроку {@code en_us} без кириллицы, игроку {@code ru_ru} по-русски.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void constructionWorkMessagesFollowTheClientLanguage(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        scene.chest(SITE_CHEST);
        var english = CapturingPlayer.joined(scene.level, "Ann", "en_us");
        var russian = CapturingPlayer.joined(scene.level, "Boris", "ru_ru");
        scene.at(5, () -> {
            try {
                stand(scene, english, new BlockPos(24, 1, 30));
                stand(scene, russian, new BlockPos(24, 1, 30));
                scene.openSite();
                var cells = cobbleCells();
                english.take();
                russian.take();
                for (int i = 0; i < 16; i++) scene.placeCobble(english, cells.get(i));
                for (int i = 16; i < 20; i++) scene.placeCobble(russian, cells.get(i));
                var en = english.take();
                var ru = russian.take();
                helper.assertTrue(en.stream().anyMatch(line -> line.endsWith(": construction blocks 1; wages at the warehouse counter")) && en.size() >= 16
                        && en.stream().noneMatch(PlayerMechanicsGameTest::cyrillic), "English construction messages: " + en);
                helper.assertTrue(ru.stream().anyMatch(line -> line.endsWith(": блоков на стройке 1; плата — у прилавка склада")), "Russian construction messages: " + ru);
                ModConstants.LOGGER.info("[AUL Colonies test] Construction work messages: first '{}', 16th '{}'", en.getFirst(), en.getLast());
            } finally {
                english.leave();
                russian.leave();
            }
            scene.pass();
        });
    }

    private static boolean cyrillic(String text) {
        return text.chars().anyMatch(c -> Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC);
    }

    // --- P8: счёт, дом и налог ---

    /** Положенные в сундук склада изумруды зачисляются на счёт (резерв {@code account:<uuid>}); взятые сначала списываются со счёта. */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 130)
    public void emeraldsPutIntoTheWarehouseCreditTheAccount(GameTestHelper helper) {
        var scene = new Scene(helper, 130);
        var player = scene.player();
        var chestPos = new BlockPos(24, 1, 24);
        var chest = scene.chest(chestPos);
        chest.setItem(0, new ItemStack(Items.EMERALD, 45));
        var id = scene.village.id();
        var owner = "account:" + player.getUUID();
        var ledger = scene.realm.economy().ledger(id);
        scene.at(5, () -> {
            scene.give(player, new ItemStack(Items.EMERALD, 20));
            scene.useChest(player, chestPos, false);
            move(helper, player.getInventory(), chest, Items.EMERALD, 20);
        });
        scene.at(5 + STEP, () -> {
            helper.assertTrue(PlayerHousing.balance(player, id) == 20 && ledger.reservedBy(owner) == 20,
                    "20 emeralds credited, reserved under " + owner + ": " + PlayerHousing.balance(player, id));
            scene.useChest(player, chestPos, false);
            move(helper, chest, player.getInventory(), Items.EMERALD, 5);
        });
        scene.at(5 + 2 * STEP, () -> {
            helper.assertTrue(PlayerHousing.balance(player, id) == 15, "Taking 5 of the own money: balance 15, got " + PlayerHousing.balance(player, id));
            scene.useChest(player, chestPos, false);
            move(helper, chest, player.getInventory(), Items.EMERALD, 30);
        });
        scene.at(5 + 3 * STEP, () -> {
            helper.assertTrue(PlayerHousing.balance(player, id) == 0 && ledger.reservedBy(owner) == 0,
                    "The account covers 15 of the 30 taken, 15 is a theft (settled by reputation): " + PlayerHousing.balance(player, id));
            helper.assertTrue(count(chest, Items.EMERALD) == 30 && count(player.getInventory(), Items.EMERALD) == 35, "Items stay where they are");
            scene.pass();
        });
    }

    /**
     * Дом мода с меткой постройки: игрок со счётом 20 покупает его командой за 16 изумрудов (2 кровати × 8); второй игрок и
     * изгой купить не могут. Налог раз в 7 дней списывается со счёта; не хватает — предупреждение, через день дом возвращается.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 2700)
    public void houseIsBoughtWithTheAccountAndTaxIsChargedOrTheHouseReturns(GameTestHelper helper) {
        var scene = new Scene(helper, 2700);
        var chestPos = new BlockPos(24, 1, 24);
        var chest = scene.chest(chestPos);
        chest.setItem(0, new ItemStack(Items.EMERALD, 64));
        // Покупатель и должник — игроки с английским клиентом: сообщения покупки и налога проверяются на языке клиента.
        var buyer = CapturingPlayer.joined(scene.level, "Buyer", "en_us");
        var rival = scene.player();
        var outcast = scene.player();
        var debtor = CapturingPlayer.joined(scene.level, "Debtor", "en_us");
        var english = new ArrayList<String>();
        var id = scene.village.id();
        var first = new BlockPos(10, 1, 10);
        var second = new BlockPos(30, 1, 10);
        var tax = new int[1];
        var phase = new int[1];
        var warned = new long[1];
        scene.at(5, () -> {
            var houseOne = scene.house(first);
            var houseTwo = scene.house(second);
            stand(scene, buyer, first.offset(3, 0, 3));
            stand(scene, rival, first.offset(3, 0, 3));
            stand(scene, outcast, second.offset(3, 0, 3));
            stand(scene, debtor, second.offset(3, 0, 3));
            PlayerHousing.adjust(buyer, id, 20);
            helper.assertTrue(PlayerHousing.balance(buyer, id) == 20, "Account of 20: " + PlayerHousing.balance(buyer, id));
            VillageReputation.add(outcast, scene.level, scene.village, -100, "test");
            helper.assertTrue(scene.command(outcast, "aul house buy") == 0 && owner(houseTwo) == null, "An outcast cannot buy a house");
            helper.assertTrue(scene.command(rival, "aul house buy") == 0 && owner(houseOne) == null, "No emeralds on the account: no house");
            buyer.take();
            helper.assertTrue(scene.command(buyer, "aul house buy") == 1, "The buyer pays 16 emeralds for the house with 2 beds");
            var bought = buyer.take();
            helper.assertTrue(bought.stream().anyMatch(line -> line.endsWith(": the house is yours for 16 emeralds. Tax is charged every 7 days; for a village member the house is part of the member tax.")),
                    "English purchase message: " + bought);
            english.addAll(bought);
            debtor.take();
            helper.assertTrue(buyer.getStringUUID().equals(owner(houseOne)) && PlayerHousing.balance(buyer, id) == 4,
                    "Owner tag and account: " + owner(houseOne) + ", balance " + PlayerHousing.balance(buyer, id));
            PlayerHousing.adjust(rival, id, 16);
            helper.assertTrue(scene.command(rival, "aul house buy") == 0 && buyer.getStringUUID().equals(owner(houseOne)),
                    "A second player cannot buy a house that has an owner");
            // Налог по прошествии 7 дней: метка оплаты передвигается на 7 дней назад, второй дом — у должника без денег.
            long today = scene.level.getGameTime() / 24000;
            // P14: владелец не член деревни платит кровати × множитель статуса × ставка мэра, без базы.
            tax[0] = net.aulcolonies.governance.Taxation.bill(false, 2, net.aulcolonies.integration.fabric.VillageTaxes.rank(scene.level, scene.village),
                    net.aulcolonies.integration.fabric.VillageTaxes.rate(scene.level, scene.village).orElseThrow()).total();
            retag(houseOne, ".paid.", today - 7);
            houseTwo.addTag("aul_colonies.building.owner." + debtor.getUUID());
            houseTwo.addTag("aul_colonies.building.paid." + (today - 7));
            phase[0] = 1;
            scene.houses = List.of(houseOne, houseTwo);
        });
        for (int tick = 6; tick < 2650; tick++) {
            scene.at(tick, () -> {
                var one = scene.houses == null ? null : scene.houses.get(0);
                var two = scene.houses == null ? null : scene.houses.get(1);
                long today = scene.level.getGameTime() / 24000;
                if (phase[0] == 1 && one.getTags().contains("aul_colonies.building.paid." + today)) {
                    helper.assertTrue(PlayerHousing.balance(buyer, id) == 4 - tax[0], "Tax " + tax[0] + " is charged from the account: " + PlayerHousing.balance(buyer, id));
                    helper.assertTrue(two.getTags().stream().anyMatch(tag -> tag.startsWith("aul_colonies.building.overdue.")),
                            "A debtor with an empty account gets a warning tag: " + two.getTags());
                    helper.assertTrue(debtor.getStringUUID().equals(owner(two)), "The house stays with the debtor for now");
                    var charged = buyer.take();
                    var warning = debtor.take();
                    helper.assertTrue(charged.stream().anyMatch(line -> line.contains(": house tax charged: " + tax[0] + " emerald(s) per 7 days")), "English tax message: " + charged);
                    helper.assertTrue(warning.stream().anyMatch(line -> line.contains(": house tax is " + tax[0] + " emeralds, your balance is too low.")),
                            "English tax warning: " + warning);
                    english.addAll(charged);
                    english.addAll(warning);
                    // Через день после предупреждения дом возвращается деревне (метка предупреждения — вчерашняя).
                    retag(two, ".overdue.", today - 1);
                    warned[0] = helper.getTick();
                    phase[0] = 2;
                } else if (phase[0] == 2 && owner(two) == null) {
                    helper.assertTrue(two.getTags().stream().noneMatch(tag -> tag.contains(".paid.") || tag.contains(".overdue.")), "Tags cleaned: " + two.getTags());
                    helper.assertTrue(buyer.getStringUUID().equals(owner(one)), "The paying owner keeps the house");
                    var returned = debtor.take();
                    helper.assertTrue(returned.stream().anyMatch(line -> line.endsWith(": tax unpaid — the house returned to the village.")), "English return message: " + returned);
                    english.addAll(returned);
                    helper.assertTrue(english.stream().noneMatch(PlayerMechanicsGameTest::cyrillic), "No Cyrillic for the English client: " + english);
                    buyer.leave();
                    debtor.leave();
                    ModConstants.LOGGER.info("[AUL Colonies test] House and tax: bought for 16 of 20, tax {} charged (balance {}), warning at tick {}, house returned at tick {}",
                            tax[0], PlayerHousing.balance(buyer, id), warned[0], helper.getTick());
                    scene.pass();
                }
            });
        }
    }

    // --- вспомогательное ---

    private static void hit(Scene scene, ServerPlayer player, net.minecraft.world.entity.Entity target) {
        AttackEntityCallback.EVENT.invoker().interact(player, scene.level, InteractionHand.MAIN_HAND, target, null);
    }

    private static void stand(Scene scene, ServerPlayer player, BlockPos rel) {
        var abs = scene.helper.absolutePos(rel);
        player.setPos(abs.getX() + 0.5, abs.getY(), abs.getZ() + 0.5);
    }

    private static String owner(Marker marker) {
        return marker.getTags().stream().filter(tag -> tag.startsWith("aul_colonies.building.owner.")).map(tag -> tag.substring("aul_colonies.building.owner.".length()))
                .findFirst().orElse(null);
    }

    /** Заменяет метку с префиксом на метку с днём. */
    private static void retag(Marker marker, String kind, long day) {
        marker.getTags().removeIf(tag -> tag.startsWith("aul_colonies.building" + kind));
        marker.addTag("aul_colonies.building" + kind + day);
    }

    private static int wages(ServerPlayer player, VillageId village) {
        return player.getAttachedOrElse(PlayerWork.TYPE, Map.<String, Integer>of()).getOrDefault(village.value().toString(), 0);
    }

    /** Клетки булыжника нижнего слоя коттеджа: кольцо по краю без угловых брёвен (относительно угла стройки). */
    private static List<BlockPos> cobbleCells() {
        var cells = new ArrayList<BlockPos>();
        for (int x = 1; x <= 5; x++) cells.add(new BlockPos(x, 0, 0));
        for (int x = 1; x <= 5; x++) cells.add(new BlockPos(x, 0, 6));
        for (int z = 1; z <= 5; z++) cells.add(new BlockPos(0, 0, z));
        for (int z = 1; z <= 5; z++) cells.add(new BlockPos(6, 0, z));
        return cells;
    }

    private static void trade(GameTestHelper helper, MerchantMenu menu, ServerPlayer player, int index) {
        // Как пакет выбора сделки на сервере: подсказка, перенос предметов в слоты оплаты, затем забрать результат.
        menu.setSelectionHint(index);
        menu.tryMoveItems(index);
        try {
            menu.clicked(2, 0, ClickType.QUICK_MOVE, player);
        } catch (net.minecraft.ReportedException e) {
            var cause = e.getCause();
            var trace = new StringBuilder(String.valueOf(cause));
            if (cause != null) for (var element : cause.getStackTrace()) { trace.append(" at ").append(element); if (trace.length() > 900) break; }
            helper.fail("The result slot click failed: " + trace);
        }
    }

    private static String describe(List<MerchantOffer> offers) {
        var result = new ArrayList<String>();
        for (var offer : offers) {
            result.add(offer.getCostA().getCount() + "x " + offer.getCostA().getItem() + " → " + offer.getResult().getCount() + "x "
                    + offer.getResult().getItem() + " (uses " + offer.getUses() + "/" + offer.getMaxUses() + ")");
        }
        return result.toString();
    }

    private static int count(Container container, Item item) {
        int count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }

    /** Переносит {@code count} предметов вида между контейнерами; нехватка или переполнение — ошибка теста. */
    private static void move(GameTestHelper helper, Container from, Container to, Item item, int count) {
        int left = count;
        for (int slot = 0; slot < from.getContainerSize() && left > 0; slot++) {
            var stack = from.getItem(slot);
            if (!stack.is(item)) continue;
            int taken = Math.min(left, stack.getCount());
            stack.shrink(taken);
            left -= taken;
        }
        if (left > 0) helper.fail("Not enough " + item + " to move: " + left + " missing");
        left = count;
        var order = new ArrayList<Integer>();
        // В инвентарь игрока — сначала в основную часть, чтобы выбранный слот руки оставался пустым.
        if (to instanceof net.minecraft.world.entity.player.Inventory) for (int slot = 9; slot < 36; slot++) order.add(slot);
        for (int slot = 0; slot < to.getContainerSize(); slot++) if (!order.contains(slot)) order.add(slot);
        for (int slot : order) {
            if (left <= 0) break;
            var stack = to.getItem(slot);
            if (stack.isEmpty()) {
                int put = Math.min(left, item.getDefaultMaxStackSize());
                to.setItem(slot, new ItemStack(item, put));
                left -= put;
            } else if (stack.is(item) && stack.getCount() < stack.getMaxStackSize()) {
                int put = Math.min(left, stack.getMaxStackSize() - stack.getCount());
                stack.grow(put);
                left -= put;
            }
        }
        if (left > 0) helper.fail("No room for " + item + ": " + left);
        from.setChanged();
        to.setChanged();
    }

    private static final class Scene {
        final GameTestHelper helper;
        final ServerLevel level;
        final MinecraftServer server;
        final RealRealm.Realm realm;
        final Village village;
        List<Marker> houses;
        private boolean released;

        Scene(GameTestHelper helper, int maxTicks) {
            this.helper = helper;
            this.level = helper.getLevel();
            this.server = level.getServer();
            for (int x = 0; x < 48; x++) {
                for (int z = 0; z < 48; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            }
            this.realm = RealRealm.acquire(server, maxTicks);
            var center = helper.absolutePos(CENTER);
            this.village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                    center.getX(), center.getY(), center.getZ()), RADIUS, Set.of(), VillageState.ACTIVE, 0);
            realm.session().villages().register(village);
        }

        /** Шаг сценария; исключение снимает подмену сессии, чтобы не испортить соседние сценарии. */
        void at(int tick, Runnable step) {
            helper.runAtTickTime(tick, () -> {
                try {
                    step.run();
                } catch (RuntimeException | Error e) {
                    finish();
                    throw e;
                }
            });
        }

        void pass() {
            finish();
            helper.succeed();
        }

        private void finish() {
            if (released) return;
            released = true;
            RealRealm.release(server);
        }

        /** Фейковый игрок рядом со складом (меню прилавка закрывается, если игрок дальше 8 блоков от сундука). */
        ServerPlayer player() {
            var player = helper.makeMockServerPlayerInLevel();
            stand(this, player, new BlockPos(22, 1, 22));
            return player;
        }

        /** Предмет в основной инвентарь (не в выбранный слот руки: рука при нажатии по сундуку должна быть пустой). */
        void give(ServerPlayer player, ItemStack stack) {
            var inventory = player.getInventory();
            for (int slot = 9; slot < 36; slot++) {
                if (inventory.getItem(slot).isEmpty()) {
                    inventory.setItem(slot, stack);
                    return;
                }
            }
            helper.fail("No room in the player inventory");
        }

        VillageLocation location(BlockPos abs) {
            return new VillageLocation(level.dimension().identifier().toString(), abs.getX(), abs.getY(), abs.getZ());
        }

        /** Обычный сундук поселения, зарегистрированный как склад. */
        ChestBlockEntity chest(BlockPos rel) {
            helper.setBlock(rel, Blocks.CHEST);
            var abs = helper.absolutePos(rel);
            var registration = SettlementContainers.register(level, village, realm.session().warehouses(), abs);
            helper.assertTrue(registration.outcome().success(), "Chest must be registered: " + registration);
            return (ChestBlockEntity) level.getBlockEntity(abs);
        }

        /** Игрок ставит сундук из предмета (с именем или без): настоящая установка через {@code BlockItem}. Возвращает абсолютную позицию. */
        BlockPos place(ServerPlayer player, String name, BlockPos rel) {
            var stack = new ItemStack(Items.CHEST);
            if (name != null) stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
            player.setItemInHand(InteractionHand.MAIN_HAND, stack);
            helper.placeAt(player, stack, rel.below(), Direction.UP);
            var abs = helper.absolutePos(rel);
            helper.assertTrue(level.getBlockState(abs).is(Blocks.CHEST), "The chest must be placed at " + rel);
            return abs;
        }

        void placeCobble(ServerPlayer player, BlockPos cell) {
            var rel = ORIGIN.offset(cell.getX(), cell.getY(), cell.getZ());
            var stack = new ItemStack(Items.COBBLESTONE, 64);
            player.setItemInHand(InteractionHand.MAIN_HAND, stack);
            helper.placeAt(player, stack, rel.below(), Direction.UP);
            helper.assertTrue(level.getBlockState(helper.absolutePos(rel)).is(Blocks.COBBLESTONE), "Cobblestone must be placed at " + rel);
        }

        /** Shift+ПКМ пустой рукой (прилавок) или обычное нажатие по сундуку склада — тем же Fabric-событием, что и в игре. */
        void useChest(ServerPlayer player, BlockPos rel, boolean shift) {
            var abs = helper.absolutePos(rel);
            helper.assertTrue(player.getMainHandItem().isEmpty(), "The hand must be empty: " + player.getMainHandItem());
            player.setShiftKeyDown(shift);
            UseBlockCallback.EVENT.invoker().interact(player, level, InteractionHand.MAIN_HAND, new BlockHitResult(abs.getCenter(), Direction.UP, abs, false));
        }

        MerchantMenu menu(ServerPlayer player) {
            helper.assertTrue(player.containerMenu instanceof MerchantMenu, "The counter must open the trade menu, got " + player.containerMenu);
            return (MerchantMenu) player.containerMenu;
        }

        int offer(List<MerchantOffer> offers, Item item, boolean villageBuys) {
            for (int index = 0; index < offers.size(); index++) {
                var offer = offers.get(index);
                if (villageBuys ? offer.getCostA().is(item) : offer.getResult().is(item)) return index;
            }
            helper.fail("No " + (villageBuys ? "buying " : "selling ") + item + " offer in " + describe(offers));
            return -1;
        }

        /** Нехватка стройки: поселению нужен предмет в таком количестве. */
        void needs(String item, long count) {
            realm.economy().submitConstruction(village.id(), "test", List.of(new MaterialRequest("need", item, count, 500)));
        }

        net.aulcolonies.integration.fabric.VillageRequests.Snapshot plan() {
            var snapshot = realm.economy().requests().evaluate(server, realm.session(), realm.economy(), village);
            helper.assertTrue(snapshot.isPresent(), "The plan must be computed");
            return snapshot.get();
        }

        Map<String, Long> totals(Container... containers) {
            var result = new TreeMap<String, Long>();
            for (var container : containers) {
                for (int slot = 0; slot < container.getContainerSize(); slot++) {
                    var stack = container.getItem(slot);
                    if (!stack.isEmpty()) result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
                }
            }
            return result;
        }

        Map<String, Long> totals(ChestBlockEntity chest, ServerPlayer player) { return totals(chest, player.getInventory()); }

        /** Открытая стройка коттеджа с материалами в сундуке склада. */
        void openSite() {
            var library = BlueprintLibrary.load(server.getResourceManager());
            var cottage = library.blueprints().get(COTTAGE);
            helper.assertTrue(cottage != null, "Missing " + COTTAGE);
            var chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(SITE_CHEST));
            int slot = 0;
            for (var entry : cottage.materials().items().entrySet()) {
                var item = BuiltInRegistries.ITEM.getValue(Identifier.parse(entry.getKey()));
                int left = entry.getValue();
                while (left > 0) {
                    int size = Math.min(left, item.getDefaultMaxStackSize());
                    chest.setItem(slot++, new ItemStack(item, size));
                    left -= size;
                }
            }
            var result = realm.session().citizens().constructions().start(level, village, cottage, helper.absolutePos(ORIGIN),
                    BlueprintTransform.IDENTITY, realm.economy(), realm.session().warehouses());
            helper.assertTrue(result.started(), "Construction must start: " + result.message());
        }

        /** Метка построенного модом дома (как у достроенного): чертёж коттеджа в точке установки. */
        Marker house(BlockPos rel) {
            var marker = EntityType.MARKER.create(level, EntitySpawnReason.TRIGGERED);
            var origin = helper.absolutePos(rel);
            marker.setPos(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5);
            marker.addTag("aul_colonies.building");
            marker.addTag("aul_colonies.building.village." + village.id().value());
            marker.addTag("aul_colonies.building.blueprint." + COTTAGE);
            marker.addTag("aul_colonies.building.turns.0");
            level.addFreshEntity(marker);
            return marker;
        }

        /** Выполняет команду от имени игрока: код результата, 0 — отказ. */
        int command(ServerPlayer player, String command) {
            try {
                return server.getCommands().getDispatcher().execute(command, player.createCommandSourceStack());
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                helper.fail("Command failed to run: " + command + ": " + e.getMessage());
                return -1;
            }
        }
    }
}
