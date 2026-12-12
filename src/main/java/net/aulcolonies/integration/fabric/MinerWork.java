package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.construction.MinePlanner;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.economy.WorkOrderSource;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.Zone;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Шахтёр. Прямая штольня по именному знамени важнее; без работы у знамён шахтёр сам выбирает вход ({@link MinePlanner})
 * и копает винтовую лестницу до рабочей глубины (J1). Место лестницы хранится невидимой меткой {@code minecraft:marker}
 * с тегами поселения и высоты верха, как у карьера. С готовой лестницы шахтёр копает галерею с ветками на рабочей
 * глубине ({@link MinePlanner.Shaft#tunnels()}, J2). Состояние проходки определяется блоками, включая факелы.
 *
 * <p>J3: свою шахту (лестницу, галерею и ветки) шахтёр копает только при заказах угля или сырого железа на доске
 * (или если роль закреплена командой). Если заказы есть, а копать нечем или негде, заказанное на время отмечается
 * «не добыть» — план отдаёт его другим путям (древесный уголь) или игроку, и спрос на шахтёра пропадает.
 */
final class MinerWork implements CitizenJob {
    private static final int LENGTH = 24;
    /** На лестнице факел ставится на каждой восьмой ступени, начиная с четвёртой: по одному на виток. */
    private static final int TORCH_EVERY = 8;
    /** Повторный поиск места лестницы, если подходящего не нашлось. */
    private static final int SITE_RETRY = 1200;
    static final String MARKER_TAG = "aul_colonies.mine";
    private static final String VILLAGE_TAG = MARKER_TAG + ".village.";
    private static final String TOP_TAG = MARKER_TAG + ".top.";
    /** Руды, которых нет в правиле карьера, но которые не должны останавливать лестницу. */
    private static final List<TagKey<Block>> ORES = List.of(BlockTags.GOLD_ORES, BlockTags.LAPIS_ORES,
            BlockTags.REDSTONE_ORES, BlockTags.DIAMOND_ORES, BlockTags.EMERALD_ORES);
    private record Entrance(BlockPos pos, Direction direction) {}
    record Step(BlockPos target, BlockPos stand, boolean light) {}
    /** Отметка «копать нельзя» внутри поиска шага; наружу не выходит. */
    private static final Step STOP = new Step(BlockPos.ZERO, BlockPos.ZERO, false);

    private final ConstructionSites sites;
    private final WorkOrderSource orders;
    /** Можно копать свою лестницу: есть заказы шахтёра или роль закреплена командой (J3). */
    private boolean own;
    private final JobSupply supply = new JobSupply();
    private final ToolSupply pickaxe = new ToolSupply(ToolSupply.Kind.MINING_PICKAXE);
    private final WarehouseDelivery delivery = new WarehouseDelivery(
            stack -> !stack.is(ItemTags.VILLAGER_PICKS_UP) && !stack.is(ItemTags.PICKAXES) && !stack.is(Items.TORCH), stack -> 0);
    private final WalkProgress walk = new WalkProgress();
    private boolean fetching;
    private Step step;
    private long retry;
    private MinePlanner.Shaft shaft;
    private long siteSearch;
    private String reason = "";

    MinerWork(ConstructionSites sites, WorkOrderSource orders) {
        this.sites = sites;
        this.orders = orders;
    }

    private static Direction direction(BannerBlockEntity banner) {
        if (banner.getCustomName() == null) return null;
        return switch (banner.getCustomName().getString().strip().toLowerCase(Locale.ROOT)) {
            case "шахта север", "mine north" -> Direction.NORTH;
            case "шахта юг", "mine south" -> Direction.SOUTH;
            case "шахта запад", "mine west" -> Direction.WEST;
            case "шахта восток", "mine east" -> Direction.EAST;
            default -> null;
        };
    }

    /** Шаг у именных знамён; {@code null} — знамён с работой нет. По нему план запрашивает шахтёра. */
    static Step find(ServerLevel level, Village village) {
        var center = village.center();
        int r = Math.min(64, village.radius());
        var entrances = new java.util.ArrayList<Entrance>();
        for (int cx = (center.x() - r) >> 4; cx <= (center.x() + r) >> 4; cx++) {
            for (int cz = (center.z() - r) >> 4; cz <= (center.z() + r) >> 4; cz++) {
                var chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) continue;
                for (var entity : chunk.getBlockEntities().values()) {
                    if (!(entity instanceof BannerBlockEntity banner)) continue;
                    var dir = direction(banner);
                    var pos = banner.getBlockPos();
                    if (dir != null && Math.abs(pos.getX() - center.x()) <= r && Math.abs(pos.getZ() - center.z()) <= r
                            && Math.abs(pos.getY() - center.y()) <= 20
                            && CitizenController.inside(village, pos.getX(), pos.getZ()))
                        entrances.add(new Entrance(pos, dir));
                }
            }
        }
        entrances.sort(java.util.Comparator.comparing(Entrance::pos));
        for (var entry : entrances.stream().limit(8).toList()) {
            var next = next(level, village, entry);
            if (next != null) return next;
        }
        return null;
    }

    private static Step next(ServerLevel level, Village village, Entrance entry) {
        var zones = ZoneBanners.of(level, village);
        for (int i = 1; i <= LENGTH; i++) {
            var feet = entry.pos().relative(entry.direction(), i);
            int x = feet.getX(), z = feet.getZ();
            if (!CitizenController.inside(village, x, z) || !level.isLoaded(feet)
                    || Zone.blocksWork(zones, x, z, x, z)
                    || !level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), Direction.UP)
                    || !level.getBlockState(feet.above(2)).isFaceSturdy(level, feet.above(2), Direction.DOWN)
                    || level.getBlockState(feet.above(2)).getBlock() instanceof FallingBlock) return null;
            var stand = feet.relative(entry.direction().getOpposite());
            for (var pos : new BlockPos[] {feet.above(), feet}) {
                var state = level.getBlockState(pos);
                if (state.isAir() || (pos.equals(feet) && state.is(Blocks.TORCH))) continue;
                if (state.hasBlockEntity() || ProtectedBlocks.isProtected(level, pos)
                        || !(state.is(Blocks.STONE) || state.is(Blocks.DEEPSLATE) || state.is(Blocks.TUFF)
                        || state.is(Blocks.GRANITE) || state.is(Blocks.DIORITE) || state.is(Blocks.ANDESITE)
                        || state.is(BlockTags.COAL_ORES) || state.is(BlockTags.IRON_ORES) || state.is(BlockTags.COPPER_ORES))) return null;
                for (var side : Direction.values()) {
                    var near = pos.relative(side);
                    if (!level.isLoaded(near) || !level.getFluidState(near).isEmpty()) return null;
                }
                return new Step(pos, stand, false);
            }
            if (i % 6 == 0 && level.getBlockState(feet).isAir()) {
                if (ProtectedBlocks.isProtected(level, feet) || !Blocks.TORCH.defaultBlockState().canSurvive(level, feet)) return null;
                return new Step(feet, stand, true);
            }
        }
        return null;
    }

    /** Шаг работы: сначала знамёна игрока, затем своя лестница (J1) и туннели под ней (J2). */
    private Step next(ServerLevel level, Village village, WarehouseJournal warehouses, long now) {
        var banner = find(level, village);
        if (banner != null) return banner;
        if (!own) return null;
        var site = shaft(level, village, warehouses, now);
        return site == null ? null : descent(level, village, site);
    }

    /** Лестница поселения: из памяти, по метке или новое место с меткой; поиск места не чаще {@link #SITE_RETRY}. */
    private MinePlanner.Shaft shaft(ServerLevel level, Village village, WarehouseJournal warehouses, long now) {
        if (shaft != null || now < siteSearch) return shaft;
        siteSearch = now + SITE_RETRY;
        shaft = marked(level, village).orElse(null);
        if (shaft == null && level.getGameRules().get(GameRules.MOB_GRIEFING)) {
            shaft = select(level, village, warehouses, sites).orElse(null);
            if (shaft != null) mark(level, village, shaft);
        }
        reason = shaft == null ? "нет места для шахты" : "";
        return shaft;
    }

    /**
     * Запреты для входа: куски структур, склады, контейнеры, защищённые блоки и зоны знамён ({@link VillagePlots#survey}),
     * открытые стройки и все карьеры на территории (R10: их может быть несколько).
     */
    static Optional<MinePlanner.Shaft> select(ServerLevel level, Village village, WarehouseJournal warehouses, ConstructionSites sites) {
        var center = village.center();
        int radius = village.radius();
        var forbidden = new ArrayList<>(VillagePlots.survey(level, center.x(), center.z(), radius, warehouses)
                .with(sites.openAreas(level.dimension().identifier().toString())).forbidden());
        forbidden.addAll(QuarryWork.areas(level, center.x() - radius, center.z() - radius, center.x() + radius, center.z() + radius));
        return MinePlanner.select(center.x(), center.z(), village.radius(), ground(level), forbidden);
    }

    /**
     * Колонны для выбора только из загруженных чанков: вниз через воздух и заменяемые блоки; жидкость или лёд по пути —
     * вода. Верх годится, если его снял бы каменотёс ({@link QuarryWork#natural}), он не сыпучий и не тропа.
     */
    private static MinePlanner.Ground ground(ServerLevel level) {
        var pos = new BlockPos.MutableBlockPos();
        return (x, z) -> {
            var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
            if (chunk == null) return null;
            int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);
            boolean fluid = false;
            for (int depth = 0; depth < 32 && y > level.getMinY(); depth++, y--) {
                var state = chunk.getBlockState(pos.set(x, y, z));
                if (!state.getFluidState().isEmpty() || state.is(BlockTags.ICE)) fluid = true;
                if (!state.isAir() && !state.canBeReplaced()) break;
            }
            var top = chunk.getBlockState(pos.set(x, y, z));
            boolean diggable = !(top.getBlock() instanceof FallingBlock) && !top.canBeReplaced() && !top.is(Blocks.DIRT_PATH)
                    && QuarryWork.natural(level, pos.immutable(), top);
            return new MinePlanner.Column(y, diggable, fluid);
        };
    }

    /**
     * Следующий шаг лестницы: ступени по порядку, в ступени — сверху вниз, после выемки ступени — факел, если он ей
     * положен. Готовая лестница переходит к туннелям рабочей глубины (J2). {@code null} — работы нет: всё выкопано,
     * или лестница упёрлась (пустота под ногами, сыпучий потолок, жидкость рядом, не природный блок, запретная зона,
     * незагруженный чанк).
     */
    private static Step descent(ServerLevel level, Village village, MinePlanner.Shaft shaft) {
        var zones = ZoneBanners.of(level, village);
        for (int k = 0; k < shaft.steps(); k++) {
            var feet = pos(shaft.cell(k));
            var stand = k == 0 ? feet : pos(shaft.cell(k - 1));
            var cut = cut(level, zones, feet, stand, MinePlanner.HEADROOM);
            if (cut == STOP) return null;
            if (cut != null) return cut;
            if (k % TORCH_EVERY == TORCH_EVERY / 2 && level.getBlockState(feet).isAir()) {
                if (ProtectedBlocks.isProtected(level, feet) || !Blocks.TORCH.defaultBlockState().canSurvive(level, feet)) return null;
                return new Step(feet, stand, true);
            }
        }
        for (var tunnel : shaft.tunnels()) {
            var step = tunnel(level, village, zones, tunnel);
            if (step != null) return step;
        }
        return null;
    }

    /**
     * Следующий шаг туннеля (J2): клетки по порядку, в клетке — сверху вниз, затем факел на каждой
     * {@link MinePlanner#TUNNEL_TORCH}-й клетке. {@code null} — туннель выкопан, его начало ещё не открыто
     * (галерея не дошла до ветки) или он остановлен: граница территории, жидкость рядом с вырезаемым блоком,
     * пустота под ногами, сыпучий потолок, не природный блок, запретная зона, незагруженный чанк. Остановленный туннель
     * не мешает следующим.
     */
    private static Step tunnel(ServerLevel level, Village village, List<Zone> zones, MinePlanner.Tunnel tunnel) {
        var stand = pos(tunnel.origin());
        if (!open(level, stand)) return null;
        for (int i = 0; i < tunnel.length(); i++) {
            var cell = tunnel.cell(i);
            if (!CitizenController.inside(village, cell.x(), cell.z())) return null;
            var feet = pos(cell);
            var cut = cut(level, zones, feet, stand, 2);
            if (cut == STOP) return null;
            if (cut != null) return cut;
            // Факел, который нельзя поставить, пропускается: туннель от этого не останавливается.
            if (tunnel.torch(i) && level.getBlockState(feet).isAir() && !ProtectedBlocks.isProtected(level, feet)
                    && Blocks.TORCH.defaultBlockState().canSurvive(level, feet)) return new Step(feet, stand, true);
            stand = feet;
        }
        return null;
    }

    /**
     * Выемка клетки высотой {@code height} с ногами в {@code feet}: верхний ещё не снятый блок; {@code null} — клетка
     * открыта; {@link #STOP} — копать нельзя. Жидкость не вскрывается: блок не снимается, если рядом с ним вода или лава.
     */
    private static Step cut(ServerLevel level, List<Zone> zones, BlockPos feet, BlockPos stand, int height) {
        if (!level.isLoaded(feet) || Zone.blocksWork(zones, feet.getX(), feet.getZ(), feet.getX(), feet.getZ())) return STOP;
        var floor = feet.below();
        if (!level.getBlockState(floor).isFaceSturdy(level, floor, Direction.UP)) return STOP;
        var roof = level.getBlockState(feet.above(height));
        if (roof.getBlock() instanceof FallingBlock || !roof.getFluidState().isEmpty()) return STOP;
        for (int h = height - 1; h >= 0; h--) {
            var pos = feet.above(h);
            var state = level.getBlockState(pos);
            if (state.isAir() || (h == 0 && state.is(Blocks.TORCH))) continue;
            if (!diggable(level, pos, state)) return STOP;
            for (var side : Direction.values()) {
                var near = pos.relative(side);
                if (!level.isLoaded(near) || !level.getFluidState(near).isEmpty()) return STOP;
            }
            return new Step(pos, stand, false);
        }
        return null;
    }

    /** Клетка проходима: в ногах воздух или факел, в голове воздух. */
    private static boolean open(ServerLevel level, BlockPos feet) {
        if (!level.isLoaded(feet)) return false;
        var state = level.getBlockState(feet);
        return (state.isAir() || state.is(Blocks.TORCH)) && level.getBlockState(feet.above()).isAir();
    }

    private static BlockPos pos(MinePlanner.Cell cell) {
        return new BlockPos(cell.x(), cell.y(), cell.z());
    }

    /** Блок лестницы: по правилу карьера или любая руда; без block entity, не постройка, разрушимый. */
    private static boolean diggable(ServerLevel level, BlockPos pos, BlockState state) {
        if (QuarryWork.natural(level, pos, state)) return true;
        if (state.hasBlockEntity() || state.getDestroySpeed(level, pos) < 0 || ProtectedBlocks.isProtected(level, pos)) return false;
        return ORES.stream().anyMatch(state::is);
    }

    private static List<net.minecraft.world.entity.Marker> markers(ServerLevel level, Village village) {
        var center = village.center();
        long reach = (long) village.radius() + MinePlanner.SIZE;
        var box = new net.minecraft.world.phys.AABB(center.x() - reach, level.getMinY(), center.z() - reach, center.x() + reach + 1,
                level.getMaxY(), center.z() + reach + 1);
        String villageTag = VILLAGE_TAG + village.id().value();
        return level.getEntities(net.minecraft.world.entity.EntityType.MARKER, box, marker -> marker.getTags().contains(villageTag));
    }

    /** Лестница по метке поселения (первая по UUID метки, если их несколько). */
    static Optional<MinePlanner.Shaft> marked(ServerLevel level, Village village) {
        var found = markers(level, village).stream()
                .sorted(java.util.Comparator.comparing(net.minecraft.world.entity.Entity::getUUID)).toList();
        for (var marker : found) {
            for (var tag : marker.getTags()) {
                if (!tag.startsWith(TOP_TAG)) continue;
                try {
                    int top = Integer.parseInt(tag.substring(TOP_TAG.length()));
                    int steps = MinePlanner.Shaft.steps(top);
                    if (steps < 1) continue;
                    var pos = marker.blockPosition();
                    return Optional.of(new MinePlanner.Shaft(pos.getX(), pos.getZ(), top, steps));
                } catch (IllegalArgumentException ignored) {
                    // Испорченная метка: пропускаем, место выберется заново.
                }
            }
        }
        return Optional.empty();
    }

    private static void mark(ServerLevel level, Village village, MinePlanner.Shaft shaft) {
        var marker = net.minecraft.world.entity.EntityType.MARKER.create(level, net.minecraft.world.entity.EntitySpawnReason.TRIGGERED);
        if (marker == null) return;
        marker.setPos(shaft.x() + 0.5, shaft.top() + 1, shaft.z() + 0.5);
        marker.addTag(MARKER_TAG);
        marker.addTag(VILLAGE_TAG + village.id().value());
        marker.addTag(TOP_TAG + shaft.top());
        level.addFreshEntity(marker);
    }

    public void tick(ServerLevel level, Villager worker, Village village, WarehouseJournal warehouses) {
        long now = level.getGameTime();
        if (CitizenJob.offDuty(level, worker) || now < retry) return;
        if (delivery.target() != null) {
            if (delivery.tick(level, worker, village, warehouses) != WarehouseDelivery.Result.WALKING) {
                delivery.clear();
                retry = now + 40;
            }
            return;
        }
        if (fetching) {
            fetching = pickaxe.tick(level, worker, village, warehouses) == ToolSupply.Result.WALKING;
            return;
        }
        if (supply.walking()) {
            supply.tick(level, worker, village, warehouses);
            return;
        }
        if (step == null) {
            retry = now + 40;
            var open = orders.orders(village.id(), Profession.MINER);
            own = !open.isEmpty() || CitizenRoles.pinned(worker);
            var next = next(level, village, warehouses, now);
            if (next == null) idle(level, village, open, now);
            else reason = "";
            if (delivery.needed(worker, next == null ? 1 : 12)) {
                if (delivery.start(level, worker, village, warehouses, Set.of())) retry = now;
                return;
            }
            if (next == null || !level.getGameRules().get(GameRules.MOB_GRIEFING)) return;
            if (next.light() && worker.getInventory().countItem(Items.TORCH) == 0) {
                if (supply.start(level, worker, village, warehouses, sites, Items.TORCH, 1)) retry = now;
                return;
            }
            if (!next.light() && pickaxe.held(worker).isEmpty()) {
                if (sites.economy() != null) fetching = pickaxe.start(level, worker, village, warehouses,
                        sites.economy().ledger(village.id()), Set.of());
                if (fetching) retry = now;
                else unavailable(village, open, ToolSupply.Kind.MINING_PICKAXE.missing, now);
                return;
            }
            step = next;
            walk.start(level);
            retry = now;
        }
        if (!CitizenJob.close(worker, step.stand(), 1.5)) {
            if (walk.failed(level, worker, step.stand())) {
                release(worker);
                retry = now + 200;
            } else CitizenJob.walk(worker, step.stand(), 0);
            return;
        }
        var current = step;
        step = null;
        retry = now + 20;
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING) || !current.equals(next(level, village, warehouses, now))) return;
        var pos = current.target();
        CitizenJob.look(worker, pos);
        if (current.light()) {
            if (worker.getInventory().countItem(Items.TORCH) > 0 && level.setBlockAndUpdate(pos, Blocks.TORCH.defaultBlockState()))
                worker.getInventory().removeItemType(Items.TORCH, 1);
            return;
        }
        var tool = pickaxe.held(worker);
        var state = level.getBlockState(pos);
        // Земля и трава киркой копаются без «правильного» инструмента; руда, для которой кирка слаба, ждёт кирку лучше.
        if (tool.isEmpty() || (state.requiresCorrectToolForDrops() && !tool.isCorrectToolForDrops(state))) {
            reason = tool.isEmpty() ? "" : "нужна кирка лучше";
            retry = now + 200;
            return;
        }
        reason = "";
        var drops = Block.getDrops(state, level, pos, null, worker, tool);
        if (!level.destroyBlock(pos, false, worker)) return;
        ToolSupply.wear(level, worker, tool);
        for (var drop : drops) {
            var rest = worker.getInventory().addItem(drop);
            if (!rest.isEmpty()) Block.popResource(level, worker.blockPosition(), rest);
        }
        worker.swing(InteractionHand.MAIN_HAND);
    }

    /** Работы нет: без заказов шахтёр ждёт их; с заказами — отметка «не добыть» с причиной. */
    private void idle(ServerLevel level, Village village, List<WorkOrder> open, long now) {
        if (!own) {
            reason = "нет заказов";
            return;
        }
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) reason = "mob_griefing=false: копать нельзя";
        else if (shaft != null) reason = "шахта выработана или упёрлась";
        else reason = "нет места для шахты";
        unavailable(village, open, reason, now);
    }

    /** Заказанное шахтёру на время отдаётся другим путям: план пересчитает его без шахтёра (A30). */
    private void unavailable(Village village, List<WorkOrder> open, String why, long now) {
        for (var order : open) orders.unavailable(village.id(), order.item(), why, now);
    }

    public void release(Villager worker) {
        supply.release();
        pickaxe.release();
        delivery.clear();
        fetching = false;
        step = null;
        CitizenJob.super.release(worker);
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return fetching || delivery.target() != null; }

    public String stage() {
        return fetching ? "TOOL" : supply.walking() ? "SUPPLY" : delivery.target() != null ? "DEPOSIT"
                : step == null ? (reason.isEmpty() ? "SEARCH" : "WAIT: " + reason) : step.light() ? "LIGHT" : "DIG";
    }
}
