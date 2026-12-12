package net.aulcolonies.integration.fabric;

import com.mojang.brigadier.Command;
import com.mojang.datafixers.util.Either;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.Dynamic;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.MarketPlan;
import net.aulcolonies.governance.Election;
import net.aulcolonies.governance.Faction;
import net.aulcolonies.governance.MayorPolicy;
import net.aulcolonies.governance.Relation;
import net.aulcolonies.governance.State;
import net.aulcolonies.governance.States;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageNames;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.ChatFormatting;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

/**
 * Государство и раис в игре (G15, модуль G6). Реестр государств ({@link States}) — вложение Fabric Data Attachment
 * {@code aul_colonies:states} на верхнем мире ({@code server.overworld()}): государство охватывает несколько поселений, поэтому
 * лежит не на чанке одной деревни, а в данных мира (Fabric пишет вложения мира в {@code data/fabric_attachments.dat}); схема
 * сохранений мода не меняется, миры без вложения читаются как «государств нет».
 *
 * <p>Ежедневная проверка поселения ({@link VillageGovernance#evaluate}) вызывает {@link #daily}: показатели поселения-члена,
 * выбытие раиса-жителя, выборы раиса советом мэров раз в {@link State#TERM_DAYS} дней и неделя раиса раз в
 * {@link State#WEEK_DAYS} дней (заказы перевозки из излишков в нехватку, их везёт торговец P9 — {@link VillageTrade}).
 * Дочерняя деревня входит в государство основателя при основании ({@link #founded}); союз заключают главы сторон командой
 * {@code /aul state ally} или оператор. Серверный поток.
 */
public final class VillageStates {
    /** Тег должности раиса-жителя: под ролью строка «[Раис]» вместо «[Мэр]». */
    public static final String RAIS_TAG = "aul_colonies.office.rais";
    /** Репутация игрока у деревни с NPC-главой, при которой она принимает его предложение союза (порог кандидатуры G3). */
    public static final int ALLIANCE_REPUTATION = Election.MIN_PLAYER_REPUTATION;
    private static final int ANNOUNCE_RADIUS = 256;
    private static final int MAX_SHOWN_TRANSPORTS = 3;

    private static Codec<UUID> uuid() { return UUIDUtil.CODEC; }

    private static <E extends Enum<E>> Codec<E> named(Class<E> type, E fallback) {
        return Codec.STRING.xmap(value -> {
            for (var constant : type.getEnumConstants()) if (constant.name().equalsIgnoreCase(value)) return constant;
            return fallback;
        }, value -> value.name().toLowerCase(Locale.ROOT));
    }

    /** Исключение конструктора записи при чтении — ошибка этой записи ({@link DataResult}), а не падение загрузки реестра. */
    private static <A> Codec<A> guarded(Codec<A> codec) {
        return new Codec<>() {
            @Override
            public <T> DataResult<Pair<A, T>> decode(DynamicOps<T> ops, T input) {
                try {
                    return codec.decode(ops, input);
                } catch (RuntimeException exception) {
                    return DataResult.error(exception::getMessage);
                }
            }

            @Override
            public <T> DataResult<T> encode(A input, DynamicOps<T> ops, T prefix) { return codec.encode(input, ops, prefix); }
        };
    }

    /** Список, из которого битая запись отбрасывается, а остальные читаются; сверх {@code max} — отбрасываются. */
    private static <A> Codec<List<A>> tolerant(Codec<A> codec, int max) {
        return Codec.list(Codec.either(guarded(codec), Codec.PASSTHROUGH)).xmap(list -> {
            var result = new ArrayList<A>();
            for (var entry : list) {
                if (result.size() >= max) break;
                entry.left().ifPresent(result::add);
            }
            return result;
        }, list -> list.stream().map(Either::<A, Dynamic<?>>left).toList());
    }

