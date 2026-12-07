package net.aulcolonies;

import net.aulcolonies.integration.fabric.ProtectedBlocks;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;

public final class ProtectedBlocksGameTest {
    /** Ставит блок из руки тестового игрока через обычный путь предмета: клик по верхней грани опоры. */
    static void placeAsPlayer(GameTestHelper helper, Player player, Item item, BlockPos pos) {
        var stack = new ItemStack(item);
        player.setItemInHand(InteractionHand.MAIN_HAND, stack);
        helper.placeAt(player, stack, pos.below(), Direction.UP);
    }

    @GameTest
    public void playerPlacedLogIsMarkedAndRemovalClearsMark(GameTestHelper helper) {
        var level = helper.getLevel();
        for (int x = 0; x < 4; x++) helper.setBlock(new BlockPos(x, 0, 1), Blocks.DIRT);
        var player = helper.makeMockPlayer(GameType.SURVIVAL);
        var placed = new BlockPos(0, 1, 1);
        var stacked = placed.above();
        var commandLog = new BlockPos(1, 1, 1);
        var planks = new BlockPos(2, 1, 1);
        placeAsPlayer(helper, player, Items.OAK_LOG, placed);
        placeAsPlayer(helper, player, Items.OAK_LOG, stacked);
        helper.setBlock(commandLog, Blocks.OAK_LOG);
        placeAsPlayer(helper, player, Items.OAK_PLANKS, planks);

        helper.assertTrue(helper.getBlockState(placed).is(Blocks.OAK_LOG) && helper.getBlockState(stacked).is(Blocks.OAK_LOG),
                "Mock player must place both logs");
        helper.assertTrue(helper.getBlockState(planks).is(Blocks.OAK_PLANKS), "Mock player must place planks");
        helper.assertTrue(ProtectedBlocks.isProtected(level, helper.absolutePos(placed)), "Player log must be protected");
        helper.assertTrue(ProtectedBlocks.isProtected(level, helper.absolutePos(stacked)), "Stacked player log must be protected");
        helper.assertTrue(!ProtectedBlocks.isProtected(level, helper.absolutePos(commandLog)), "Log without a player must stay unmarked");
        helper.assertTrue(!ProtectedBlocks.isProtected(level, helper.absolutePos(planks)), "Only logs are marked");

        helper.destroyBlock(placed);
        helper.assertTrue(!ProtectedBlocks.isProtected(level, helper.absolutePos(placed)), "Removal must clear the mark");
        helper.setBlock(placed, Blocks.OAK_LOG);
        helper.assertTrue(!ProtectedBlocks.isProtected(level, helper.absolutePos(placed)), "A new non-player log must not inherit the mark");
        helper.assertTrue(ProtectedBlocks.isProtected(level, helper.absolutePos(stacked)), "Neighbour mark must remain");
        helper.setBlock(stacked, Blocks.STRIPPED_OAK_LOG);
        helper.assertTrue(ProtectedBlocks.isProtected(level, helper.absolutePos(stacked)), "Replacing with another log keeps the mark");
        helper.succeed();
    }

    /** Отметка проходит через настоящую выгрузку чанка из ChunkMap и чтение из хранилища. */
    @GameTest(maxTicks = 1200)
    public void markSurvivesChunkUnloadAndReload(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO);
        var chunkPos = new ChunkPos((origin.getX() >> 4) + 64, origin.getZ() >> 4);
        int y = origin.getY() + 1;
        var marked = new BlockPos(chunkPos.getMinBlockX() + 3, y, chunkPos.getMinBlockZ() + 5);
        var removed = marked.east();
        var plain = removed.east();
        var state = new Object() {
            int phase;
            int wait;
            int retries;
            LevelChunk first;
        };
        helper.onEachTick(() -> {
            switch (state.phase) {
                case 0 -> {
                    level.setChunkForced(chunkPos.x, chunkPos.z, true);
                    state.first = level.getChunk(chunkPos.x, chunkPos.z);
                    for (var pos : new BlockPos[] {marked, removed, plain}) level.setBlockAndUpdate(pos, Blocks.OAK_LOG.defaultBlockState());
                    helper.assertTrue(ProtectedBlocks.mark(level, marked) && ProtectedBlocks.mark(level, removed), "Marks must be accepted");
                    level.setBlockAndUpdate(removed, Blocks.AIR.defaultBlockState());
                    helper.assertTrue(ProtectedBlocks.isProtected(level, marked), "Mark must be visible before unload");
                    helper.assertTrue(!ProtectedBlocks.isProtected(level, removed), "Removed log must lose the mark");
                    helper.assertTrue(state.first.getAttached(ProtectedBlocks.TYPE).size() == 1, "Exactly one mark must be attached");
                    level.setChunkForced(chunkPos.x, chunkPos.z, false);
                    state.phase = 1;
                }
                case 1 -> {
                    boolean gone = level.getChunkSource().getChunkNow(chunkPos.x, chunkPos.z) == null
                            && level.getChunkSource().chunkMap.getUpdatingChunkIfPresent(chunkPos.toLong()) == null;
                    // Дать завершиться сохранению выгружаемого чанка перед повторной загрузкой.
                    if (gone && ++state.wait > 40) state.phase = 2;
                }
                case 2 -> {
                    level.setChunkForced(chunkPos.x, chunkPos.z, true);
                    var reloaded = level.getChunk(chunkPos.x, chunkPos.z);
                    level.setChunkForced(chunkPos.x, chunkPos.z, false);
                    if (reloaded == state.first && ++state.retries <= 5) {
                        // Чанк ещё ждал сохранения в очереди выгрузки и вернулся тем же объектом: ждём снова.
                        state.wait = 0;
                        state.phase = 1;
                        return;
                    }
                    helper.assertTrue(reloaded != state.first, "Chunk must be recreated from storage");
                    helper.assertTrue(reloaded.getBlockState(marked).is(Blocks.OAK_LOG), "Marked log must persist");
                    var positions = reloaded.getAttached(ProtectedBlocks.TYPE);
                    helper.assertTrue(positions != null && positions.size() == 1, "Exactly one mark must survive reload");
                    helper.assertTrue(ProtectedBlocks.isProtected(level, marked), "Mark must survive chunk reload");
                    helper.assertTrue(!ProtectedBlocks.isProtected(level, removed) && !ProtectedBlocks.isProtected(level, plain),
                            "Removed and unmarked logs must stay unprotected");
                    state.phase = 3;
                    helper.succeed();
                }
                default -> {}
            }
        });
    }
}
