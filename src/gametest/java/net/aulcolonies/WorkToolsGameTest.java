package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.MaterialRequest;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.integration.fabric.LightingSurvey;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageEconomy;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.block.FarmBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Инструменты и работы стражника, каменотёса и фермера на настоящих предметах склада: факел на тёмное место, голем из четырёх
 * железных блоков и тыквы, кирка каменотёса (без неё не копает, с ней изнашивается), мотыга фермера (новые грядки у воды).
 * Сессия и поселение у каждого сценария собственные (не настоящая сессия мода); поселение регистрируется напрямую, роли жителям
 * назначает сценарий и закрепляет их, чтобы планировщик ролей их не менял. Сверка предметов: склад, инвентарь жителя и земля.
 * Сценарии стражника идут с {@code skyAccess}: без него арену накрывает потолок из барьеров, и карта высот (по ней стражник ищет
 * землю) видит барьер вместо земли.
 */
public final class WorkToolsGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String TORCH = "minecraft:torch";

    // --- стражник ---

    /**
     * Тёмная деревня в загоне, на складе 16 настоящих факелов: стражник берёт их, ставит на тёмные места территории и относит
     * остаток обратно. Факелов стоит не больше, чем было взято; шаг между ними не меньше 4; обход {@link LightingSurvey} пуст.
     * Сверка: факелы в мире + факелы на складе = 16.
     */
    @GameTest(structure = ARENA, maxTicks = 2400, skyAccess = true)
    public void guardPlacesRealTorchesFromTheWarehouseOnDarkSpots(GameTestHelper helper) {
        var world = World.create(helper, new BlockPos(17, 1, 17), 9, 2400);
        world.pen(4, 30);
        var chest = world.chest(new BlockPos(12, 1, 12));
        chest.setItem(0, new ItemStack(Items.TORCH, 16));
        var guard = world.worker(Profession.GUARD, new BlockPos(17, 1, 19));
        int darkAtStart = LightingSurvey.darkSpots(world.level, world.village, 64).size();
        helper.assertTrue(darkAtStart > 0, "The village starts dark");
        world.run(2300);
        helper.succeedWhen(() -> {
            var spots = LightingSurvey.darkSpots(world.level, world.village, 64);
            var torches = world.blocks(Blocks.TORCH, 0, 34);
            helper.assertTrue(!torches.isEmpty() && spots.isEmpty(), "Dark spots left: " + spots + ", torches " + torches + ", stage " + world.stage(guard));
            helper.assertTrue(count(guard.getInventory(), Items.TORCH) == 0 && count(chest, Items.TORCH) + torches.size() == 16 && world.dropped(Items.TORCH) == 0,
                    "Torches: " + torches.size() + " placed, " + count(chest, Items.TORCH) + " in the chest, " + count(guard.getInventory(), Items.TORCH) + " carried");
            for (int a = 0; a < torches.size(); a++) {
                for (int b = a + 1; b < torches.size(); b++) {
                    var one = torches.get(a);
                    var two = torches.get(b);
                    helper.assertTrue(Math.abs(one.getX() - two.getX()) + Math.abs(one.getZ() - two.getZ()) >= 4, "Torches too close: " + one + " and " + two);
                }
            }
            for (var torch : torches) {
                helper.assertTrue(world.level.getBlockState(torch.below()).is(Blocks.DIRT), "Torches stand on the ground only: " + torch);
            }
            ModConstants.LOGGER.info("[AUL Colonies test] Guard lighting: {} dark spots at the start, {} torches placed from 16 on the warehouse, {} returned to the chest, all lit at tick {}",
                    darkAtStart, torches.size(), count(chest, Items.TORCH), helper.getTick());
            world.finish();
        });
    }

    /**
     * {@code mob_griefing=false} (только на время тика сессии): стражник не ставит ни одного факела и не забирает их со склада;
     * после возврата правила — освещает территорию как обычно.
     */
    @GameTest(structure = ARENA, maxTicks = 2400, skyAccess = true)
    public void guardPlacesNoTorchesWithoutMobGriefingAndLightsAfterwards(GameTestHelper helper) {
        var world = World.create(helper, new BlockPos(17, 1, 17), 9, 2400);
        world.pen(4, 30);
        var chest = world.chest(new BlockPos(12, 1, 12));
        chest.setItem(0, new ItemStack(Items.TORCH, 16));
        var guard = world.worker(Profession.GUARD, new BlockPos(17, 1, 19));
        helper.assertTrue(!LightingSurvey.darkSpots(world.level, world.village, 64).isEmpty(), "The village starts dark");
        var server = world.level.getServer();
        var rules = world.level.getGameRules();
        int pause = 600;
        for (int tick = 1; tick <= 2300; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> {
                if (now > pause) {
                    world.session.citizens().tick(server);
                    return;
                }
                var previous = rules.get(GameRules.MOB_GRIEFING);
                rules.set(GameRules.MOB_GRIEFING, false, server);
                try {
                    world.session.citizens().tick(server);
                } finally {
                    rules.set(GameRules.MOB_GRIEFING, previous, server);
                }
                if (now == pause) {
                    helper.assertTrue(world.blocks(Blocks.TORCH, 0, 34).isEmpty() && count(chest, Items.TORCH) == 16 && count(guard.getInventory(), Items.TORCH) == 0,
                            "No torch moves while mobs may not grief: placed " + world.blocks(Blocks.TORCH, 0, 34).size() + ", chest " + count(chest, Items.TORCH)
                                    + ", stage " + world.stage(guard));
                }
            });
        }
        helper.succeedWhen(() -> {
            var spots = LightingSurvey.darkSpots(world.level, world.village, 64);
            var torches = world.blocks(Blocks.TORCH, 0, 34);
            helper.assertTrue(helper.getTick() > pause && !torches.isEmpty() && spots.isEmpty(), "Lit after the rule is back: dark " + spots + ", torches " + torches);
            helper.assertTrue(count(chest, Items.TORCH) + torches.size() + count(guard.getInventory(), Items.TORCH) + world.dropped(Items.TORCH) == 16, "Torches balance");
            ModConstants.LOGGER.info("[AUL Colonies test] Guard without mob griefing: no torch for {} ticks, then {} torches, all lit at tick {}", pause, torches.size(), helper.getTick());
            world.finish();
        });
    }

    /** Голем: 8 жителей, на складе 4 железных блока и вырезанная тыква — стражник собирает голема; материалы списаны. */
    @GameTest(structure = ARENA, maxTicks = 2400, skyAccess = true)
    public void guardBuildsAnIronGolemFromFourIronBlocksAndAPumpkin(GameTestHelper helper) {
        var world = World.create(helper, new BlockPos(24, 1, 24), 14, 2400);
        world.ground(0, 47);
        var chest = world.chest(new BlockPos(22, 1, 24));
        chest.setItem(0, new ItemStack(Items.IRON_BLOCK, 4));
        chest.setItem(1, new ItemStack(Items.CARVED_PUMPKIN, 1));
        var guard = world.worker(Profession.GUARD, new BlockPos(24, 1, 26));
        for (int index = 0; index < 7; index++) {
            var resident = helper.spawn(EntityType.VILLAGER, new BlockPos(18 + 2 * index, 1, 20));
            resident.setNoAi(true);
        }
        helper.assertTrue(world.level.getEntitiesOfClass(IronGolem.class, world.arena()).isEmpty(), "No golem at the start");
        world.run(2300);
        helper.succeedWhen(() -> {
            var golems = world.level.getEntitiesOfClass(IronGolem.class, world.arena());
            helper.assertTrue(golems.size() == 1, "One golem must stand: " + golems + ", stage " + world.stage(guard));
            helper.assertTrue(!golems.getFirst().isPlayerCreated(), "The golem belongs to the village, not to a player");
            helper.assertTrue(count(chest, Items.IRON_BLOCK) == 0 && count(chest, Items.CARVED_PUMPKIN) == 0 && count(guard.getInventory(), Items.IRON_BLOCK) == 0
                            && count(guard.getInventory(), Items.CARVED_PUMPKIN) == 0 && world.blocks(Blocks.IRON_BLOCK, 0, 47).isEmpty()
                            && world.blocks(Blocks.CARVED_PUMPKIN, 0, 47).isEmpty(),
                    "Four iron blocks and the pumpkin were spent: chest " + contents(chest));
            helper.assertTrue(world.dropped(Items.IRON_BLOCK) == 0 && world.dropped(Items.CARVED_PUMPKIN) == 0, "Nothing is left on the ground");
            ModConstants.LOGGER.info("[AUL Colonies test] Guard golem: golem stands at tick {}, 4 iron blocks and the pumpkin spent, 8 residents", helper.getTick());
            world.finish();
        });
    }

    // --- каменотёс ---

    /**
     * Без кирки каменотёс не копает: заказ булыжника получает отметку «нет кирки», блоки карьера целы. Следующий пересчёт плана
     * отдаёт булыжник игроку и просит кирку (норма {@code need:tools/pickaxe}).
     */
    @GameTest(structure = ARENA, maxTicks = 500)
    public void quarrymanWithoutAPickaxeDoesNotDigAndTheOrderGoesToThePlayer(GameTestHelper helper) {
        var world = World.create(helper, new BlockPos(17, 1, 17), 12, 500);
        world.quarryGround();
        world.chest(new BlockPos(8, 1, 17));
        var quarryman = world.worker(Profession.QUARRYMAN, new BlockPos(11, 1, 11));
        // Без кирки ходить некуда: без ИИ житель не уйдёт за границу территории раньше первого обхода (нестабильность общего прогона).
        quarryman.setNoAi(true);
        world.pit(new BlockPos(10, 1, 10));
        var stone = world.blocks(Blocks.STONE, 0, 47).size();
        world.economy.submitConstruction(world.village.id(), "test", List.of(new MaterialRequest("cobble", "minecraft:cobblestone", 32, 500)));
        var first = world.plan();
        helper.assertTrue(first.plan().orders().stream().anyMatch(order -> order.profession() == Profession.QUARRYMAN && order.item().id().equals("minecraft:cobblestone")),
                "The plan first gives cobblestone to the quarryman: " + first.plan().orders());
        helper.assertTrue(first.plan().player().getOrDefault("minecraft:cobblestone", 0L) == 0, "…not to the player: " + first.plan().player());
        world.run(300);
        helper.runAtTickTime(300, () -> {
            var marks = world.session.citizens().orders().unavailable(world.village.id(), world.level.getGameTime());
            helper.assertTrue("нет кирки".equals(marks.get("minecraft:cobblestone")), "The order is marked as unavailable: " + marks + ", stage " + world.stage(quarryman)
                    + ", home " + CitizenRoles.home(quarryman) + " of " + world.village.id() + ", role " + CitizenRoles.get(quarryman) + ", at " + quarryman.blockPosition()
                    + ", village " + world.village.center() + ", alive " + quarryman.isAlive());
            helper.assertTrue(world.blocks(Blocks.STONE, 0, 47).size() == stone && count(quarryman.getInventory(), Items.COBBLESTONE) == 0,
                    "Nothing is dug without a pickaxe");
            var second = world.plan();
            helper.assertTrue(second.plan().player().getOrDefault("minecraft:cobblestone", 0L) == 32
                            && second.plan().orders().stream().noneMatch(order -> order.profession() == Profession.QUARRYMAN),
                    "Now cobblestone goes to the player: " + second.plan().player() + ", " + second.plan().orders());
            helper.assertTrue(second.plan().requests().stream().anyMatch(resolution -> resolution.request().id().startsWith("need:tools/pickaxe")),
                    "A pickaxe is requested: " + second.plan().requests().stream().map(resolution -> resolution.request().id()).toList());
            ModConstants.LOGGER.info("[AUL Colonies test] Quarryman without a pickaxe: first plan quarryman order, mark '{}' at tick 300, second plan player {}",
                    marks.get("minecraft:cobblestone"), second.plan().player());
            world.finish();
            helper.succeed();
        });
    }

    /**
     * С киркой на складе каменотёс берёт её (резерв поездки снимается) и копает карьер: каждый блок — настоящий булыжник, кирка
     * изнашивается ровно на единицу за блок. Сверка: снятые камни = булыжник в инвентаре, на складе и на земле.
     */
    @GameTest(structure = ARENA, maxTicks = 1200)
    public void quarrymanTakesThePickaxeFromTheWarehouseDigsAndWearsItOut(GameTestHelper helper) {
        var world = World.create(helper, new BlockPos(17, 1, 17), 12, 1200);
        world.quarryGround();
        var chest = world.chest(new BlockPos(8, 1, 17));
        chest.setItem(0, new ItemStack(Items.STONE_PICKAXE));
        var quarryman = world.worker(Profession.QUARRYMAN, new BlockPos(11, 1, 11));
        // ИИ — после первого обхода жителей (тик 40): в общем прогоне житель однажды ушёл с территории раньше и работником не стал
        // (найден за пределами арены с верными тегами). Работник, раз начав работу, остаётся в учёте и вне территории.
        quarryman.setNoAi(true);
        helper.runAtTickTime(41, () -> quarryman.setNoAi(false));
        world.pit(new BlockPos(10, 1, 10));
        var stone = world.blocks(Blocks.STONE, 0, 47).size();
        world.session.citizens().orders().publish(world.village.id(), "test",
                List.of(new WorkOrder("cobble", Profession.QUARRYMAN, ItemSpec.parse("minecraft:cobblestone"), 64, 300, "", "test")));
        world.run(1100);
        helper.succeedWhen(() -> {
            int dug = stone - world.blocks(Blocks.STONE, 0, 47).size();
            helper.assertTrue(dug >= 8, "The quarryman digs: " + dug + " blocks, stage " + world.stage(quarryman) + ", alive " + quarryman.isAlive()
                    + ", at " + helper.relativePos(quarryman.blockPosition()) + ", tags " + quarryman.getTags());
            ItemStack pickaxe = ItemStack.EMPTY;
            for (var stack : stacks(quarryman.getInventory())) if (stack.is(Items.STONE_PICKAXE)) pickaxe = stack;
            helper.assertTrue(!pickaxe.isEmpty() && count(chest, Items.STONE_PICKAXE) == 0, "The pickaxe moved from the chest to the quarryman");
            helper.assertTrue(pickaxe.getDamageValue() == dug, "Wear is one point per block: damage " + pickaxe.getDamageValue() + ", dug " + dug);
            long cobble = count(quarryman.getInventory(), Items.COBBLESTONE) + count(chest, Items.COBBLESTONE) + world.dropped(Items.COBBLESTONE);
            helper.assertTrue(cobble == dug, "Every dug stone is a cobblestone: " + cobble + " of " + dug);
            helper.assertTrue(world.economy.ledger(world.village.id()).reservations().stream().noneMatch(entry -> entry.owner().startsWith("task:tool:")),
                    "The trip reservation is released: " + world.economy.ledger(world.village.id()).reservations());
            ModConstants.LOGGER.info("[AUL Colonies test] Quarryman pickaxe: {} stone blocks dug by tick {}, pickaxe damage {}, cobblestone {}", dug, helper.getTick(),
                    pickaxe.getDamageValue(), cobble);
            world.finish();
        });
    }

    /**
     * Два каменотёса и одна кирка на складе: её берёт ровно один (резерв поездки за инструментом), второй остаётся без кирки;
     * кирка не раздваивается — на складе, у жителей и на земле одна. Копает только тот, у кого кирка.
     */
    @GameTest(structure = ARENA, maxTicks = 700)
    public void twoQuarrymenDoNotShareOnePickaxe(GameTestHelper helper) {
        var world = World.create(helper, new BlockPos(17, 1, 17), 12, 700);
        world.quarryGround();
        var chest = world.chest(new BlockPos(8, 1, 17));
        chest.setItem(0, new ItemStack(Items.STONE_PICKAXE));
        var first = world.worker(Profession.QUARRYMAN, new BlockPos(11, 1, 11));
        var second = world.worker(Profession.QUARRYMAN, new BlockPos(13, 1, 11));
        for (var quarryman : List.of(first, second)) {
            // ИИ — после первого обхода жителей (тик 40), чтобы житель не ушёл с территории раньше.
            quarryman.setNoAi(true);
            helper.runAtTickTime(41, () -> quarryman.setNoAi(false));
        }
        world.pit(new BlockPos(10, 1, 10));
        world.session.citizens().orders().publish(world.village.id(), "test",
                List.of(new WorkOrder("cobble", Profession.QUARRYMAN, ItemSpec.parse("minecraft:cobblestone"), 64, 300, "", "test")));
        world.run(600);
        helper.runAtTickTime(600, () -> {
            int holders = 0;
            for (var quarryman : List.of(first, second)) if (count(quarryman.getInventory(), Items.STONE_PICKAXE) > 0) holders++;
            long pickaxes = count(chest, Items.STONE_PICKAXE) + count(first.getInventory(), Items.STONE_PICKAXE) + count(second.getInventory(), Items.STONE_PICKAXE)
                    + world.dropped(Items.STONE_PICKAXE);
            helper.assertTrue(holders == 1 && pickaxes == 1 && count(chest, Items.STONE_PICKAXE) == 0,
                    "Exactly one quarryman holds the only pickaxe: holders " + holders + ", pickaxes " + pickaxes + ", stages " + world.stage(first) + " / " + world.stage(second));
            ModConstants.LOGGER.info("[AUL Colonies test] Two quarrymen, one pickaxe: one holder, stages {} / {}", world.stage(first), world.stage(second));
            world.finish();
            helper.succeed();
        });
    }

    /**
     * Смена роли: каменотёс с киркой со склада накопал камня, затем стал фермером — перед новой работой он сдаёт на склад
     * груз прежней роли вместе с киркой (инструмент не остаётся у жителя другой профессии). Кирка одна, у жителя её нет.
     */
    @GameTest(structure = ARENA, maxTicks = 1400)
    public void aQuarrymanWhoChangesRoleReturnsThePickaxeToTheWarehouse(GameTestHelper helper) {
        var world = World.create(helper, new BlockPos(17, 1, 17), 12, 1400);
        world.quarryGround();
        var chest = world.chest(new BlockPos(8, 1, 17));
        chest.setItem(0, new ItemStack(Items.STONE_PICKAXE));
        var quarryman = world.worker(Profession.QUARRYMAN, new BlockPos(11, 1, 11));
        quarryman.setNoAi(true);
        helper.runAtTickTime(41, () -> quarryman.setNoAi(false));
        world.pit(new BlockPos(10, 1, 10));
        world.session.citizens().orders().publish(world.village.id(), "test",
                List.of(new WorkOrder("cobble", Profession.QUARRYMAN, ItemSpec.parse("minecraft:cobblestone"), 64, 300, "", "test")));
        var switchedAt = new int[] {-1};
        world.run(1300);
        for (int tick = 50; tick <= 1300; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> {
                if (switchedAt[0] < 0 && count(quarryman.getInventory(), Items.STONE_PICKAXE) == 1 && count(quarryman.getInventory(), Items.COBBLESTONE) >= 2) {
                    CitizenRoles.set(quarryman, Profession.FARMER);
                    switchedAt[0] = now;
                }
            });
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(switchedAt[0] > 0, "The quarryman took the pickaxe and dug before the switch: stage " + world.stage(quarryman));
            helper.assertTrue(count(quarryman.getInventory(), Items.STONE_PICKAXE) == 0 && count(chest, Items.STONE_PICKAXE) == 1,
                    "The pickaxe is back on the warehouse: chest " + count(chest, Items.STONE_PICKAXE) + ", carried " + count(quarryman.getInventory(), Items.STONE_PICKAXE)
                            + ", stage " + world.stage(quarryman));
            helper.assertTrue(count(quarryman.getInventory(), Items.COBBLESTONE) == 0 && count(chest, Items.COBBLESTONE) >= 2, "The dug stone is delivered too");
            helper.assertTrue(quarryman.getTags().stream().noneMatch(tag -> tag.startsWith("aul_colonies.handover.")), "The handover is finished: " + quarryman.getTags());
            ModConstants.LOGGER.info("[AUL Colonies test] Role change: quarryman became a farmer at tick {}, pickaxe back on the warehouse by tick {}, cobblestone {}",
                    switchedAt[0], helper.getTick(), count(chest, Items.COBBLESTONE));
            world.finish();
        });
    }

    // --- фермер ---

    /**
     * Поле 3×3 вокруг фермера (восемь грядок с растущей пшеницей), вода в четырёх блоках, на складе мотыга, в инвентаре семена.
     * Заказ пшеницы: свободных грядок нет, поэтому фермер берёт мотыгу, вспахивает землю рядом с полем (единица износа) и засевает её.
     */
    @GameTest(structure = ARENA, maxTicks = 700)
    public void farmerTillsNewFarmlandNextToWaterWithAHoeAndSowsIt(GameTestHelper helper) {
        var field = Field.create(helper, true, true, 700);
        field.world.run(600);
        helper.succeedWhen(() -> {
            helper.assertTrue(field.farmland() == 9, "A new farmland next to the field: " + field.farmland() + ", stage " + field.world.stage(field.farmer));
            helper.assertTrue(field.world.level.getBlockState(field.worker.above()).is(Blocks.WHEAT), "The new bed is sown with wheat");
            ItemStack hoe = ItemStack.EMPTY;
            for (var stack : stacks(field.farmer.getInventory())) if (stack.is(Items.STONE_HOE)) hoe = stack;
            helper.assertTrue(!hoe.isEmpty() && hoe.getDamageValue() == 1 && count(field.chest, Items.STONE_HOE) == 0, "One tilling wore the hoe by one point");
            helper.assertTrue(count(field.farmer.getInventory(), Items.WHEAT_SEEDS) == 15, "One seed was sown: " + count(field.farmer.getInventory(), Items.WHEAT_SEEDS));
            ModConstants.LOGGER.info("[AUL Colonies test] Farmer tilling: 9th farmland sown at tick {}, hoe damage {}, seeds 15 of 16", helper.getTick(), hoe.getDamageValue());
            field.world.finish();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 500)
    public void farmerDoesNotTillWithoutWaterOrWithoutAHoe(GameTestHelper helper) {
        var dry = Field.create(helper, false, true, 500);
        dry.world.run(450);
        helper.runAtTickTime(450, () -> {
            helper.assertTrue(dry.farmland() == 8, "Land without water within 4 blocks is not tilled: " + dry.farmland());
            helper.assertTrue(dry.world.level.getBlockState(dry.worker).is(Blocks.DIRT), "The dirt stays dirt");
            dry.world.finish();
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 500)
    public void farmerWithoutAHoeTillsNothing(GameTestHelper helper) {
        var field = Field.create(helper, true, false, 500);
        field.world.run(450);
        helper.runAtTickTime(450, () -> {
            helper.assertTrue(field.farmland() == 8, "Without a hoe nothing is tilled: " + field.farmland());
            helper.assertTrue(count(field.farmer.getInventory(), Items.STONE_HOE) == 0, "No hoe anywhere");
            field.world.finish();
            helper.succeed();
        });
    }

    /** Поле 3×3 в центре арены: восемь грядок, в центре — земля, где стоит неподвижный фермер; склад в двух блоках к западу. */
    private static final class Field {
        final World world;
        final Villager farmer;
        final ChestBlockEntity chest;
        /** Земля под фермером (абсолютная позиция). */
        final BlockPos worker;

        private Field(World world, Villager farmer, ChestBlockEntity chest, BlockPos worker) {
            this.world = world;
            this.farmer = farmer;
            this.chest = chest;
            this.worker = worker;
        }

        static Field create(GameTestHelper helper, boolean water, boolean hoe, int ticks) {
            var world = World.create(helper, new BlockPos(23, 1, 23), 9, ticks);
            world.ground(0, 47);
            var center = new BlockPos(23, 1, 23);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    var plot = center.offset(dx, 0, dz);
                    helper.setBlock(plot.below(), Blocks.FARMLAND.defaultBlockState().setValue(FarmBlock.MOISTURE, FarmBlock.MAX_MOISTURE));
                    helper.setBlock(plot, Blocks.WHEAT.defaultBlockState());
                }
            }
            if (water) helper.setBlock(new BlockPos(27, 0, 23), Blocks.WATER);
            var chest = world.chest(new BlockPos(21, 1, 23));
            if (hoe) chest.setItem(0, new ItemStack(Items.STONE_HOE));
            var farmer = world.worker(Profession.FARMER, center);
            // Фермер неподвижен: земля под ним — ближайшая к полю, до неё и до склада он дотягивается без ходьбы.
            farmer.setNoAi(true);
            farmer.getInventory().setItem(0, new ItemStack(Items.WHEAT_SEEDS, 16));
            world.session.citizens().orders().publish(world.village.id(), "test",
                    List.of(new WorkOrder("wheat", Profession.FARMER, ItemSpec.parse("minecraft:wheat"), 64, 300, "", "test")));
            return new Field(world, farmer, chest, helper.absolutePos(center.below()));
        }

        int farmland() {
            return world.blocks(Blocks.FARMLAND, -1, 47).size();
        }
    }

    // --- окружение ---

    static final class World {
        final GameTestHelper helper;
        final net.minecraft.server.level.ServerLevel level;
        final ServerSession session;
        final VillageEconomy economy;
        final Village village;

        private World(GameTestHelper helper, ServerSession session, VillageEconomy economy, Village village) {
            this.helper = helper;
            this.level = helper.getLevel();
            this.session = session;
            this.economy = economy;
            this.village = village;
        }

        /** Поселение с центром {@code center} (относительно арены), сессия без квот профессий; экономика привязана, как на первом тике. */
        static World create(GameTestHelper helper, BlockPos center, int radius, int ticks) {
            var level = helper.getLevel();
            // Работники трудятся днём: время переводится, только если до вечера мало.
            if (level.getDayTime() % 24000 > 11000 - ticks - 600) level.setDayTime(1000);
            var defaults = AulConfig.defaults();
            var config = new AulConfig(1, defaults.general(), defaults.villages(), new AulConfig.Citizens(true, 4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
                    defaults.economy(), defaults.construction());
            var session = new ServerSession(config);
            var absolute = helper.absolutePos(center);
            var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                    absolute.getX(), absolute.getY(), absolute.getZ()), radius, Set.of(), VillageState.ACTIVE, 0);
            session.villages().register(village);
            var economy = new VillageEconomy(session.reservations());
            session.citizens().constructions().restore(level.getServer(), session.villages(), economy);
            return new World(helper, session, economy, village);
        }

        /** Земля арены: блоки земли на уровне 0 в квадрате {@code low..high}. */
        void ground(int low, int high) {
            for (int x = low; x <= high; x++) for (int z = low; z <= high; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.DIRT);
        }

        /** Загон: земля и стена в два блока по контуру {@code low..high}. */
        void pen(int low, int high) {
            ground(0, 34);
            for (int i = low; i <= high; i++) {
                for (int y = 1; y <= 2; y++) {
                    helper.setBlock(new BlockPos(i, y, low), Blocks.STONE);
                    helper.setBlock(new BlockPos(i, y, high), Blocks.STONE);
                    helper.setBlock(new BlockPos(low, y, i), Blocks.STONE);
                    helper.setBlock(new BlockPos(high, y, i), Blocks.STONE);
                }
            }
        }

        /** Камень в два слоя (уровни 0 и −1) на всей арене: карьер глубиной в два блока. */
        void quarryGround() {
            for (int x = 0; x <= 47; x++) {
                for (int z = 0; z <= 47; z++) {
                    helper.setBlock(new BlockPos(x, -1, z), Blocks.STONE);
                    helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
                }
            }
        }

        /** Метка карьера (как после первого выбора места, A32): северо-западный угол квадрата 15×15. */
        void pit(BlockPos corner) {
            var marker = EntityType.MARKER.create(level, EntitySpawnReason.TRIGGERED);
            var absolute = helper.absolutePos(corner);
            marker.setPos(absolute.getX() + 0.5, absolute.getY() + 0.0, absolute.getZ() + 0.5);
            marker.addTag("aul_colonies.quarry");
            marker.addTag("aul_colonies.quarry.village." + village.id().value());
            marker.addTag("aul_colonies.quarry.top." + (absolute.getY() - 1));
            level.addFreshEntity(marker);
        }

        ChestBlockEntity chest(BlockPos rel) {
            helper.setBlock(rel, Blocks.CHEST);
            var abs = helper.absolutePos(rel);
            var registration = SettlementContainers.register(level, village, session.warehouses(), abs);
            helper.assertTrue(registration.outcome().success(), "Chest must be registered: " + registration);
            return (ChestBlockEntity) level.getBlockEntity(abs);
        }

        Villager worker(Profession profession, BlockPos rel) {
            var villager = helper.spawn(EntityType.VILLAGER, rel);
            CitizenRoles.set(villager, profession);
            CitizenRoles.setPinned(villager, true);
            // Житель сразу свой: сессии соседних сценариев не заберут его в свою деревню.
            CitizenRoles.setHome(villager, village.id());
            return villager;
        }

        VillageRequestsView plan() {
            var snapshot = economy.requests().evaluate(level.getServer(), session, economy, village);
            helper.assertTrue(snapshot.isPresent(), "The plan must be computed");
            return new VillageRequestsView(snapshot.get());
        }

        /** Тик работников сессии на каждом из первых {@code ticks} тиков. */
        void run(int ticks) {
            var server = level.getServer();
            for (int tick = 1; tick <= ticks; tick++) helper.runAtTickTime(tick, () -> session.citizens().tick(server));
        }

        String stage(Villager villager) { return session.citizens().jobStage(villager.getUUID()).orElse("none"); }

        AABB arena() {
            return new AABB(helper.absolutePos(new BlockPos(0, -2, 0)).getCenter(), helper.absolutePos(new BlockPos(47, 8, 47)).getCenter()).inflate(1);
        }

        /** Позиции блока вида в квадрате арены {@code low..high} на высотах 0..4 (абсолютные). */
        List<BlockPos> blocks(Block block, int low, int high) {
            var result = new ArrayList<BlockPos>();
            for (int x = low; x <= high; x++) {
                for (int z = low; z <= high; z++) {
                    for (int y = -1; y <= 4; y++) {
                        var pos = helper.absolutePos(new BlockPos(x, y, z));
                        if (level.getBlockState(pos).is(block)) result.add(pos);
                    }
                }
            }
            return result;
        }

        long dropped(Item item) {
            long total = 0;
            for (var drop : level.getEntitiesOfClass(ItemEntity.class, arena())) if (drop.getItem().is(item)) total += drop.getItem().getCount();
            return total;
        }

        void finish() {
            // Сессия сценария — своя, снимать нечего; метод держит явную точку завершения сценария.
        }
    }

    /** Плановые результаты: короткий доступ к списку заказов, запросам и тому, что отдано игроку. */
    record VillageRequestsView(net.aulcolonies.integration.fabric.VillageRequests.Snapshot snapshot) {
        net.aulcolonies.economy.RequestPlanner.Plan plan() { return snapshot.plan(); }
    }

    private static List<ItemStack> stacks(Container container) {
        var result = new ArrayList<ItemStack>();
        for (int slot = 0; slot < container.getContainerSize(); slot++) if (!container.getItem(slot).isEmpty()) result.add(container.getItem(slot));
        return result;
    }

    private static long count(Container container, Item item) {
        long count = 0;
        for (var stack : stacks(container)) if (stack.is(item)) count += stack.getCount();
        return count;
    }

    private static Map<String, Long> contents(Container container) {
        var result = new TreeMap<String, Long>();
        for (var stack : stacks(container)) result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
        return result;
    }
}
