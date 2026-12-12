package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.entity.LecternBlockEntity;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Книга «Планы деревни» на кафедре ратуши (B4): план развития и его пояснение, сводка колокола (стройки, дороги, мэр и
 * выборы, нужное от игрока), поправки мэра и приоритеты, разбивка запросов и доска заказов работ. Тексты общие с командами
 * {@code /aul village plan|requests|mayor} и сводкой колокола ({@link VillageBoard#lines}); язык — клиента читающего
 * ({@link PlayerText}).
 * <p>
 * Книга собирается из памяти сессии не чаще раза в {@link #REFRESH_TICKS} тиков на поселение и язык. При ПКМ по кафедре
 * ратуши книга кладётся или заменяется на версию для языка игрока, затем ваниль открывает кафедру. Раз в
 * {@link #REFRESH_TICKS} тиков книга кладётся на пустую загруженную кафедру ратуши (русская версия). Книгу с пометкой
 * {@link #MARKER} нельзя забрать кнопкой кафедры ({@code LecternMenuMixin}). Чужую книгу на кафедре не трогаем.
 * Без ратуши ничего не делается; чанки не загружаются; серверный поток.
 */
public final class TownHallBook {
    /** Не чаще: пересборка книги поселения для одного языка, проход по кафедрам. */
    public static final int REFRESH_TICKS = 1200;
    /** Ключ в {@code minecraft:custom_data} книги ратуши. */
    public static final String MARKER = "aul_colonies_town_hall_book";
    /** Страница книги — 14 строк примерно по 19 символов (ширина 114 пикселей). */
    private static final int ROWS_PER_PAGE = 14;
    private static final int CHARS_PER_ROW = 19;
    private static final int MAX_PAGES = 50;
    /** Длинное пояснение плана обрезается до этого числа символов. */
    private static final int MAX_DETAIL = 240;
    private static final int MAX_REQUESTS = 10;
    private static final int MAX_ORDERS = 15;

    private final ModBootstrap bootstrap;
    private final Map<Key, Cached> books = new HashMap<>();
    private long ticks;

    private record Key(VillageId village, boolean ru) {}

    private record Cached(long tick, WrittenBookContent content) {}

    TownHallBook(ModBootstrap bootstrap) { this.bootstrap = bootstrap; }

    /** Подключает книгу к жизненному циклу сервера и к ПКМ по блоку; вызывается один раз в onInitialize. */
    public static void register(ModBootstrap bootstrap) {
        var instances = new IdentityHashMap<MinecraftServer, TownHallBook>();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> instances.put(server, new TownHallBook(bootstrap)));
        ServerLifecycleEvents.SERVER_STOPPED.register(instances::remove);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var book = instances.get(server);
            if (book != null) book.tick(server);
        });
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (world.isClientSide() || hand != InteractionHand.MAIN_HAND || player.isSpectator()) return InteractionResult.PASS;
            if (!(world instanceof ServerLevel level) || !(player instanceof ServerPlayer viewer)) return InteractionResult.PASS;
            var book = instances.get(level.getServer());
            if (book != null) book.opened(level, hit.getBlockPos(), viewer);
            // Окно кафедры открывает ваниль: к этому моменту книга уже лежит.
            return InteractionResult.PASS;
        });
    }

    /** Книга ратуши (по пометке), а не книга, положенная игроком. */
    public static boolean is(ItemStack stack) {
        return stack.is(Items.WRITTEN_BOOK) && stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().contains(MARKER);
    }

    /**
     * Первая строка книги — пункт плана развития: «План развития: …». Пригодится сходу жителей (B5), чтобы мэр «объявлял»
     * то же, что написано в книге.
     */
    public static String headline(ModBootstrap bootstrap, MinecraftServer server, VillageId village, boolean ru) {
        return bootstrap.development(server).flatMap(development -> development.plan(village))
                .map(plan -> (ru ? "План развития: " : "Development plan: ") + VillageDevelopment.label(plan.decision(), ru))
                .orElse(ru ? "План развития ещё не вычислялся" : "Development plan not calculated yet");
    }

    void tick(MinecraftServer server) {
        if (++ticks < REFRESH_TICKS) return;
        ticks = 0;
        long now = server.overworld().getGameTime();
        books.values().removeIf(cached -> now - cached.tick() >= 2L * REFRESH_TICKS || now < cached.tick());
        if (!bootstrap.config().general().enabled()) return;
        var session = bootstrap.session(server);
        if (session.isEmpty()) return;
        for (var village : List.copyOf(session.get().villages().villages())) {
            var level = CitizenController.level(server, village);
            if (level == null) continue;
            var site = TownHall.find(level, village);
            if (site.isEmpty() || !level.isLoaded(site.get().lectern())) continue;
            if (level.getBlockEntity(site.get().lectern()) instanceof LecternBlockEntity lectern && !lectern.hasBook()) {
                place(level, site.get().lectern(), session.get(), village, null);
            }
        }
    }

    /** ПКМ по блоку: если это кафедра ратуши, кладёт книгу на языке игрока. */
    void opened(ServerLevel level, BlockPos pos, ServerPlayer viewer) {
        if (!bootstrap.config().general().enabled() || !level.getBlockState(pos).is(Blocks.LECTERN)) return;
        var session = bootstrap.session(level.getServer());
        if (session.isEmpty()) return;
        var point = new VillageLocation(level.dimension().identifier().toString(), pos.getX(), pos.getY(), pos.getZ());
        var village = session.get().villages().findContaining(point);
        if (village.isEmpty()) return;
        var site = TownHall.find(level, village.get());
        if (site.isEmpty() || !site.get().lectern().equals(pos)) return;
        place(level, pos, session.get(), village.get(), viewer);
    }

    /** Кладёт книгу на кафедру или заменяет устаревшую книгу ратуши; чужую книгу не трогает. */
    private void place(ServerLevel level, BlockPos pos, ServerSession session, Village village, ServerPlayer viewer) {
        var state = level.getBlockState(pos);
        if (!state.is(Blocks.LECTERN) || !(level.getBlockEntity(pos) instanceof LecternBlockEntity lectern)) return;
        var current = lectern.getBook();
        if (!current.isEmpty() && !is(current)) return;
        var content = content(level, session, village, viewer);
        if (!current.isEmpty() && content.equals(current.get(DataComponents.WRITTEN_BOOK_CONTENT))) return;
        var book = new ItemStack(Items.WRITTEN_BOOK);
        book.set(DataComponents.WRITTEN_BOOK_CONTENT, content);
        var marker = new CompoundTag();
        marker.putBoolean(MARKER, true);
        book.set(DataComponents.CUSTOM_DATA, CustomData.of(marker));
        boolean had = lectern.hasBook();
        // Книга уже помечена resolved: кафедра не разрешает в ней селекторы и счёт.
        lectern.setBook(book);
        if (!had) LecternBlock.resetBookState(null, level, pos, state, true);
    }

    /** Содержимое книги для поселения и языка читающего; пересборка не чаще раза в {@link #REFRESH_TICKS} тиков. */
    private WrittenBookContent content(ServerLevel level, ServerSession session, Village village, ServerPlayer viewer) {
        boolean ru = PlayerText.russian(viewer);
        var key = new Key(village.id(), ru);
        long now = level.getGameTime();
        var cached = books.get(key);
        if (cached != null && now >= cached.tick() && now - cached.tick() < REFRESH_TICKS) return cached.content();
        var pages = paginate(sections(level, session, village, viewer, ru));
        var content = new WrittenBookContent(Filterable.passThrough(ru ? "Планы деревни" : "Village plans"),
                PlayerText.village(viewer, village.id()), 0, pages.stream().map(Filterable::passThrough).toList(), true);
        books.put(key, new Cached(now, content));
        return content;
    }

    /** Разделы книги; каждый начинается с новой страницы. */
    private List<List<Component>> sections(ServerLevel level, ServerSession session, Village village, ServerPlayer viewer, boolean ru) {
        var server = level.getServer();
        var id = village.id();
        var sections = new ArrayList<List<Component>>();

        var plan = new ArrayList<Component>();
        plan.add(Component.literal(PlayerText.village(viewer, id)).withStyle(ChatFormatting.BOLD));
        plan.add(Component.literal((ru ? "Планы деревни, день " : "Village plans, day ") + level.getGameTime() / VillageGovernance.DAY_TICKS)
                .withStyle(ChatFormatting.DARK_GRAY));
        plan.add(Component.literal(headline(bootstrap, server, id, ru)).withStyle(ChatFormatting.DARK_BLUE));
        bootstrap.development(server).flatMap(development -> development.plan(id)).ifPresent(last -> {
            // Пояснение плана пишется по-русски (как в /aul village plan); английскому клиенту — только решение.
            if (ru && !last.detail().isEmpty()) plan.add(Component.literal(truncate(last.detail(), MAX_DETAIL)));
        });
        sections.add(plan);

        // Сводка колокола (P1): жители, уровень, стройки, дороги, мэр, выборы, нужное от игрока. Имя деревни уже в заголовке.
        var board = VillageBoard.lines(level, bootstrap, session, village, viewer);
        sections.add(new ArrayList<>(board.subList(Math.min(1, board.size()), board.size())));

        var economy = bootstrap.economy(server);
        var priorities = new ArrayList<Component>();
        priorities.add(Component.literal(ru ? "Мэр и приоритеты" : "Mayor and priorities").withStyle(ChatFormatting.BOLD));
        var report = economy.flatMap(value -> value.governance().report(id));
        report.ifPresent(value -> {
            priorities.add(Component.literal((ru ? "Поправки мэра: " : "Mayor adjustments: ") + VillageGovernance.adjustments(value.decision(), ru)));
            // Объяснения решений мэра пишутся по-русски, как в /aul village mayor.
            if (ru) for (var reason : value.decision().reasons()) priorities.add(Component.literal("— " + reason));
        });
        var base = session.priorities().table(id);
        var table = economy.map(value -> value.governance().apply(id, base)).orElse(base);
        priorities.add(Component.literal(ru ? "Приоритеты (больше — раньше):" : "Priorities (higher first):"));
        var kinds = new ArrayList<>(List.of(NeedKind.values()));
        kinds.sort(Comparator.comparingInt(table::priority).reversed());
        for (var kind : kinds) {
            int value = table.priority(kind);
            int before = base.priority(kind);
            priorities.add(Component.literal(kind.name().toLowerCase(java.util.Locale.ROOT) + " " + value
                    + (value == before ? "" : " (" + (ru ? "без мэра " : "base ") + before + ")")));
        }
        sections.add(priorities);

        var requests = economy.flatMap(value -> value.requests().plan(id));
        var work = new ArrayList<Component>();
        work.add(Component.literal(ru ? "Запросы и заказы" : "Requests and orders").withStyle(ChatFormatting.BOLD));
        if (requests.isEmpty()) {
            work.add(Component.literal(ru ? "План запросов ещё не вычислялся" : "Request plan not calculated yet"));
        } else {
            var snapshot = requests.get();
            var resolutions = snapshot.plan().requests();
            for (var resolution : resolutions.subList(0, Math.min(MAX_REQUESTS, resolutions.size()))) {
                var request = resolution.request();
                work.add(Component.literal("[" + VillageRequests.priority(request.priority(), snapshot.aging().getOrDefault(request.id(), 0), ru)
                        + "] " + request.item().key() + " ×" + request.count() + " — " + String.join(", ", VillageRequests.parts(resolution, ru))));
            }
            if (resolutions.size() > MAX_REQUESTS) work.add(more(resolutions.size() - MAX_REQUESTS, ru));
            var byProfession = new EnumMap<Profession, List<WorkOrder>>(Profession.class);
            for (var order : snapshot.plan().orders()) byProfession.computeIfAbsent(order.profession(), ignored -> new ArrayList<>()).add(order);
            work.add(Component.literal(ru ? "Доска заказов:" : "Work orders:").withStyle(ChatFormatting.DARK_BLUE));
            if (byProfession.isEmpty()) work.add(Component.literal(ru ? "заказов нет" : "no orders"));
            int shown = 0;
            int total = snapshot.plan().orders().size();
            for (var entry : byProfession.entrySet()) {
                for (var order : entry.getValue()) {
                    if (shown == MAX_ORDERS) break;
                    work.add(Component.literal(entry.getKey().id() + ": " + VillageRequests.order(order, ru)));
                    shown++;
                }
            }
            if (total > shown) work.add(more(total - shown, ru));
        }
        sections.add(work);
        return sections;
    }

    private static Component more(int count, boolean ru) {
        return Component.literal((ru ? "… ещё " : "… and ") + count + (ru ? "" : " more")).withStyle(ChatFormatting.DARK_GRAY);
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }

    /**
     * Раскладка строк по страницам: строка занимает примерно {@code длина/19} рядов, на странице 14 рядов; раздел начинается
     * с новой страницы. Оценка грубая (ширина символов разная), поэтому страница заполняется не до конца строки в строку.
     */
    static List<Component> paginate(List<List<Component>> sections) {
        var pages = new ArrayList<Component>();
        for (var section : sections) {
            MutableComponent page = Component.empty();
            int rows = 0;
            for (var line : section) {
                int height = Math.max(1, (line.getString().length() + CHARS_PER_ROW - 1) / CHARS_PER_ROW);
                if (rows > 0 && rows + height > ROWS_PER_PAGE) {
                    pages.add(page);
                    page = Component.empty();
                    rows = 0;
                }
                if (rows > 0) page.append("\n");
                page.append(line);
                rows += height;
            }
            if (rows > 0) pages.add(page);
            if (pages.size() >= MAX_PAGES) break;
        }
        return pages.size() > MAX_PAGES ? new ArrayList<>(pages.subList(0, MAX_PAGES)) : pages;
    }
}