    static final Codec<State.Standing> STANDING = RecordCodecBuilder.create(instance -> instance.group(
            Codec.LONG.fieldOf("day").forGetter(State.Standing::day),
            uuid().fieldOf("mayor").forGetter(State.Standing::mayor),
            Codec.BOOL.fieldOf("player").forGetter(State.Standing::player),
            Codec.STRING.fieldOf("name").forGetter(State.Standing::name),
            named(MayorPolicy.Character.class, MayorPolicy.Character.TRADER).fieldOf("character").forGetter(State.Standing::character),
            Codec.INT.fieldOf("food").forGetter(State.Standing::food),
            Codec.INT.fieldOf("housing").forGetter(State.Standing::housing),
            Codec.INT.fieldOf("approval").forGetter(State.Standing::approval)).apply(instance, State.Standing::new));
    static final Codec<State.Member> MEMBER = RecordCodecBuilder.create(instance -> instance.group(
            uuid().fieldOf("village").forGetter(State.Member::village),
            Codec.LONG.fieldOf("joined").forGetter(State.Member::joined),
            named(State.Joined.class, State.Joined.ALLIANCE).fieldOf("via").forGetter(State.Member::via),
            uuid().optionalFieldOf("parent").forGetter(State.Member::parent),
            STANDING.optionalFieldOf("standing").forGetter(State.Member::standing)).apply(instance, State.Member::new));
    static final Codec<State.Rais> RAIS = RecordCodecBuilder.create(instance -> instance.group(
            uuid().fieldOf("village").forGetter(State.Rais::village),
            uuid().fieldOf("holder").forGetter(State.Rais::holder),
            Codec.BOOL.fieldOf("player").forGetter(State.Rais::player),
            Codec.STRING.fieldOf("name").forGetter(State.Rais::name)).apply(instance, State.Rais::new));
    static final Codec<State.Tally> TALLY = RecordCodecBuilder.create(instance -> instance.group(
            uuid().fieldOf("village").forGetter(State.Tally::village),
            Codec.STRING.fieldOf("name").forGetter(State.Tally::name),
            Codec.INT.fieldOf("votes").forGetter(State.Tally::votes),
            Codec.INT.fieldOf("total").forGetter(State.Tally::total)).apply(instance, State.Tally::new));
    static final Codec<State.Transport> TRANSPORT = RecordCodecBuilder.create(instance -> instance.group(
            Codec.LONG.fieldOf("day").forGetter(State.Transport::day),
            uuid().fieldOf("from").forGetter(State.Transport::from),
            uuid().fieldOf("to").forGetter(State.Transport::to),
            Codec.STRING.fieldOf("item").forGetter(State.Transport::item),
            Codec.INT.fieldOf("count").forGetter(State.Transport::count),
            Codec.INT.fieldOf("delivered").forGetter(State.Transport::delivered),
            uuid().optionalFieldOf("carrier").forGetter(State.Transport::carrier),
            Codec.INT.optionalFieldOf("loaded", 0).forGetter(State.Transport::loaded)).apply(instance, State.Transport::new));
    static final Codec<State> STATE = RecordCodecBuilder.create(instance -> instance.group(
            uuid().fieldOf("id").forGetter(State::id),
            Codec.LONG.fieldOf("created").forGetter(State::created),
            uuid().fieldOf("capital").forGetter(State::capital),
            tolerant(MEMBER, State.MAX_MEMBERS).fieldOf("members").forGetter(State::members),
            Codec.INT.fieldOf("term").forGetter(State::term),
            Codec.LONG.fieldOf("term_start").forGetter(State::termStart),
            RAIS.optionalFieldOf("rais").forGetter(State::rais),
            RAIS.optionalFieldOf("deputy").forGetter(State::deputy),
            Codec.unboundedMap(UUIDUtil.STRING_CODEC, UUIDUtil.CODEC).fieldOf("votes").forGetter(State::votes),
            TALLY.sizeLimitedListOf(State.MAX_MEMBERS).fieldOf("ballot").forGetter(State::ballot),
            Codec.LONG.optionalFieldOf("week").forGetter(State::week),
            tolerant(TRANSPORT, State.MAX_TRANSPORTS).fieldOf("transports").forGetter(State::transports)).apply(instance, State::new));
    static final Codec<States.Proposal> PROPOSAL = RecordCodecBuilder.create(instance -> instance.group(
            uuid().fieldOf("from").forGetter(States.Proposal::from),
            uuid().fieldOf("to").forGetter(States.Proposal::to),
            uuid().fieldOf("by").forGetter(States.Proposal::by),
            Codec.LONG.fieldOf("day").forGetter(States.Proposal::day)).apply(instance, States.Proposal::new));
    /** Фракция (G16): ключ — {@link States#factionId}, цвет по имени константы, имя от главы — если задано. */
    static final Codec<Faction> FACTION = RecordCodecBuilder.create(instance -> instance.group(
            uuid().fieldOf("id").forGetter(Faction::id),
            named(Faction.Color.class, Faction.Color.SILVER).fieldOf("color").forGetter(Faction::color),
            Codec.STRING.optionalFieldOf("name").forGetter(Faction::name)).apply(instance, Faction::new));
    static final Codec<Relation.Event> RELATION_EVENT = RecordCodecBuilder.create(instance -> instance.group(
            Codec.LONG.fieldOf("day").forGetter(Relation.Event::day),
            named(Relation.Cause.class, Relation.Cause.TRADE).fieldOf("cause").forGetter(Relation.Event::cause),
            Codec.INT.fieldOf("delta").forGetter(Relation.Event::delta)).apply(instance, Relation.Event::new));
    static final Codec<Relation.Offer> RELATION_OFFER = RecordCodecBuilder.create(instance -> instance.group(
            uuid().fieldOf("from").forGetter(Relation.Offer::from),
            named(Relation.Status.class, Relation.Status.PEACE).fieldOf("status").forGetter(Relation.Offer::status),
            Codec.LONG.fieldOf("day").forGetter(Relation.Offer::day)).apply(instance, Relation.Offer::new));
    /** Сырая запись отношения: проверка инвариантов — в конструкторе {@link Relation}, ошибка не роняет чтение мира. */
    private record RawRelation(UUID first, UUID second, int score, long day, Relation.Status status, long since, Relation.Actor by,
                               Optional<Relation.Offer> offer, List<Relation.Event> events) {}

