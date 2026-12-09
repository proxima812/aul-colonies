package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.MarketPlan;
import net.aulcolonies.economy.RequestPlanner;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageNames;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.Merchant;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Прилавок склада (P5): Shift+ПКМ пустой рукой по сундуку склада поселения открывает ванильное окно торговли. Деревня
 * покупает у игрока то, что план запросов отдаёт игроку, и продаёт излишки ({@link MarketPlan}). Расчёт идёт с тем же
 * сундуком: отданное игроком кладётся в него, изумруды и проданные предметы берутся из него. Ничего не появляется из
 * воздуха: если сундук не принял предмет, он выпадает рядом, а нехватка при списании пишется в лог.
 */
public final class VillageMarket implements Merchant {
    private final ServerLevel level;
    private final ModBootstrap bootstrap;
    private final Village village;
    private final WarehouseContainers.Pair pair;
    private final BlockPos clicked;
    private final Map<MerchantOffer, MarketPlan.Offer> plan = new IdentityHashMap<>();
    private MerchantOffers offers = new MerchantOffers();
    private Player trader;
    /** Скидка репутации (P6): друзьям деревня продаёт больше за тот же изумруд. */
    private double sellMultiplier = 1.0;

    private VillageMarket(ServerLevel level, ModBootstrap bootstrap, Village village, WarehouseContainers.Pair pair, BlockPos clicked) {
        this.level = level;
        this.bootstrap = bootstrap;
        this.village = village;
        this.pair = pair;
        this.clicked = clicked;
    }