    /** Отношение фракций (G17): пара ключей {@link States#factionId}, оценка на день, статус, кем и когда установлен. */
    static final Codec<Relation> RELATION = RecordCodecBuilder.<RawRelation>create(instance -> instance.group(
            uuid().fieldOf("first").forGetter(RawRelation::first),
            uuid().fieldOf("second").forGetter(RawRelation::second),
            Codec.INT.optionalFieldOf("score", 0).forGetter(RawRelation::score),
            Codec.LONG.optionalFieldOf("day", 0L).forGetter(RawRelation::day),
            named(Relation.Status.class, Relation.Status.PEACE).optionalFieldOf("status", Relation.Status.PEACE).forGetter(RawRelation::status),
            Codec.LONG.optionalFieldOf("since", 0L).forGetter(RawRelation::since),
            named(Relation.Actor.class, Relation.Actor.RULE).optionalFieldOf("by", Relation.Actor.RULE).forGetter(RawRelation::by),
            RELATION_OFFER.optionalFieldOf("offer").forGetter(RawRelation::offer),
            RELATION_EVENT.sizeLimitedListOf(Relation.MAX_EVENTS).optionalFieldOf("events", List.of()).forGetter(RawRelation::events))
            .apply(instance, RawRelation::new)).comapFlatMap(raw -> {
                try {
                    return com.mojang.serialization.DataResult.success(new Relation(raw.first(), raw.second(), raw.score(), raw.day(), raw.status(),
                            raw.since(), raw.by(), raw.offer(), raw.events()));
                } catch (RuntimeException exception) {
                    return com.mojang.serialization.DataResult.error(exception::getMessage);
                }
            }, relation -> new RawRelation(relation.first(), relation.second(), relation.score(), relation.day(), relation.status(),
                    relation.since(), relation.by(), relation.offer(), relation.events()));
    static final Codec<States> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            STATE.sizeLimitedListOf(States.MAX_STATES).fieldOf("states").forGetter(States::states),
            PROPOSAL.sizeLimitedListOf(States.MAX_PROPOSALS).optionalFieldOf("proposals", List.of()).forGetter(States::proposals),
            FACTION.sizeLimitedListOf(States.MAX_FACTIONS).optionalFieldOf("factions", List.of()).forGetter(States::factions),
            RELATION.sizeLimitedListOf(States.MAX_RELATIONS).lenientOptionalFieldOf("relations", List.of()).forGetter(States::relations))
            .apply(instance, States::new));

    public static final AttachmentType<States> TYPE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "states"), builder -> builder.persistent(CODEC));

    private VillageStates() {}

    /** Регистрирует тип вложения до загрузки миров. */
    public static void initialize() {}

    // ---- Хранение ----

    /** Реестр государств мира; без вложения — пустой. */
    public static States read(MinecraftServer server) {
        return server.overworld().getAttachedOrElse(TYPE, States.EMPTY);
    }

    static void write(MinecraftServer server, States before, States after) {
        if (after.equals(before)) return;
        if (after.isEmpty()) server.overworld().removeAttached(TYPE);
        else server.overworld().setAttached(TYPE, after);
    }

    /** Государство поселения. */
    public static Optional<State> of(MinecraftServer server, VillageId village) {
        return read(server).of(village.value());
    }

    /** Реестр без заброшенных и исчезнувших поселений и без устаревших предложений. */
    private static States pruned(ServerSession session, States registry, long today) {
        var active = new HashSet<UUID>();
        for (var village : session.villages().villages()) if (village.state() == VillageState.ACTIVE) active.add(village.id().value());
        return registry.prune(active, today);
    }

    // ---- Ежедневная проверка поселения ----

    /**
     * Шаг государства при ежедневной проверке поселения: показатели поселения-члена, выбытие раиса-жителя, выборы раиса и неделя
     * раиса. Возвращает жителя этого поселения, который сейчас раис (для тега «[Раис]»).
     */
    static Optional<UUID> daily(ServerLevel level, ServerSession session, VillageEconomy economy, Village village,
                                VillageGovernance.Report report, List<Villager> all) {
        var server = level.getServer();
        long today = report.day();
        var before = read(server);
        var registry = pruned(session, before, today);
        var id = village.id().value();
        var found = registry.of(id);
        if (found.isEmpty()) {
            write(server, before, registry);
            return Optional.empty();
        }
        var state = found.get().standing(id, standing(level, village, report, all));
        var rais = state.rais();
        if (rais.isPresent() && !rais.get().player() && rais.get().village().equals(id)
                && all.stream().noneMatch(villager -> villager.getUUID().equals(rais.get().holder()))) {
            // Раис-житель выбыл (умер, ушёл с территории): место занимает заместитель, иначе выборы.
            state = state.vacate();
            var next = state.rais();
            ModConstants.LOGGER.info("[AUL Colonies] State {}: rais {} left; acting rais {}", state.id(), rais.get().holder(),
                    next.map(State.Rais::holder).map(UUID::toString).orElse("none, election"));
            var current = state;
            announce(server, session, state, player -> next.map(value -> PlayerText.t(player,
                            "Раис " + PlayerText.citizen(player, rais.get().name()) + " выбыл; раисом стал заместитель — " + who(player, value) + ".",
                            "Rais " + PlayerText.citizen(player, rais.get().name()) + " is gone; the deputy " + who(player, value) + " is now rais."))
                    .orElseGet(() -> PlayerText.t(player, "Раис " + PlayerText.citizen(player, rais.get().name()) + " выбыл; совет мэров государства "
                                    + title(player, current) + " выберет нового.",
                            "Rais " + PlayerText.citizen(player, rais.get().name()) + " is gone; the mayors' council of " + title(player, current) + " will elect a new one.")));
        }
        if (state.electionDue(today)) {
            var outcome = state.elect(today);
            if (outcome.held()) {
                state = outcome.state();
                var elected = state;
                ModConstants.LOGGER.info("[AUL Colonies] State {}: rais election term {}: {} (village {}); votes {}", state.id(), state.term(),
                        state.rais().map(State.Rais::holder).orElse(null), state.capital(), outcome.votes());
                announce(server, session, state, player -> PlayerText.t(player,
                        "Совет мэров государства " + title(player, elected) + " выбрал раиса: " + who(player, elected.rais().orElseThrow())
                                + "; столица — " + PlayerText.village(player, new VillageId(elected.capital())) + ". " + ballot(player, elected),
                        "The mayors' council of " + title(player, elected) + " elected the rais: " + who(player, elected.rais().orElseThrow())
                                + "; capital: " + PlayerText.village(player, new VillageId(elected.capital())) + ". " + ballot(player, elected)));
            }
        }
        if (state.weekDue(today)) {
            var balances = balances(server, session, economy, state);
            state = state.plan(balances, today);
            var planned = state;
            ModConstants.LOGGER.info("[AUL Colonies] State {}: rais week day {}: balances of {} of {} villages, transports {}", state.id(), today,
                    balances.size(), state.members().size(), state.transports());
            if (!state.transports().isEmpty()) {
                announce(server, session, state, player -> PlayerText.t(player,
                        "Раис государства " + title(player, planned) + " распорядился о перевозках: " + transports(player, planned.transports(), false),
                        "The rais of " + title(player, planned) + " ordered transports: " + transports(player, planned.transports(), false)));
            }
        }
        write(server, before, registry.with(state));
        var holder = state.rais().filter(value -> !value.player() && value.village().equals(id)).map(State.Rais::holder);
        return holder;
    }

    /** Показатели поселения на сегодня: мэр (игрок или житель), характер решающего NPC, еда к норме, жильё взрослых, одобрение. */
    private static State.Standing standing(ServerLevel level, Village village, VillageGovernance.Report report, List<Villager> all) {
        var term = VillageElections.read(level, village).or(report::term);
        var player = term.flatMap(VillageElections.Data::mayor);
        var input = report.input();
        int food = input.foodNorm() <= 0 ? 100 : (int) Math.min(100, input.food() * 100 / input.foodNorm());
        int adults = 0;
        int housed = 0;
        for (var villager : all) {
            if (villager.isBaby()) continue;
            adults++;
            if (villager.getBrain().hasMemoryValue(MemoryModuleType.HOME)) housed++;
        }
        int housing = adults == 0 ? 100 : housed * 100 / adults;
        int approval = term.flatMap(VillageElections.Data::approval).map(net.aulcolonies.governance.Approval.State::percent).orElse(100);
        return new State.Standing(report.day(), player.map(Election.Player::id).orElse(report.mayor()), player.isPresent(),
                player.map(Election.Player::name).orElseGet(() -> VillageBoard.citizenName(level, report.mayor())),
                report.decision().character(), food, housing, approval);
    }

    /**
     * Балансы поселений-членов для недели раиса: свободные излишки склада (как у прилавка и торговца) и нехватки — то, что план
     * запросов отдаёт игроку. Только поселения с загруженной территорией и посчитанным планом; теги, категории и изумруды не везут.
     */
    private static List<State.Balance> balances(MinecraftServer server, ServerSession session, VillageEconomy economy, State state) {
        var result = new ArrayList<State.Balance>();
        for (var member : state.members()) {
            var village = session.villages().find(new VillageId(member.village()));
            if (village.isEmpty() || village.get().state() != VillageState.ACTIVE) continue;
            var level = CitizenController.level(server, village.get());
            if (level == null || !VillageDevelopment.territoryLoaded(level, village.get())) continue;
            var plan = economy.requests().plan(village.get().id());
            if (plan.isEmpty()) continue;
            var surplus = new TreeMap<String, Long>();
            VillageMarket.surplus(level, economy, session.warehouses(), village.get()).forEach((item, count) -> {
                if (portable(item)) surplus.put(item, count);
            });
            var shortage = new TreeMap<String, Long>();
            plan.get().plan().player().forEach((item, count) -> { if (portable(item)) shortage.put(item, count); });
            result.add(new State.Balance(member.village(), surplus, shortage));
        }
        return result;
    }

    private static boolean portable(String item) {
        return !item.startsWith("#") && !item.startsWith("@") && !item.equals(MarketPlan.EMERALD);
    }

    // ---- Основание, перевозки ----

    /** Дочерняя деревня (P11) входит в государство основателя; у одиночного основателя появляется государство. */
    static void founded(ServerLevel level, ServerSession session, VillageEconomy economy, Village parent, Village child) {
        var server = level.getServer();
        long today = level.getGameTime() / VillageGovernance.DAY_TICKS;
        var standing = economy.governance().report(parent.id())
                .map(report -> standing(level, parent, report, VillageGovernance.villagers(level, parent)));
        var before = read(server);
        var registry = pruned(session, before, today);
        var after = registry.found(UUID.randomUUID(), parent.id().value(), child.id().value(), today, standing);
        write(server, before, after);
        var state = after.of(child.id().value());
        if (state.isEmpty()) {
            ModConstants.LOGGER.warn("[AUL Colonies] Village {} founded by {} did not join a state (limit of states or members)",
                    child.id().value(), parent.id().value());
            return;
        }
        boolean fresh = registry.of(parent.id().value()).isEmpty();
        ModConstants.LOGGER.info("[AUL Colonies] Village {} joins state {} of founder {}{}", child.id().value(), state.get().id(),
                parent.id().value(), fresh ? " (new state)" : "");
        announce(server, session, state.get(), player -> PlayerText.t(player,
                "Новое поселение " + PlayerText.village(player, child.id()) + " входит в государство " + title(player, state.get())
                        + (fresh ? " — совет мэров выберет раиса." : "."),
                "The new settlement " + PlayerText.village(player, child.id()) + " joins " + title(player, state.get())
                        + (fresh ? " — the mayors' council will elect a rais." : ".")));
    }

    /** Открытые заказы перевозки недели раиса, которые везёт торговец поселения {@code from}. */
    static List<State.Transport> transports(MinecraftServer server, VillageId from) {
        return read(server).of(from.value()).map(state -> state.open(from.value())).orElse(List.of());
    }

    /** Торговец {@code carrier} доставил груз по заказу раиса: засчитывается в заказ перевозки, отметка груза снимается. */
    static void delivered(MinecraftServer server, VillageId from, VillageId to, String item, int count, UUID carrier) {
        var before = read(server);
        var after = before.update(from.value(), state -> state.delivered(from.value(), to.value(), item, count, Optional.of(carrier)));
        write(server, before, after);
        if (!after.equals(before)) {
            ModConstants.LOGGER.info("[AUL Colonies] State transport {} -> {}: {} x{} delivered", from.value(), to.value(), item, count);
        }
    }

    /** Торговец {@code carrier} забрал груз по заказу раиса: заказ отмечается грузом в пути и не выдаётся второй раз. */
    static void loaded(MinecraftServer server, VillageId from, VillageId to, String item, int count, UUID carrier) {
        var before = read(server);
        write(server, before, before.update(from.value(), state -> state.load(from.value(), to.value(), item, count, carrier)));
    }

    /** Торговец {@code carrier} вернул груз домой: заказы, которые он вёз, снова свободны. */
    static void unloaded(MinecraftServer server, VillageId from, UUID carrier) {
        var before = read(server);
        write(server, before, before.update(from.value(), state -> state.unload(carrier)));
    }

    /** Заказ перевозки поселения {@code from}, груз которого везёт торговец {@code carrier}. */
    static Optional<State.Transport> carried(MinecraftServer server, VillageId from, UUID carrier) {
        return read(server).of(from.value()).flatMap(state -> state.carried(carrier));
    }

    // ---- Текст ----

    /** Название государства: по столице, «государство «Столица»». */
    public static String title(Entity viewer, State state) {
        return PlayerText.t(viewer, "«" + VillageNames.village(new VillageId(state.capital())) + "»",
                "\"" + VillageNames.latin(VillageNames.village(new VillageId(state.capital()))) + "\"");
    }

    private static String who(Entity viewer, State.Rais rais) {
        return (rais.player() ? rais.name() : PlayerText.citizen(viewer, rais.name()))
                + PlayerText.t(viewer, rais.player() ? " (игрок, мэр " : " (житель, мэр ", rais.player() ? " (player, mayor of " : " (resident, mayor of ")
                + PlayerText.village(viewer, new VillageId(rais.village())) + ")";
    }

    private static String ballot(Entity viewer, State state) {
        var text = new StringBuilder(PlayerText.t(viewer, "Голоса: ", "Votes: "));
        for (int index = 0; index < state.ballot().size(); index++) {
            var tally = state.ballot().get(index);
            if (index > 0) text.append(", ");
            text.append(PlayerText.village(viewer, new VillageId(tally.village()))).append(' ').append(tally.votes());
        }
        return text.toString();
    }

    private static String transports(Entity viewer, List<State.Transport> orders, boolean progress) {
        var text = new StringBuilder();
        for (int index = 0; index < orders.size(); index++) {
            var order = orders.get(index);
            if (index > 0) text.append("; ");
            text.append(PlayerText.village(viewer, new VillageId(order.from()))).append(" → ").append(PlayerText.village(viewer, new VillageId(order.to())))
                    .append(": ").append(order.item()).append(progress ? " " + order.delivered() + "/" + order.count() : " ×" + order.count());
        }
        return text.toString();
    }

    /** Строки сводки у колокола (G15): государство, раис и выборы раиса, открытые перевозки; одиночное поселение строк не даёт. */
    static List<Component> summary(ServerPlayer viewer, MinecraftServer server, Village village, long today) {
        var state = of(server, village.id());
        if (state.isEmpty()) return List.of();
        var lines = new ArrayList<Component>();
        var value = state.get();
        boolean capital = value.capital().equals(village.id().value());
        String head = PlayerText.t(viewer, "Государство " + title(viewer, value) + (capital ? " (столица)" : "") + ", поселений " + value.members().size(),
                "State " + title(viewer, value) + (capital ? " (capital)" : "") + ", settlements: " + value.members().size());
        long days = Math.max(0, value.electionDay() - today);
        String rais = value.rais().map(holder -> PlayerText.t(viewer, "; раис — ", "; rais: ") + who(viewer, holder)
                        + PlayerText.t(viewer, ", выборы раиса через " + days + " дн.", ", rais election in " + days + " days"))
                .orElse(PlayerText.t(viewer, "; раиса выберет совет мэров", "; the mayors' council will elect a rais"));
        lines.add(Component.literal(head + rais).withStyle(ChatFormatting.AQUA));
        var open = value.transports().stream().filter(order -> !order.done()).limit(MAX_SHOWN_TRANSPORTS).toList();
        if (!open.isEmpty()) {
            lines.add(Component.literal(PlayerText.t(viewer, "Перевозки раиса: ", "Rais transports: ") + transports(viewer, open, true))
                    .withStyle(ChatFormatting.GRAY));
        }
        return lines;
    }

    /** Подробно о государстве для {@code /aul state} и {@code /aul village state}. */
    public static List<Component> describe(Entity viewer, MinecraftServer server, State state, long today) {
        var lines = new ArrayList<Component>();
        lines.add(Component.literal(PlayerText.t(viewer, "Государство " + title(viewer, state) + " — поселений " + state.members().size()
                        + ", с дня " + state.created() + "; id " + state.id(),
                "State " + title(viewer, state) + " — settlements: " + state.members().size() + ", since day " + state.created() + "; id " + state.id()))
                .withStyle(ChatFormatting.GOLD));
        long days = Math.max(0, state.electionDay() - today);
        lines.add(Component.literal(state.rais().map(rais -> PlayerText.t(viewer,
                        "Раис: " + who(viewer, rais) + ", срок №" + state.term() + " до дня " + state.electionDay() + " (через " + days + " дн.)"
                                + state.deputy().map(deputy -> "; заместитель — " + who(viewer, deputy)).orElse(""),
                        "Rais: " + who(viewer, rais) + ", term #" + state.term() + " until day " + state.electionDay() + " (in " + days + " days)"
                                + state.deputy().map(deputy -> "; deputy: " + who(viewer, deputy)).orElse("")))
                .orElse(PlayerText.t(viewer, "Раиса пока нет: совет мэров выберет его при ближайшей проверке поселения с известными показателями.",
                        "No rais yet: the mayors' council elects one at the next check of a settlement with known indicators."))));
        if (!state.ballot().isEmpty()) lines.add(Component.literal(PlayerText.t(viewer, "Последние выборы раиса — ", "Last rais election — ")
                + ballot(viewer, state)).withStyle(ChatFormatting.GRAY));
        for (var member : state.members()) {
            var text = new StringBuilder("• ").append(PlayerText.village(viewer, new VillageId(member.village())));
            if (member.village().equals(state.capital())) text.append(PlayerText.t(viewer, " (столица)", " (capital)"));
            text.append(switch (member.via()) {
                case FOUNDER -> PlayerText.t(viewer, ", основатель", ", founder");
                case FOUNDED -> PlayerText.t(viewer, ", дочернее", ", daughter") + member.parent().map(parent -> PlayerText.t(viewer, " от ", " of ")
                        + PlayerText.village(viewer, new VillageId(parent))).orElse("");
                case ALLIANCE -> PlayerText.t(viewer, ", по союзу", ", by alliance");
            });
            text.append(member.standing().map(standing -> PlayerText.t(viewer,
                    " — мэр " + (standing.player() ? standing.name() + " (игрок)" : PlayerText.citizen(viewer, standing.name())) + ", еда " + standing.food()
                            + ", жильё " + standing.housing() + ", одобрение " + standing.approval() + " (замер дня " + standing.day()
                            + (today > standing.day() ? ", " + (today - standing.day()) + " дн. назад" : "") + ")",
                    " — mayor " + (standing.player() ? standing.name() + " (player)" : PlayerText.citizen(viewer, standing.name())) + ", food " + standing.food()
                            + ", housing " + standing.housing() + ", approval " + standing.approval() + " (measured day " + standing.day()
                            + (today > standing.day() ? ", " + (today - standing.day()) + " days ago" : "") + ")"))
                    .orElse(PlayerText.t(viewer, " — показателей ещё нет", " — no indicators yet")));
            var vote = state.votes().get(member.village());
            if (vote != null) text.append(PlayerText.t(viewer, "; голос мэра — за ", "; mayor's vote: ")).append(PlayerText.village(viewer, new VillageId(vote)));
            lines.add(Component.literal(text.toString()));
        }
        if (state.week().isPresent()) {
            long next = Math.max(0, state.week().get() + State.WEEK_DAYS - today);
            lines.add(Component.literal(PlayerText.t(viewer, "Неделя раиса: день " + state.week().get() + ", следующая через " + next + " дн. Перевозки: ",
                            "Rais week: day " + state.week().get() + ", next in " + next + " days. Transports: ")
                    + (state.transports().isEmpty() ? PlayerText.t(viewer, "нет (излишков под нехватки нет или поселения не загружены)",
                    "none (no surplus for shortages or settlements not loaded)") : transports(viewer, state.transports(), true))));
        }
        lines.add(Component.literal(PlayerText.t(viewer,
                "Раиса выбирает совет мэров раз в " + State.TERM_DAYS + " дн.: NPC-мэр — за лучшие показатели (по характеру), мэр-игрок — /aul state vote <деревня>. "
                        + "Раз в " + State.WEEK_DAYS + " дн. раис велит торговцам везти излишки в нехватку.",
                "The mayors' council elects the rais every " + State.TERM_DAYS + " days: an NPC mayor votes for the best indicators (by character), a player mayor — /aul state vote <village>. "
                        + "Every " + State.WEEK_DAYS + " days the rais tells merchants to carry surplus to shortages.")).withStyle(ChatFormatting.GRAY));
        return lines;
    }

    /** Сообщение игрокам в {@link #ANNOUNCE_RADIUS} блоках от любого поселения государства, каждому один раз. */
    static void announce(MinecraftServer server, ServerSession session, State state, Function<ServerPlayer, String> text) {
        var told = new HashSet<UUID>();
        for (var member : state.members()) {
            var village = session.villages().find(new VillageId(member.village()));
            if (village.isEmpty()) continue;
            var level = CitizenController.level(server, village.get());
            if (level == null) continue;
            var center = village.get().center();
            for (var player : level.players()) {
                double dx = player.getX() - center.x(), dz = player.getZ() - center.z();
                if (dx * dx + dz * dz > (double) ANNOUNCE_RADIUS * ANNOUNCE_RADIUS || !told.add(player.getUUID())) continue;
                player.sendSystemMessage(Component.literal(text.apply(player)).withStyle(ChatFormatting.AQUA));
            }
        }
    }

    // ---- Команды игроков ----

    private record Here(ServerPlayer player, ServerSession session, ServerLevel level, Village village, long today) {}

    private static Here here(ServerPlayer player, ModBootstrap bootstrap) {
        var session = bootstrap.session(player.level().getServer());
        if (session.isEmpty() || !bootstrap.config().general().enabled() || !(player.level() instanceof ServerLevel level)) {
            tell(player, ChatFormatting.RED, "AUL Colonies: серверная сессия ещё не запущена.", "AUL Colonies: the server session has not started yet.");
            return null;
        }
        if (!session.get().villages().writable()) {
            tell(player, ChatFormatting.RED, "AUL Colonies: реестр недоступен — защитный режим сохранений.", "AUL Colonies: the registry is unavailable (protected save mode).");
            return null;
        }
        var village = session.get().villages().findContaining(new VillageLocation(level.dimension().identifier().toString(),
                player.getBlockX(), player.getBlockY(), player.getBlockZ()));
        if (village.isEmpty() || village.get().state() != VillageState.ACTIVE) {
            tell(player, ChatFormatting.RED, "Встаньте на территорию деревни.", "Stand on a village's territory.");
            return null;
        }
        return new Here(player, session.get(), level, village.get(), level.getGameTime() / VillageGovernance.DAY_TICKS);
    }

    private static void tell(ServerPlayer player, ChatFormatting color, String ru, String en) {
        player.sendSystemMessage(Component.literal(PlayerText.t(player, ru, en)).withStyle(color));
    }

    /** {@code /aul state}: государство деревни, где стоит игрок. */
    public static int show(ServerPlayer player, ModBootstrap bootstrap) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var state = of(here.level().getServer(), here.village().id());
        if (state.isEmpty()) {
            tell(player, ChatFormatting.YELLOW, "Деревня " + PlayerText.village(player, here.village().id()) + " не входит в государство. Дочерняя деревня входит "
                            + "в государство основателя; союз заключают главы: /aul state ally <деревня> (раис-игрок или мэр-игрок одиночной деревни).",
                    PlayerText.village(player, here.village().id()) + " is not in a state. A daughter village joins its founder's state; heads make alliances: "
                            + "/aul state ally <village> (a player rais or the player mayor of a lone village).");
            return Command.SINGLE_SUCCESS;
        }
        for (var line : describe(player, here.level().getServer(), state.get(), here.today())) player.sendSystemMessage(line);
        return Command.SINGLE_SUCCESS;
    }

    /** Имена поселений государства, за мэров которых можно голосовать (для подсказок). */
    public static List<String> candidates(ServerPlayer player, ModBootstrap bootstrap) {
        var session = bootstrap.session(player.level().getServer());
        if (session.isEmpty() || !(player.level() instanceof ServerLevel level)) return List.of();
        var village = session.get().villages().findContaining(new VillageLocation(level.dimension().identifier().toString(),
                player.getBlockX(), player.getBlockY(), player.getBlockZ()));
        if (village.isEmpty()) return List.of();
        return of(level.getServer(), village.get().id()).map(state -> state.members().stream()
                .filter(member -> member.standing().isPresent()).map(member -> name(player, member.village())).toList()).orElse(List.of());
    }

    static String name(Entity viewer, UUID village) {
        var name = VillageNames.village(new VillageId(village));
        return PlayerText.russian(viewer) ? name : VillageNames.latin(name);
    }

    /** Поселение из {@code options} по имени: точное совпадение без учёта регистра (русское или латиницей) или однозначное начало. */
    static Optional<UUID> match(List<UUID> options, String input) {
        var wanted = input.trim().toLowerCase(Locale.ROOT);
        var exact = new ArrayList<UUID>();
        var prefix = new ArrayList<UUID>();
        for (var option : options) {
            var name = VillageNames.village(new VillageId(option));
            for (var candidate : List.of(name.toLowerCase(Locale.ROOT), VillageNames.latin(name).toLowerCase(Locale.ROOT))) {
                if (candidate.equals(wanted)) { if (!exact.contains(option)) exact.add(option); }
                else if (candidate.startsWith(wanted) && !prefix.contains(option)) prefix.add(option);
            }
        }
        if (exact.size() == 1) return Optional.of(exact.getFirst());
        if (exact.isEmpty() && prefix.size() == 1) return Optional.of(prefix.getFirst());
        return Optional.empty();
    }

    /** {@code /aul state vote <деревня>}: мэр-игрок поселения государства голосует в совете за мэра названного поселения. */
    public static int vote(ServerPlayer player, ModBootstrap bootstrap, String input) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var server = here.level().getServer();
        var before = read(server);
        var state = before.of(here.village().id().value());
        if (state.isEmpty()) {
            tell(player, ChatFormatting.RED, "Деревня " + PlayerText.village(player, here.village().id()) + " не входит в государство.",
                    PlayerText.village(player, here.village().id()) + " is not in a state.");
            return 0;
        }
        if (!VillageElections.playerMayor(here.level(), here.village()).map(player.getUUID()::equals).orElse(false)) {
            tell(player, ChatFormatting.RED, "В совете государства голосуют мэры поселений: вы не мэр " + PlayerText.village(player, here.village().id())
                            + ". За NPC-мэров голосует их правило.",
                    "Settlement mayors vote in the state council: you are not the mayor of " + PlayerText.village(player, here.village().id())
                            + ". NPC mayors vote by their rule.");
            return 0;
        }
        var options = state.get().members().stream().filter(member -> member.standing().isPresent()).map(State.Member::village).toList();
        var chosen = input == null ? Optional.<UUID>empty() : match(options, input);
        if (chosen.isEmpty()) {
            tell(player, input == null ? ChatFormatting.GOLD : ChatFormatting.RED, (input == null ? "" : "Не найдено однозначно: «" + input + "». ")
                            + "Кандидаты — мэры поселений: " + String.join(", ", options.stream().map(id -> name(player, id)).toList())
                            + ". Выборы раиса — день " + state.get().electionDay() + "; голос можно подать в любой день срока.",
                    (input == null ? "" : "No unique match for \"" + input + "\". ") + "Candidates are settlement mayors: "
                            + String.join(", ", options.stream().map(id -> name(player, id)).toList())
                            + ". Rais election on day " + state.get().electionDay() + "; you may vote on any day of the term.");
            return input == null ? Command.SINGLE_SUCCESS : 0;
        }
        var after = before.with(state.get().vote(here.village().id().value(), chosen.get()));
        write(server, before, after);
        ModConstants.LOGGER.info("[AUL Colonies] State {}: player mayor {} of {} votes for the mayor of {}", state.get().id(), player.getUUID(),
                here.village().id().value(), chosen.get());
        tell(player, ChatFormatting.GREEN, "Ваш голос в совете — за мэра " + PlayerText.village(player, new VillageId(chosen.get()))
                        + ". Выборы раиса — день " + state.get().electionDay() + ".",
                "Your council vote: the mayor of " + PlayerText.village(player, new VillageId(chosen.get())) + ". Rais election on day "
                        + state.get().electionDay() + ".");
        return Command.SINGLE_SUCCESS;
    }

    /** Глава-игрок стороны поселения: раис-игрок государства или мэр-игрок одиночной деревни; пусто — глава NPC. */
    static Optional<UUID> head(MinecraftServer server, States registry, Village village) {
        var state = registry.of(village.id().value());
        if (state.isPresent()) return state.get().rais().filter(State.Rais::player).map(State.Rais::holder);
        return VillageElections.current(server, village).flatMap(VillageElections.Data::mayor).map(Election.Player::id);
    }

    /**
     * {@code /aul state ally <деревня>}: глава-игрок стороны, на территории которой он стоит, предлагает союз названному поселению
     * (активному, в том же измерении, центр не дальше {@link State#REACH} блоков). Глава-игрок другой стороны отвечает тем же
     * предложением; NPC-глава принимает, если репутация предлагающего у названной деревни не ниже {@link #ALLIANCE_REPUTATION}.
     */
    public static int ally(ServerPlayer player, ModBootstrap bootstrap, String input) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var server = here.level().getServer();
        var before = read(server);
        var registry = pruned(here.session(), before, here.today());
        var own = here.village();
        if (!head(server, registry, own).map(player.getUUID()::equals).orElse(false)) {
            tell(player, ChatFormatting.RED, "Союз заключает глава: раис-игрок государства или мэр-игрок одиночной деревни. Вы не глава стороны "
                            + PlayerText.village(player, own.id()) + ".",
                    "Alliances are made by heads: a player rais or the player mayor of a lone village. You do not head the side of "
                            + PlayerText.village(player, own.id()) + ".");
            return 0;
        }
        var ownSide = registry.side(own.id().value());
        var options = new ArrayList<UUID>();
        for (var other : here.session().villages().villages()) {
            if (other.state() != VillageState.ACTIVE || ownSide.contains(other.id().value())
                    || !other.center().dimension().equals(own.center().dimension())) continue;
            long dx = other.center().x() - own.center().x(), dz = other.center().z() - own.center().z();
            if (dx * dx + dz * dz <= (long) State.REACH * State.REACH) options.add(other.id().value());
        }
        var chosen = input == null ? Optional.<UUID>empty() : match(options, input);
        if (chosen.isEmpty()) {
            tell(player, input == null ? ChatFormatting.GOLD : ChatFormatting.RED, (input == null ? "" : "Не найдено однозначно: «" + input + "». ")
                            + "Поселения не дальше " + State.REACH + " блоков: " + (options.isEmpty() ? "нет" : String.join(", ", options.stream().map(id -> name(player, id)).toList())) + ".",
                    (input == null ? "" : "No unique match for \"" + input + "\". ") + "Settlements within " + State.REACH + " blocks: "
                            + (options.isEmpty() ? "none" : String.join(", ", options.stream().map(id -> name(player, id)).toList())) + ".");
            return input == null ? Command.SINGLE_SUCCESS : 0;
        }
        var target = here.session().villages().find(new VillageId(chosen.get())).orElseThrow();
        if (registry.status(own.id().value(), target.id().value()) == Relation.Status.HOSTILITY) {
            // G17: враждующие фракции в одно государство не объединяются.
            tell(player, ChatFormatting.RED, "С фракцией " + PlayerText.village(player, target.id()) + " вражда: сначала мир — /aul faction peace "
                            + name(player, target.id().value()) + ".",
                    "Your faction is hostile to " + PlayerText.village(player, target.id()) + ": make peace first — /aul faction peace "
                            + name(player, target.id().value()) + ".");
            return 0;
        }
        var otherHead = head(server, registry, target);
        if (otherHead.isPresent()) {
            var answer = registry.proposal(target.id().value(), own.id().value(), here.today());
            if (answer.isEmpty()) {
                var after = registry.propose(new States.Proposal(own.id().value(), target.id().value(), player.getUUID(), here.today()), here.today());
                write(server, before, after);
                tell(player, ChatFormatting.YELLOW, "Предложение союза отправлено главе стороны " + PlayerText.village(player, target.id())
                                + ": союз заключится, когда он ответит /aul state ally " + name(player, own.id().value()) + " (в течение " + States.PROPOSAL_DAYS + " дн.).",
                        "Alliance proposal sent to the head of " + PlayerText.village(player, target.id()) + ": it is made when they answer /aul state ally "
                                + name(player, own.id().value()) + " (within " + States.PROPOSAL_DAYS + " days).");
                var other = server.getPlayerList().getPlayer(otherHead.get());
                if (other != null) tell(other, ChatFormatting.GOLD, player.getName().getString() + " предлагает союз стороне "
                                + PlayerText.village(other, target.id()) + ": /aul state ally " + name(other, own.id().value()) + " на территории своей деревни.",
                        player.getName().getString() + " proposes an alliance to " + PlayerText.village(other, target.id()) + ": /aul state ally "
                                + name(other, own.id().value()) + " on your village's territory.");
                ModConstants.LOGGER.info("[AUL Colonies] Alliance proposal {} -> {} by {}", own.id().value(), target.id().value(), player.getUUID());
                return Command.SINGLE_SUCCESS;
            }
            return unite(player, here.session(), server, before, registry, answer.get().from(), own.id().value(), here.today());
        }
        int reputation = VillageReputation.get(player, target.id());
        if (reputation < ALLIANCE_REPUTATION) {
            tell(player, ChatFormatting.RED, "NPC-глава стороны " + PlayerText.village(player, target.id()) + " отказал: ваша репутация у неё " + reputation
                            + ", нужно не меньше " + ALLIANCE_REPUTATION + ".",
                    "The NPC head of " + PlayerText.village(player, target.id()) + " refused: your reputation there is " + reputation + ", at least "
                            + ALLIANCE_REPUTATION + " is needed.");
            return 0;
        }
        return unite(player, here.session(), server, before, registry, own.id().value(), target.id().value(), here.today());
    }

    private static int unite(ServerPlayer player, ServerSession session, MinecraftServer server, States before, States registry,
                             UUID first, UUID second, long today) {
        var allied = registry.ally(first, second, today, UUID.randomUUID());
        switch (allied.union()) {
            case SAME -> {
                tell(player, ChatFormatting.YELLOW, "Эти поселения уже в одном государстве.", "These settlements are already in one state.");
                return 0;
            }
            case FULL -> {
                tell(player, ChatFormatting.RED, "Союз невозможен: в государстве не больше " + State.MAX_MEMBERS + " поселений, государств в мире не больше "
                        + States.MAX_STATES + ".", "No alliance: a state holds at most " + State.MAX_MEMBERS + " settlements, a world at most "
                        + States.MAX_STATES + " states.");
                return 0;
            }
            default -> {}
        }
        write(server, before, allied.states());
        var state = allied.state().orElseThrow();
        ModConstants.LOGGER.info("[AUL Colonies] Alliance {} + {}: {} state {} ({} settlements)", first, second, allied.union(), state.id(),
                state.members().size());
        announce(server, session, state, viewer -> PlayerText.t(viewer,
                "Союз: " + PlayerText.village(viewer, new VillageId(first)) + " и " + PlayerText.village(viewer, new VillageId(second))
                        + " теперь в государстве " + title(viewer, state) + " (поселений " + state.members().size() + ").",
                "Alliance: " + PlayerText.village(viewer, new VillageId(first)) + " and " + PlayerText.village(viewer, new VillageId(second))
                        + " are now in " + title(viewer, state) + " (" + state.members().size() + " settlements)."));
        return Command.SINGLE_SUCCESS;
    }

    /** Союз двух поселений по команде оператора; текст результата для вывода. */
    public static String allyByOperator(MinecraftServer server, ServerSession session, Village first, Village second) {
        if (first.id().equals(second.id())) return "AUL Colonies: это одно поселение.";
        if (first.state() != VillageState.ACTIVE || second.state() != VillageState.ACTIVE) return "AUL Colonies: союз — только между активными поселениями.";
        long today = server.overworld().getGameTime() / VillageGovernance.DAY_TICKS;
        var before = read(server);
        var registry = pruned(session, before, today);
        var allied = registry.ally(first.id().value(), second.id().value(), today, UUID.randomUUID());
        if (allied.union() == States.Union.SAME) return "AUL Colonies: поселения уже в одном государстве.";
        if (allied.union() == States.Union.FULL) return "AUL Colonies: союз невозможен — не больше " + State.MAX_MEMBERS + " поселений в государстве и "
                + States.MAX_STATES + " государств в мире.";
        write(server, before, allied.states());
        var state = allied.state().orElseThrow();
        ModConstants.LOGGER.info("[AUL Colonies] Operator alliance {} + {}: {} state {}", first.id().value(), second.id().value(), allied.union(), state.id());
        return "AUL Colonies: " + switch (allied.union()) {
            case CREATED -> "новое государство";
            case JOINED -> "поселение вошло в государство";
            default -> "государства слились в";
        } + " " + state.id() + ", поселений " + state.members().size() + "; раиса выберет совет мэров при ближайшей проверке.";
    }

    /** Сообщение-строка для оператора о состоянии без государства. */
    public static MutableComponent none(Village village) {
        return Component.literal("AUL Colonies: поселение " + village.id().value() + " не входит в государство.");
    }
}