    /** Подключает обработчик; вызывается один раз в onInitialize. */
    public static void register(ModBootstrap bootstrap) {
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (world.isClientSide() || hand != InteractionHand.MAIN_HAND || !player.isShiftKeyDown() || player.isSpectator()
                    || !player.getMainHandItem().isEmpty()) return InteractionResult.PASS;
            if (!(world instanceof ServerLevel level) || !(player instanceof ServerPlayer viewer)) return InteractionResult.PASS;
            if (!bootstrap.config().general().enabled()) return InteractionResult.PASS;
            var pos = hit.getBlockPos();
            if (!level.getBlockState(pos).is(Blocks.CHEST)) return InteractionResult.PASS;
            var found = pairAt(bootstrap, level, pos);
            if (found.isEmpty()) return InteractionResult.PASS;
            var village = found.get().village();
            int score = VillageReputation.get(viewer, village.id());
            var market = new VillageMarket(level, bootstrap, village, found.get().pair(), pos);
            // Заработок на стройке (P7) выплачивается здесь же, изумрудами из этого сундука.
            var chest = market.container();
            if (chest != null) PlayerWork.pay(viewer, village, chest);
            // Изгою деревня ничего не продаёт, но покупает у него нужное и платит заработанное (P6).
            market.sellMultiplier = net.aulcolonies.village.Reputation.trades(score) ? net.aulcolonies.village.Reputation.sellMultiplier(score) : 0;
            market.refresh();
            if (market.offers.isEmpty()) {
                viewer.sendSystemMessage(Component.literal(PlayerText.village(viewer, village.id()) + PlayerText.t(viewer,
                        ": сейчас деревне нечего купить или продать у этого сундука.", ": the village has nothing to buy or sell at this chest now.")));
                return InteractionResult.SUCCESS;
            }
            market.setTradingPlayer(viewer);
            OPEN.add(market);
            market.openTradingScreen(viewer, Component.literal(PlayerText.t(viewer, "Склад ", "Warehouse ") + PlayerText.village(viewer, village.id())), 1);
            return InteractionResult.SUCCESS;
        });
    }

    /**
     * Ванильное меню торговли при Shift+клике по результату приводит торговца к {@code Entity} ради звука
     * ({@code MerchantMenu.playTradeSound}); прилавок — не сущность, и клик бросил бы {@code ClassCastException}. Это меню
     * повторяет ванильный Shift+клик по результату без звука (его играет {@link #notifyTrade}); остальное — ванильное.
     */
    private static final class Menu extends MerchantMenu {
        private Menu(int containerId, Inventory inventory, Merchant merchant) {
            super(containerId, inventory, merchant);
        }

        @Override
        public ItemStack quickMoveStack(Player player, int index) {
            if (index != RESULT_SLOT) return super.quickMoveStack(player, index);
            var slot = slots.get(index);
            if (slot == null || !slot.hasItem()) return ItemStack.EMPTY;
            var stack = slot.getItem();
            var original = stack.copy();
            if (!moveItemStackTo(stack, 3, 39, true)) return ItemStack.EMPTY;
            slot.onQuickCraft(stack, original);
            if (stack.isEmpty()) slot.setByPlayer(ItemStack.EMPTY);
            else slot.setChanged();
            if (stack.getCount() == original.getCount()) return ItemStack.EMPTY;
            slot.onTake(player, stack);
            return original;
        }
    }

    @Override
    public void openTradingScreen(Player player, Component title, int level) {
        var id = player.openMenu(new SimpleMenuProvider((containerId, inventory, ignored) -> new Menu(containerId, inventory, this), title));
        if (id.isPresent() && !offers.isEmpty() && player instanceof ServerPlayer viewer) {
            viewer.sendMerchantOffers(id.getAsInt(), offers, level, 0, false, false);
        }
    }

    /** Открытые окна прилавков: их предложения сверяются с сундуком каждый тик (см. {@link #sync}). */
    private static final java.util.List<VillageMarket> OPEN = new java.util.ArrayList<>();

    /**
     * Ванильное окно выдаёт товар раньше, чем {@link #notifyTrade} спишет его со склада, поэтому предложения держатся в
     * согласии с сундуком: если его содержимое изменилось (курьер, другой игрок, воронка), предложения пересчитываются в том же
     * тике и окно получает новые числа. Остаётся только окно в пределах одного тика.
     */
    public static void registerSync() {
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(server -> {
            OPEN.removeIf(market -> !(market.trader instanceof ServerPlayer player) || player.isRemoved()
                    || !(player.containerMenu instanceof MerchantMenu) || market.level.getServer() != server);
            for (var market : OPEN) market.sync();
        });
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(server -> OPEN.clear());
    }

    private Map<String, Long> seen = Map.of();

    private void sync() {
        var container = container();
        var now = container == null ? Map.<String, Long>of() : contents(container);
        if (now.equals(seen)) return;
        refresh();
        if (trader instanceof ServerPlayer player && player.containerMenu instanceof MerchantMenu menu) {
            player.sendMerchantOffers(menu.containerId, offers, 1, 0, false, false);
        }
    }

    /** Сундук склада поселения в точке: чей он и какая пара. */
    record Found(Village village, WarehouseContainers storage, WarehouseContainers.Pair pair) {}

    static java.util.Optional<Found> pairAt(ModBootstrap bootstrap, ServerLevel level, BlockPos pos) {
        var session = bootstrap.session(level.getServer());
        if (session.isEmpty() || !session.get().warehouses().writable() || !bootstrap.config().general().enabled()) return java.util.Optional.empty();
        var dimension = level.dimension().identifier().toString();
        for (var village : session.get().villages().villages()) {
            if (!village.center().dimension().equals(dimension)) continue;
            var storage = WarehouseContainers.forVillage(village, session.get().warehouses());
            for (var pair : storage.pairs()) {
                if (pair.left().equals(pos) || pair.right().equals(pos)) return java.util.Optional.of(new Found(village, storage, pair));
            }
        }
        return java.util.Optional.empty();
    }

    private Container container() {
        var session = bootstrap.session(level.getServer());
        if (session.isEmpty()) return null;
        return WarehouseContainers.forVillage(village, session.get().warehouses()).open(level, pair).container();
    }

    /** Пересчитывает предложения по текущему сундуку и последнему плану запросов поселения. */
    private void refresh() {
        plan.clear();
        offers = new MerchantOffers();
        var container = container();
        var economy = bootstrap.economy(level.getServer());
        var session = bootstrap.session(level.getServer());
        if (container == null || economy.isEmpty() || session.isEmpty()) return;
        var snapshot = economy.get().requests().plan(village.id());
        var chest = new HashMap<>(contents(container));
        seen = Map.copyOf(chest);
        // Платить можно только свободными изумрудами: изумруды на счетах игроков (P8) и в резервах задач не трогаются.
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, session.get().warehouses()));
        long payable = Math.max(0, stock.getOrDefault(MarketPlan.EMERALD, 0L) - economy.get().ledger(village.id()).reserved(MarketPlan.EMERALD));
        chest.put(MarketPlan.EMERALD, Math.min(chest.getOrDefault(MarketPlan.EMERALD, 0L), payable));
        // Инструменты и прочее с износом деревня у игрока не покупает: шаблон сделки не различает изношенный предмет.
        var wanted = new TreeMap<String, Long>();
        snapshot.ifPresent(value -> value.plan().player().forEach((id, count) -> {
            var item = item(id);
            if (item != null && !new ItemStack(item).isDamageableItem()) wanted.put(id, count);
        }));
        var ids = new java.util.HashSet<>(wanted.keySet());
        ids.add(MarketPlan.EMERALD);
        var room = room(container, ids);
        var surplus = surplus(level, economy.get(), session.get().warehouses(), village);
        for (var offer : MarketPlan.plan(wanted, surplus, chest, room, VillageMarket::maxStack, sellMultiplier)) {
            var item = item(offer.item());
            if (item == null) continue;
            var emerald = offer.emeralds();
            var merchantOffer = offer.villageBuys()
                    ? new MerchantOffer(new ItemCost(item, offer.count()), new ItemStack(Items.EMERALD, emerald), offer.maxUses(), 0, 0.0f)
                    : new MerchantOffer(new ItemCost(Items.EMERALD, emerald), new ItemStack(item, offer.count()), offer.maxUses(), 0, 0.0f);
            offers.add(merchantOffer);
            plan.put(merchantOffer, offer);
        }
    }

    /**
     * Излишки поселения: фактический остаток складов минус все резервы и всё, что выделил последний план запросов. Пусто, пока
     * плана нет. Их продаёт прилавок и везёт соседям торговец.
     */
    static java.util.SortedMap<String, Long> surplus(ServerLevel level, VillageEconomy economy, net.aulcolonies.warehouse.WarehouseJournal warehouses,
                                                   Village village) {
        var surplus = new TreeMap<String, Long>();
        var snapshot = economy.requests().plan(village.id());
        if (snapshot.isEmpty() || !warehouses.writable()) return surplus;
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        var allocated = new HashMap<String, Long>();
        for (var resolution : snapshot.get().plan().requests()) allocate(resolution, allocated);
        var ledger = economy.ledger(village.id());
        stock.forEach((item, count) -> {
            long free = count - ledger.reserved(item) - allocated.getOrDefault(item, 0L);
            if (free > 0) surplus.put(item, free);
        });
        return surplus;
    }

    private static void allocate(RequestPlanner.Resolution resolution, Map<String, Long> allocated) {
        resolution.stock().forEach((item, count) -> allocated.merge(item, count, Long::sum));
        resolution.craft().ifPresent(craft -> craft.inputs().forEach(input -> allocate(input, allocated)));
    }

    @Override
    public void notifyTrade(MerchantOffer offer) {
        var deal = plan.get(offer);
        var container = container();
        if (deal == null || container == null) {
            ModConstants.LOGGER.warn("[AUL Colonies] Market trade without settlement at {} (village {})", clicked, village.id().value());
            return;
        }
        if (deal.villageBuys()) {
            put(container, offer.getCostA().copy());
            take(container, Items.EMERALD, offer.getResult().getCount());
        } else {
            take(container, offer.getResult().getItem(), offer.getResult().getCount());
            put(container, offer.getCostA().copy());
        }
        offer.increaseUses();
        if (deal.villageBuys() && trader instanceof ServerPlayer player) {
            VillageReputation.add(player, level, village, net.aulcolonies.village.Reputation.HELP_TRADE, PlayerText.t(player, "помощь деревне", "helping the village"));
        }
        level.playSound(null, clicked, SoundEvents.VILLAGER_YES, net.minecraft.sounds.SoundSource.BLOCKS, 0.6f, 1.0f);
        // Предложения — по фактическому сундуку после сделки; окно получает новые числа.
        refresh();
        if (trader instanceof ServerPlayer player && player.containerMenu instanceof MerchantMenu menu) {
            player.sendMerchantOffers(menu.containerId, offers, 1, 0, false, false);
        }
    }

    private void put(Container container, ItemStack stack) {
        for (int slot = 0; slot < container.getContainerSize() && !stack.isEmpty(); slot++) {
            var current = container.getItem(slot);
            if (current.isEmpty()) {
                container.setItem(slot, stack.copy());
                stack.setCount(0);
            } else if (ItemStack.isSameItemSameComponents(current, stack) && current.getCount() < current.getMaxStackSize()) {
                int moved = Math.min(stack.getCount(), current.getMaxStackSize() - current.getCount());
                current.grow(moved);
                stack.shrink(moved);
            }
        }
        container.setChanged();
        // Сундук переполнили между пересчётами: предмет не пропадает, а выпадает у прилавка.
        if (!stack.isEmpty()) Block.popResource(level, clicked.above(), stack);
    }

    private void take(Container container, Item item, int count) {
        int left = count;
        for (int slot = 0; slot < container.getContainerSize() && left > 0; slot++) {
            var current = container.getItem(slot);
            // Именные, зачарованные и изношенные стопки прилавок не трогает.
            if (!current.is(item) || !current.getComponentsPatch().isEmpty()) continue;
            int taken = Math.min(left, current.getCount());
            current.shrink(taken);
            left -= taken;
        }
        container.setChanged();
        if (left > 0) {
            ModConstants.LOGGER.warn("[AUL Colonies] Market at {} could not take {} x{} (village {})", clicked,
                    BuiltInRegistries.ITEM.getKey(item), left, village.id().value());
        }
    }

    private static Map<String, Long> contents(Container container) {
        var result = new TreeMap<String, Long>();
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (!stack.isEmpty() && stack.getComponentsPatch().isEmpty()) {
                result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
            }
        }
        return result;
    }

    /** Сколько предметов каждого вида из {@code ids} ещё влезет: пустые слоты плюс неполные стопки этого вида. */
    private static Map<String, Long> room(Container container, java.util.Set<String> ids) {
        long empty = 0;
        var partial = new HashMap<String, Long>();
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.isEmpty()) empty++;
            else if (stack.getComponentsPatch().isEmpty()) {
                partial.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) (stack.getMaxStackSize() - stack.getCount()), Long::sum);
            }
        }
        var result = new HashMap<String, Long>();
        for (var id : ids) result.put(id, empty * maxStack(id) + partial.getOrDefault(id, 0L));
        return result;
    }

    static int maxStack(String id) {
        var item = item(id);
        return item == null ? 64 : new ItemStack(item).getMaxStackSize();
    }

    private static Item item(String id) {
        var parsed = Identifier.tryParse(id);
        return parsed == null ? null : BuiltInRegistries.ITEM.getOptional(parsed).orElse(null);
    }

    @Override public void setTradingPlayer(Player player) { trader = player; }
    @Override public Player getTradingPlayer() { return trader; }
    @Override public MerchantOffers getOffers() { return offers; }
    @Override public void overrideOffers(MerchantOffers offers) {}
    @Override public void notifyTradeUpdated(ItemStack stack) {}
    @Override public int getVillagerXp() { return 0; }
    @Override public void overrideXp(int xp) {}
    @Override public boolean showProgressBar() { return false; }
    @Override public SoundEvent getNotifyTradeSound() { return SoundEvents.VILLAGER_YES; }
    @Override public boolean canRestock() { return false; }
    @Override public boolean isClientSide() { return false; }

    @Override
    public boolean stillValid(Player player) {
        return trader == player && level.getBlockState(clicked).is(Blocks.CHEST)
                && player.distanceToSqr(clicked.getX() + 0.5, clicked.getY() + 0.5, clicked.getZ() + 0.5) <= 64;
    }
}
