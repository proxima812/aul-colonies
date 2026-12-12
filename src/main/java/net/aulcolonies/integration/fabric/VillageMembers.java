package net.aulcolonies.integration.fabric;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.EconomyStatistics;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.governance.Admission;
import net.aulcolonies.governance.Membership;
import net.aulcolonies.village.Reputation;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Членство игроков в деревне и заказ работы игрока (G2): {@code /aul village join|leave} и
 * {@code /aul village order [take|deliver|drop]}. Правила — чистый {@link Membership}.
 *
 * <p><b>Хранение без новой схемы сохранений.</b> Список членов ({@link Membership.Roster}: UUID, имя, день вступления, вклад,
 * заявка на заказ) лежит во вложении Fabric Data Attachment на чанке центра деревни — там же, где состояние выборов
 * ({@link VillageElections}), и сохраняется вместе с чанком; выборы проверяют членство без поиска игрока. У игрока —
 * вложение-указатель {@link #PLAYER} (UUID деревни): одна деревня на игрока и выход из любого места, где загружен центр
 * его деревни. Вступление и выход меняют оба вложения в одном серверном тике; источник истины — список на чанке. Миры без
 * вложений читаются как «членов нет».
 *
 * <p><b>Заказ.</b> Член берёт с доски поселения ({@code WorkOrderBoard}) верхний заказ, не захваченный другим членом
 * (не больше стопки), и сдаёт предметы командой у склада своей деревни: предметы переносятся из инвентаря в сундук склада,
 * сданное пишется в суточную статистику под источником {@link #STATISTICS_SOURCE} — так же, как сдача жителя. Принимается
 * не больше остатка заявки и текущей нужды заказа на доске, поэтому одну нужду нельзя закрыть дважды. Сдача даёт репутацию
 * соразмерно стоимости ({@link Reputation#contribution}, G8), выполненный заказ — ещё {@link Reputation#ORDER_DONE}. Заявка освобождается при выходе, отказе, исчезновении заказа с доски и без сдачи
 * дольше {@link Membership#CLAIM_DAYS} дней (проверяется при чтении, как снятие захвата в MineColonies). Серверный поток.
 *
 * <p><b>Приём и исключение (G11).</b> Режим вступления, заявки и недавно исключённые ({@link Admission}) лежат во вложении
 * {@link #ADMISSION} на том же чанке центра; значение по умолчанию (открыто, без заявок) не хранится. В режиме «по заявке»
 * {@code join} подаёт заявку, мэр-игрок ({@code /aul mayor members}) или оператор ({@code /aul village members}) её принимает
 * или отклоняет; исключение снимает членство, заказ, голос и кандидатуру, как выход.
 */
public final class VillageMembers {
    /** Источник суточной статистики для сдач игроков (рядом с ID профессий жителей). */
    public static final String STATISTICS_SOURCE = "player";
    /** Как близко к сундуку склада стоит игрок при сдаче (блоков). */
    static final int DELIVERY_RANGE = 6;
    /** Сколько сундуков склада перебрать за одну сдачу, если ближайший заполнен. */
    private static final int DELIVERY_CHESTS = 4;

    static final Codec<Membership.Claim> CLAIM = RecordCodecBuilder.<Raw.Claim>create(instance -> instance.group(
                    Codec.STRING.fieldOf("order").forGetter(Raw.Claim::order),
                    Codec.STRING.fieldOf("item").forGetter(Raw.Claim::item),
                    Codec.LONG.fieldOf("count").forGetter(Raw.Claim::count),
                    Codec.LONG.fieldOf("delivered").forGetter(Raw.Claim::delivered),
                    Codec.LONG.fieldOf("day").forGetter(Raw.Claim::day)).apply(instance, Raw.Claim::new))
            .comapFlatMap(raw -> safe(() -> new Membership.Claim(raw.order(), raw.item(), raw.count(), raw.delivered(), raw.day())),
                    claim -> new Raw.Claim(claim.order(), claim.item(), claim.count(), claim.delivered(), claim.day()));
    static final Codec<Membership.Member> MEMBER = RecordCodecBuilder.<Raw.Member>create(instance -> instance.group(
                    UUIDUtil.CODEC.fieldOf("id").forGetter(Raw.Member::id),
                    Codec.STRING.fieldOf("name").forGetter(Raw.Member::name),
                    Codec.LONG.fieldOf("joined_day").forGetter(Raw.Member::joinedDay),
                    Codec.LONG.fieldOf("delivered").forGetter(Raw.Member::delivered),
                    Codec.INT.fieldOf("completed").forGetter(Raw.Member::completed),
                    CLAIM.lenientOptionalFieldOf("claim").forGetter(Raw.Member::claim)).apply(instance, Raw.Member::new))
            .comapFlatMap(raw -> safe(() -> new Membership.Member(raw.id(), raw.name(), raw.joinedDay(), raw.delivered(), raw.completed(), raw.claim())),
                    member -> new Raw.Member(member.id(), member.name(), member.joinedDay(), member.delivered(), member.completed(), member.claim()));
    static final Codec<Membership.Roster> ROSTER = MEMBER.listOf()
            .comapFlatMap(list -> safe(() -> new Membership.Roster(list.size() > Membership.MAX_MEMBERS
                    ? list.subList(0, Membership.MAX_MEMBERS) : list)), Membership.Roster::members);

    /** Список членов деревни на чанке её центра. */
    public static final AttachmentType<Membership.Roster> TYPE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "members"), builder -> builder.persistent(ROSTER));
    static final Codec<Admission.Applicant> APPLICANT = RecordCodecBuilder.create(instance -> instance.group(
            UUIDUtil.CODEC.fieldOf("id").forGetter(Admission.Applicant::id),
            Codec.STRING.fieldOf("name").forGetter(Admission.Applicant::name),
            Codec.LONG.fieldOf("day").forGetter(Admission.Applicant::day),
            Codec.BOOL.optionalFieldOf("approved", false).forGetter(Admission.Applicant::approved)).apply(instance, Admission.Applicant::new));
    static final Codec<Admission.Excluded> EXCLUDED = RecordCodecBuilder.create(instance -> instance.group(
            UUIDUtil.CODEC.fieldOf("id").forGetter(Admission.Excluded::id),
            Codec.STRING.fieldOf("name").forGetter(Admission.Excluded::name),
            Codec.LONG.fieldOf("day").forGetter(Admission.Excluded::day)).apply(instance, Admission.Excluded::new));
    /** Неизвестный режим читается как «открыто» — значение по умолчанию. */
    static final Codec<Admission.Mode> MODE = Codec.STRING.xmap(
            value -> "application".equals(value) ? Admission.Mode.APPLICATION : Admission.Mode.OPEN,
            mode -> mode.name().toLowerCase(Locale.ROOT));
    static final Codec<Admission> ADMISSION_CODEC = RecordCodecBuilder.create(instance -> instance.group(
            MODE.optionalFieldOf("mode", Admission.Mode.OPEN).forGetter(Admission::mode),
            APPLICANT.listOf().lenientOptionalFieldOf("applicants", List.of()).forGetter(Admission::applicants),
            EXCLUDED.listOf().lenientOptionalFieldOf("excluded", List.of()).forGetter(Admission::excluded)).apply(instance, Admission::new));

    /** Режим вступления, заявки и недавно исключённые (G11) на чанке центра деревни. */
    public static final AttachmentType<Admission> ADMISSION = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "admission"), builder -> builder.persistent(ADMISSION_CODEC));
    /** Указатель у игрока: UUID деревни, в которой он состоит; переживает смерть. */
    public static final AttachmentType<UUID> PLAYER = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "membership"), builder -> builder.persistent(UUIDUtil.CODEC).copyOnDeath());

    /** Сырые записи для Codec: проверка инвариантов — в конструкторах {@link Membership}, ошибка чтения не роняет загрузку. */
    private interface Raw {
        record Claim(String order, String item, long count, long delivered, long day) {}

        record Member(UUID id, String name, long joinedDay, long delivered, int completed, Optional<Membership.Claim> claim) {}
    }

    /** Действие {@code /aul village order}. */
    public enum OrderAction { STATUS, TAKE, DELIVER, DROP }

    private VillageMembers() {}

    /** Регистрирует типы вложений до загрузки миров. */
    public static void initialize() {}

    private static <T> DataResult<T> safe(Supplier<T> value) {
        try {
            return DataResult.success(value.get());
        } catch (RuntimeException exception) {
            return DataResult.error(exception::getMessage);
        }
    }

    // ---- Чтение для других модулей ----

    private static LevelChunk chunk(ServerLevel level, Village village) {
        return level.getChunkSource().getChunkNow(village.center().x() >> 4, village.center().z() >> 4);
    }

    /** Список членов; пусто, если чанк центра не загружен. */
    static Optional<Membership.Roster> read(ServerLevel level, Village village) {
        var chunk = chunk(level, village);
        return chunk == null ? Optional.empty() : Optional.of(chunk.getAttachedOrElse(TYPE, Membership.Roster.EMPTY));
    }

    /** Игрок — член деревни (по списку на чанке центра; при незагруженном чанке — нет). */
    public static boolean member(ServerLevel level, Village village, UUID player) {
        return read(level, village).filter(roster -> roster.contains(player)).isPresent();
    }

    private static void write(LevelChunk chunk, Membership.Roster roster) {
        if (roster.members().isEmpty()) chunk.removeAttached(TYPE);
        else chunk.setAttached(TYPE, roster);
    }

    /** Правила приёма на сегодня (истёкшие заявки и отметки исключения сняты). */
    private static Admission admission(LevelChunk chunk, long today) {
        return chunk.getAttachedOrElse(ADMISSION, Admission.DEFAULT).expire(today);
    }

    private static void write(LevelChunk chunk, Admission admission) {
        if (admission.isDefault()) {
            if (chunk.hasAttached(ADMISSION)) chunk.removeAttached(ADMISSION);
        } else if (!admission.equals(chunk.getAttached(ADMISSION))) chunk.setAttached(ADMISSION, admission);
    }

    // ---- Команды ----

    private record Here(ServerSession session, ServerLevel level, Village village, LevelChunk chunk, Membership.Roster roster, long today) {}

    /** Деревня под ногами игрока и её список членов; при неудаче игроку уже сказано, почему. */
    private static Here here(ServerPlayer player, ModBootstrap bootstrap) {
        var session = session(player, bootstrap);
        if (session == null || !(player.level() instanceof ServerLevel level)) return null;
        var village = session.villages().findContaining(new VillageLocation(level.dimension().identifier().toString(),
                player.getBlockX(), player.getBlockY(), player.getBlockZ()));
        if (village.isEmpty() || village.get().state() != VillageState.ACTIVE) {
            tell(player, ChatFormatting.RED, "Подойдите к деревне: команда работает на её территории.",
                    "Go to a village: this command works on its territory.");
            return null;
        }
        var chunk = chunk(level, village.get());
        if (chunk == null) {
            tell(player, ChatFormatting.RED, "Деревня ещё не загружена: подойдите ближе к её центру.", "The village is not loaded yet: move closer to its center.");
            return null;
        }
        long today = level.getGameTime() / VillageGovernance.DAY_TICKS;
        return new Here(session, level, village.get(), chunk, chunk.getAttachedOrElse(TYPE, Membership.Roster.EMPTY), today);
    }

    private static ServerSession session(ServerPlayer player, ModBootstrap bootstrap) {
        var session = bootstrap.session(player.level().getServer());
        if (session.isEmpty() || !bootstrap.config().general().enabled()) {
            tell(player, ChatFormatting.RED, "AUL Colonies: серверная сессия ещё не запущена.", "AUL Colonies: the server session has not started yet.");
            return null;
        }
        return session.get();
    }

    /**
     * {@code /aul village join}: вступить в деревню, на территории которой стоит игрок. В режиме «по заявке» и недавно
     * исключённому — подать заявку; с принятой заявкой — вступить в любом режиме.
     */
    public static int join(ServerPlayer player, ModBootstrap bootstrap) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var id = player.getUUID();
        var name = PlayerText.village(player, here.village().id());
        if (here.roster().contains(id)) {
            player.setAttached(PLAYER, here.village().id().value());
            tell(player, ChatFormatting.YELLOW, "Вы уже член деревни " + name + ". Работа: /aul village order.",
                    "You are already a member of " + name + ". Work: /aul village order.");
            return 0;
        }
        var refusal = refusal(player, here.session(), here.village(), here.roster());
        if (refusal.isPresent()) {
            player.sendSystemMessage(Component.literal(refusal.get()).withStyle(ChatFormatting.RED));
            return 0;
        }
        var admission = admission(here.chunk(), here.today());
        if (admission.needsApplication(id)) return apply(player, here, admission);
        admit(player, here.village(), here.chunk(), here.roster(), admission, here.today());
        return 1;
    }

    /**
     * Почему игрок не может вступить в деревню (текст на его языке): он член другой деревни, изгой или мест нет. Пусто —
     * может.
     */
    private static Optional<String> refusal(ServerPlayer player, ServerSession session, Village village, Membership.Roster roster) {
        var name = PlayerText.village(player, village.id());
        var previous = player.getAttached(PLAYER);
        if (previous != null && !previous.equals(village.id().value()) && stillMember(player, session, previous)) {
            var other = PlayerText.village(player, new VillageId(previous));
            return Optional.of(PlayerText.t(player, "Вы член деревни " + other + ": сначала выйдите из неё (/aul village leave).",
                    "You are a member of " + other + ": leave it first (/aul village leave)."));
        }
        if (Reputation.standing(VillageReputation.get(player, village.id())) == Reputation.Standing.OUTCAST) {
            return Optional.of(PlayerText.t(player, "Деревня " + name + " не принимает изгоев: сначала верните доверие.",
                    name + " does not accept outcasts: regain its trust first."));
        }
        if (roster.full()) {
            return Optional.of(PlayerText.t(player, "В деревне " + name + " уже " + Membership.MAX_MEMBERS + " членов-игроков.",
                    name + " already has " + Membership.MAX_MEMBERS + " player members."));
        }
        return Optional.empty();
    }

    /** Заявка вместо вступления (режим «по заявке» или недавнее исключение); мэр-игрок на сервере получает уведомление. */
    private static int apply(ServerPlayer player, Here here, Admission admission) {
        var id = player.getUUID();
        var name = PlayerText.village(player, here.village().id());
        if (admission.applicant(id).isPresent()) {
            write(here.chunk(), admission);
            tell(player, ChatFormatting.YELLOW, "Ваша заявка в деревню " + name + " уже подана и ждёт решения мэра.",
                    "Your application to " + name + " is already filed and awaits the mayor's decision.");
            return 0;
        }
        if (admission.full()) {
            tell(player, ChatFormatting.RED, "У деревни " + name + " уже " + Admission.MAX_APPLICANTS + " заявок: попробуйте позже.",
                    name + " already has " + Admission.MAX_APPLICANTS + " applications: try again later.");
            return 0;
        }
        var playerName = player.getName().getString();
        write(here.chunk(), admission.apply(id, playerName, here.today()));
        ModConstants.LOGGER.info("[AUL Colonies] Player {} applied to village {}", id, here.village().id().value());
        boolean excluded = admission.excluded(id) && admission.mode() == Admission.Mode.OPEN;
        tell(player, ChatFormatting.GREEN, (excluded ? "Вас недавно исключили из деревни " + name + ": вернуться можно только по заявке. "
                        : "Деревня " + name + " принимает по заявкам. ") + "Заявка подана; мэр примет или отклонит её (заявка действует "
                        + Admission.APPLICATION_DAYS + " дн.).",
                (excluded ? "You were recently expelled from " + name + ": you may only return by application. "
                        : name + " admits members by application. ") + "Application filed; the mayor will accept or reject it (it stays open for "
                        + Admission.APPLICATION_DAYS + " day(s)).");
        VillageElections.playerMayor(here.level(), here.village()).map(mayor -> here.level().getServer().getPlayerList().getPlayer(mayor))
                .ifPresent(mayor -> mayor.sendSystemMessage(Component.literal(PlayerText.t(mayor,
                        "Заявка в деревню " + PlayerText.village(mayor, here.village().id()) + " от " + playerName + ": /aul mayor members accept "
                                + playerName + " или reject " + playerName + ".",
                        "Application to " + PlayerText.village(mayor, here.village().id()) + " from " + playerName + ": /aul mayor members accept "
                                + playerName + " or reject " + playerName + ".")).withStyle(ChatFormatting.GOLD)));
        return 1;
    }

    /** Вступление: игрок в списке членов, его заявка и отметка исключения сняты, указатель у игрока поставлен. */
    private static void admit(ServerPlayer player, Village village, LevelChunk chunk, Membership.Roster roster, Admission admission, long today) {
        var id = player.getUUID();
        var name = PlayerText.village(player, village.id());
        write(chunk, roster.with(Membership.Member.joined(id, player.getName().getString(), today)));
        write(chunk, admission.admitted(id));
        if (chunk.getLevel() instanceof ServerLevel level) VillageTaxes.sync(level, village);
        player.setAttached(PLAYER, village.id().value());
        ModConstants.LOGGER.info("[AUL Colonies] Player {} joined village {}", id, village.id().value());
        tell(player, ChatFormatting.GREEN, "Вы вступили в деревню " + name + ". Работа для деревни: /aul village order; голос на выборах: /aul vote; "
                        + "кандидатура — через " + Membership.CANDIDATE_DAYS + " дн. членства: /aul candidate. Выход: /aul village leave.",
                "You joined " + name + ". Work for the village: /aul village order; vote in elections: /aul vote; stand after "
                        + Membership.CANDIDATE_DAYS + " day(s) of membership: /aul candidate. Leave: /aul village leave.");
    }

    // ---- Управление членами (G11): мэр-игрок и оператор ----

    /** Состояние приёма деревни для показа: список членов и правила приёма на сегодня. */
    public record Overview(Membership.Roster roster, Admission admission, long today) {}

    /** Список членов и правила приёма; пусто, если чанк центра не загружен. */
    public static Optional<Overview> overview(ServerLevel level, Village village) {
        var chunk = chunk(level, village);
        if (chunk == null) return Optional.empty();
        long today = level.getGameTime() / VillageGovernance.DAY_TICKS;
        return Optional.of(new Overview(chunk.getAttachedOrElse(TYPE, Membership.Roster.EMPTY), admission(chunk, today), today));
    }

    /** Итог действия над членом или заявкой. */
    public enum Outcome {
        /** Сделано. */
        DONE,
        /** Заявка принята, и игрок, бывший на сервере, сразу вступил. */
        ADMITTED,
        /** Чанк центра деревни не загружен. */
        UNLOADED,
        /** Нет такого игрока (или начало имени неоднозначно). */
        UNKNOWN,
        /** Исключить самого себя нельзя: для этого есть {@code leave}. */
        SELF
    }

    /** Итог: что вышло, имя игрока, был ли освобождён его заказ и оставил ли он должность мэра. */
    public record Change(Outcome outcome, String name, boolean released, boolean mayor) {
        static Change of(Outcome outcome) { return new Change(outcome, "", false, false); }
    }

    /** Режим вступления; пусто — чанк центра не загружен, иначе изменился ли режим. */
    public static Optional<Boolean> setMode(ServerLevel level, Village village, Admission.Mode mode, String actor) {
        var chunk = chunk(level, village);
        if (chunk == null) return Optional.empty();
        var admission = admission(chunk, level.getGameTime() / VillageGovernance.DAY_TICKS);
        write(chunk, admission.withMode(mode));
        if (admission.mode() == mode) return Optional.of(false);
        ModConstants.LOGGER.info("[AUL Colonies] {} set admission of village {} to {}", actor, village.id().value(), mode);
        return Optional.of(true);
    }

    /**
     * Принять заявку игрока {@code query} (имя или его однозначное начало). Если игрок на сервере и может вступить, он
     * вступает сразу; иначе заявка помечается принятой, и игрок вступит при следующем {@code /aul village join}.
     */
    public static Change accept(ServerSession session, ServerLevel level, Village village, String query, String actor) {
        var chunk = chunk(level, village);
        if (chunk == null) return Change.of(Outcome.UNLOADED);
        long today = level.getGameTime() / VillageGovernance.DAY_TICKS;
        var admission = admission(chunk, today);
        var applicant = Admission.byName(admission.applicants(), Admission.Applicant::name, query);
        if (applicant.isEmpty()) {
            write(chunk, admission);
            return Change.of(Outcome.UNKNOWN);
        }
        var id = applicant.get().id();
        var roster = chunk.getAttachedOrElse(TYPE, Membership.Roster.EMPTY);
        if (roster.contains(id)) {
            write(chunk, admission.admitted(id));
            return new Change(Outcome.ADMITTED, applicant.get().name(), false, false);
        }
        ModConstants.LOGGER.info("[AUL Colonies] {} accepted application of {} to village {}", actor, id, village.id().value());
        var online = level.getServer().getPlayerList().getPlayer(id);
        if (online != null && refusal(online, session, village, roster).isEmpty()) {
            admit(online, village, chunk, roster, admission, today);
            return new Change(Outcome.ADMITTED, applicant.get().name(), false, false);
        }
        write(chunk, admission.approve(id, today));
        if (online != null) tell(online, ChatFormatting.GREEN, "Мэр принял вашу заявку в деревню " + PlayerText.village(online, village.id())
                        + ": вступите командой /aul village join на её территории (в течение " + Admission.APPLICATION_DAYS + " дн.).",
                "The mayor accepted your application to " + PlayerText.village(online, village.id()) + ": join with /aul village join on its territory (within "
                        + Admission.APPLICATION_DAYS + " day(s)).");
        return new Change(Outcome.DONE, applicant.get().name(), false, false);
    }

    /** Отклонить заявку игрока {@code query}. */
    public static Change reject(ServerLevel level, Village village, String query, String actor) {
        var chunk = chunk(level, village);
        if (chunk == null) return Change.of(Outcome.UNLOADED);
        var admission = admission(chunk, level.getGameTime() / VillageGovernance.DAY_TICKS);
        var applicant = Admission.byName(admission.applicants(), Admission.Applicant::name, query);
        if (applicant.isEmpty()) {
            write(chunk, admission);
            return Change.of(Outcome.UNKNOWN);
        }
        write(chunk, admission.withoutApplicant(applicant.get().id()));
        ModConstants.LOGGER.info("[AUL Colonies] {} rejected application of {} to village {}", actor, applicant.get().id(), village.id().value());
        var online = level.getServer().getPlayerList().getPlayer(applicant.get().id());
        if (online != null) tell(online, ChatFormatting.YELLOW, "Ваша заявка в деревню " + PlayerText.village(online, village.id()) + " отклонена.",
                "Your application to " + PlayerText.village(online, village.id()) + " was rejected.");
        return new Change(Outcome.DONE, applicant.get().name(), false, false);
    }

    /**
     * Исключить члена {@code query}: как выход — членство и заказ снимаются, голос и кандидатура на выборах тоже, мэр-игрок
     * оставляет должность заместителю. Затем {@link Admission#EXCLUSION_DAYS} дней игрок вступает только по заявке.
     * {@code self} — кто исключает (самого себя нельзя).
     */
    public static Change exclude(ServerLevel level, Village village, String query, Optional<UUID> self, String actor) {
        var chunk = chunk(level, village);
        if (chunk == null) return Change.of(Outcome.UNLOADED);
        long today = level.getGameTime() / VillageGovernance.DAY_TICKS;
        var roster = chunk.getAttachedOrElse(TYPE, Membership.Roster.EMPTY);
        var member = Admission.byName(roster.members(), Membership.Member::name, query);
        if (member.isEmpty()) return Change.of(Outcome.UNKNOWN);
        if (self.filter(member.get().id()::equals).isPresent()) return new Change(Outcome.SELF, member.get().name(), false, false);
        return exclude(level, village, chunk, roster, member.get(), today, actor);
    }

    /** Исключить члена по UUID — за неуплату налога (P12); последствия те же, что у {@link #exclude}. */
    static Change expel(ServerLevel level, Village village, UUID player, String actor) {
        var chunk = chunk(level, village);
        if (chunk == null) return Change.of(Outcome.UNLOADED);
        var roster = chunk.getAttachedOrElse(TYPE, Membership.Roster.EMPTY);
        var member = roster.member(player);
        if (member.isEmpty()) return Change.of(Outcome.UNKNOWN);
        return exclude(level, village, chunk, roster, member.get(), level.getGameTime() / VillageGovernance.DAY_TICKS, actor);
    }

    private static Change exclude(ServerLevel level, Village village, LevelChunk chunk, Membership.Roster roster, Membership.Member target,
                                  long today, String actor) {
        var id = target.id();
        write(chunk, roster.without(id));
        VillageTaxes.sync(level, village);
        write(chunk, admission(chunk, today).exclude(id, target.name(), today));
        boolean mayor = VillageElections.resign(level, village, id, target.name());
        boolean released = target.claim().isPresent();
        ModConstants.LOGGER.info("[AUL Colonies] {} expelled player {} from village {}{}", actor, id, village.id().value(),
                mayor ? " (mayor office vacated)" : "");
        var online = level.getServer().getPlayerList().getPlayer(id);
        if (online != null) {
            if (village.id().value().equals(online.getAttached(PLAYER))) online.removeAttached(PLAYER);
            tell(online, ChatFormatting.RED, "Вас исключили из деревни " + PlayerText.village(online, village.id()) + (released ? "; ваш заказ освобождён" : "")
                            + "; голос и кандидатура на выборах сняты. Ближайшие " + Admission.EXCLUSION_DAYS
                            + " дн. вернуться можно только по заявке.",
                    "You were expelled from " + PlayerText.village(online, village.id()) + (released ? "; your order is released" : "")
                            + "; your vote and candidacy are withdrawn. For the next " + Admission.EXCLUSION_DAYS + " day(s) you may return only by application.");
        }
        return new Change(Outcome.DONE, target.name(), released, mayor);
    }

    /**
     * Прежняя деревня из указателя ещё держит игрока: она активна и либо её чанк центра не загружен (проверить нельзя —
     * считаем членом), либо список на нём содержит игрока. Иначе указатель устарел и снимается.
     */
    private static boolean stillMember(ServerPlayer player, ServerSession session, UUID village) {
        var found = session.villages().find(new VillageId(village)).filter(value -> value.state() == VillageState.ACTIVE);
        if (found.isPresent()) {
            var level = level(player, found.get());
            var roster = level == null ? Optional.<Membership.Roster>empty() : read(level, found.get());
            if (roster.isEmpty() || roster.get().contains(player.getUUID())) return true;
        }
        player.removeAttached(PLAYER);
        return false;
    }

    private static ServerLevel level(ServerPlayer player, Village village) {
        return player.level().getServer().getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(village.center().dimension())));
    }

    /**
     * {@code /aul village leave}: выйти из своей деревни. Работает везде, где загружен чанк её центра; заявка на заказ
     * освобождается, голос и кандидатура на ближайших выборах снимаются, а мэр-игрок оставляет должность заместителю.
     */
    public static int leave(ServerPlayer player, ModBootstrap bootstrap) {
        var session = session(player, bootstrap);
        if (session == null) return 0;
        var id = player.getUUID();
        var pointer = Optional.ofNullable(player.getAttached(PLAYER));
        Optional<Village> village = pointer.flatMap(value -> session.villages().find(new VillageId(value)));
        if (village.isEmpty() && player.level() instanceof ServerLevel standing) {
            // Указателя нет или он ведёт в исчезнувшую деревню: выйти из деревни под ногами, если игрок в её списке.
            village = session.villages().findContaining(new VillageLocation(standing.dimension().identifier().toString(),
                    player.getBlockX(), player.getBlockY(), player.getBlockZ())).filter(value -> member(standing, value, id));
        }
        if (village.isEmpty()) {
            player.removeAttached(PLAYER);
            tell(player, pointer.isPresent() ? ChatFormatting.YELLOW : ChatFormatting.RED,
                    pointer.isPresent() ? "Вашей деревни больше нет: вы свободны." : "Вы не состоите ни в одной деревне.",
                    pointer.isPresent() ? "Your village no longer exists: you are free." : "You are not a member of any village.");
            return pointer.isPresent() ? 1 : 0;
        }
        var level = level(player, village.get());
        var chunk = level == null ? null : chunk(level, village.get());
        var name = PlayerText.village(player, village.get().id());
        if (chunk == null) {
            var center = village.get().center();
            tell(player, ChatFormatting.RED, "Деревня " + name + " не загружена: подойдите к ней, чтобы выйти (центр " + center.x() + " " + center.y() + " " + center.z() + ").",
                    name + " is not loaded: go there to leave (center " + center.x() + " " + center.y() + " " + center.z() + ").");
            return 0;
        }
        var roster = chunk.getAttachedOrElse(TYPE, Membership.Roster.EMPTY);
        var member = roster.member(id);
        if (member.isPresent()) {
            write(chunk, roster.without(id));
            VillageTaxes.sync(level, village.get());
        }
        player.removeAttached(PLAYER);
        boolean mayor = VillageElections.resign(level, village.get(), id, player.getName().getString());
        ModConstants.LOGGER.info("[AUL Colonies] Player {} left village {}{}", id, village.get().id().value(), mayor ? " (mayor office vacated)" : "");
        var released = member.flatMap(Membership.Member::claim).isPresent();
        tell(player, ChatFormatting.YELLOW, "Вы вышли из деревни " + name + (released ? "; ваш заказ освобождён" : "")
                        + "; голос и кандидатура на выборах сняты" + (mayor ? "; должность мэра перешла к заместителю" : "") + ".",
                "You left " + name + (released ? "; your order is released" : "") + "; your vote and candidacy are withdrawn"
                        + (mayor ? "; the mayor's office passed to the deputy" : "") + ".");
        return 1;
    }

    /** {@code /aul village order [take|deliver|drop]}: заказ работы члена деревни. */
    public static int order(ServerPlayer player, ModBootstrap bootstrap, OrderAction action) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var id = player.getUUID();
        var name = PlayerText.village(player, here.village().id());
        var roster = here.roster().expire(here.today());
        var member = roster.member(id).orElse(null);
        if (member == null) {
            if (roster != here.roster()) write(here.chunk(), roster);
            tell(player, ChatFormatting.RED, "Заказы деревни " + name + " берут её члены: вступите командой /aul village join.",
                    "Orders of " + name + " are for its members: join with /aul village join.");
            return 0;
        }
        if (!member.name().equals(player.getName().getString())) member = member.withName(player.getName().getString());
        var board = here.session().citizens().orders();
        var orders = board.orders(here.village().id());
        boolean managed = board.managed(here.village().id());
        var claim = member.claim();
        if (claim.isPresent() && managed && Membership.current(claim.get(), orders).isEmpty()) {
            tell(player, ChatFormatting.YELLOW, "Заказ «" + text(player, claim.get().item()) + "» больше не нужен деревне: заявка закрыта (сдано "
                            + claim.get().delivered() + " из " + claim.get().count() + ").",
                    "The order for \"" + text(player, claim.get().item()) + "\" is no longer needed: your claim is closed (delivered "
                            + claim.get().delivered() + " of " + claim.get().count() + ").");
            member = member.withClaim(Optional.empty());
            claim = Optional.empty();
        }
        roster = roster.with(member);
        if (!roster.equals(here.roster())) write(here.chunk(), roster);
        var context = new Here(here.session(), here.level(), here.village(), here.chunk(), roster, here.today());
        return switch (action) {
            case STATUS -> status(player, context, member, orders, managed);
            case TAKE -> take(player, context, member, orders, managed);
            case DROP -> drop(player, context, member);
            case DELIVER -> deliver(player, context, member, orders, managed);
        };
    }

    private static int status(ServerPlayer player, Here here, Membership.Member member, java.util.List<WorkOrder> orders, boolean managed) {
        boolean ru = PlayerText.russian(player);
        var name = PlayerText.village(player, here.village().id());
        player.sendSystemMessage(Component.literal(name + (ru ? ": вы член деревни " + member.days(here.today()) + " дн.; вклад — сдано "
                + member.delivered() + ", выполнено заказов " + member.completed() + "; репутация "
                + VillageReputation.describe(player, here.village().id()) + "." : ": member for " + member.days(here.today())
                + " day(s); contribution — delivered " + member.delivered() + ", orders completed " + member.completed() + "; reputation "
                + VillageReputation.describe(player, here.village().id()) + "."))
                .withStyle(ChatFormatting.GOLD));
        // P12: налог члена — ставка, долг и срок, счёт.
        VillageTaxes.status(here.level(), here.village(), member.id()).ifPresent(tax -> player.sendSystemMessage(Component.literal(
                VillageTaxes.describe(tax, ru)).withStyle(tax.due().arrears() > 0 ? ChatFormatting.RED : ChatFormatting.GRAY)));
        if (member.claim().isPresent()) {
            showClaim(player, here, member.claim().get(), orders);
            return 1;
        }
        var offer = Membership.offer(orders, here.roster().claimed(here.today(), member.id()));
        if (offer.isEmpty()) {
            tell(player, ChatFormatting.GRAY, managed ? "Сейчас свободных заказов нет: деревне всего хватает или заказы взяли другие игроки."
                            : "План деревни ещё не готов: загляните позже.",
                    managed ? "No free orders right now: the village has enough, or other players took them." : "The village plan is not ready yet: check back later.");
            return 1;
        }
        var order = offer.get();
        player.sendSystemMessage(Component.literal(ru ? "Нужно деревне: " : "The village needs: ").append(item(player, order.item().key()))
                .append(" ×" + Math.min(order.count(), Membership.MAX_CLAIM) + " (" + order.reason() + ")")
                .append(ru ? ". Взять заказ: /aul village order take." : ". Take the order: /aul village order take.").withStyle(ChatFormatting.YELLOW));
        return 1;
    }

    private static void showClaim(ServerPlayer player, Here here, Membership.Claim claim, java.util.List<WorkOrder> orders) {
        boolean ru = PlayerText.russian(player);
        var reason = Membership.current(claim, orders).map(order -> " (" + order.reason() + ")").orElse("");
        long left = Math.max(0, Membership.CLAIM_DAYS - (here.today() - claim.day()));
        player.sendSystemMessage(Component.literal(ru ? "Ваш заказ: " : "Your order: ").append(item(player, claim.item()))
                .append(" ×" + claim.remaining() + reason + (ru ? " — сдано " + claim.delivered() + " из " + claim.count()
                        + ". Сдать: /aul village order deliver у склада деревни; отказаться: /aul village order drop. Без сдачи заказ освободится через "
                        + left + " дн." : " — delivered " + claim.delivered() + " of " + claim.count()
                        + ". Deliver: /aul village order deliver next to the village storage; give up: /aul village order drop. Without deliveries it is released in "
                        + left + " day(s).")).withStyle(ChatFormatting.YELLOW));
    }

    private static int take(ServerPlayer player, Here here, Membership.Member member, java.util.List<WorkOrder> orders, boolean managed) {
        if (member.claim().isPresent()) {
            tell(player, ChatFormatting.YELLOW, "У вас уже есть заказ.", "You already have an order.");
            showClaim(player, here, member.claim().get(), orders);
            return 0;
        }
        var offer = Membership.offer(orders, here.roster().claimed(here.today(), member.id()));
        if (offer.isEmpty()) {
            tell(player, ChatFormatting.GRAY, managed ? "Свободных заказов нет." : "План деревни ещё не готов: загляните позже.",
                    managed ? "No free orders." : "The village plan is not ready yet: check back later.");
            return 0;
        }
        var claim = Membership.claim(offer.get(), here.today());
        write(here.chunk(), here.roster().with(member.withClaim(Optional.of(claim))));
        ModConstants.LOGGER.info("[AUL Colonies] Player {} took order {} ({} x{}) in village {}", member.id(), claim.order(), claim.item(),
                claim.count(), here.village().id().value());
        tell(player, ChatFormatting.GREEN, "Заказ взят: никто из игроков не возьмёт его, пока он ваш.", "Order taken: no other player can take it while it is yours.");
        showClaim(player, here, claim, orders);
        return 1;
    }

    private static int drop(ServerPlayer player, Here here, Membership.Member member) {
        if (member.claim().isEmpty()) {
            tell(player, ChatFormatting.GRAY, "У вас нет заказа.", "You have no order.");
            return 0;
        }
        write(here.chunk(), here.roster().with(member.withClaim(Optional.empty())));
        tell(player, ChatFormatting.YELLOW, "Заказ освобождён: его может взять другой игрок.", "Order released: another player can take it.");
        return 1;
    }

    /**
     * Сдача по заказу: подходящие простые стопки (без имени, чар и износа) из основного инвентаря переносятся в ближайшие
     * сундуки склада деревни не дальше {@link #DELIVERY_RANGE} блоков. Принимается не больше остатка заявки и текущей нужды.
     */
    private static int deliver(ServerPlayer player, Here here, Membership.Member member, java.util.List<WorkOrder> orders, boolean managed) {
        if (member.claim().isEmpty()) {
            tell(player, ChatFormatting.GRAY, "У вас нет заказа: /aul village order take.", "You have no order: /aul village order take.");
            return 0;
        }
        var claim = member.claim().get();
        var order = Membership.current(claim, orders);
        if (!managed || order.isEmpty()) {
            tell(player, ChatFormatting.YELLOW, "План деревни ещё не готов: сдать можно чуть позже.", "The village plan is not ready yet: deliver a bit later.");
            return 0;
        }
        var warehouses = here.session().warehouses();
        if (!warehouses.writable()) {
            tell(player, ChatFormatting.RED, "Склады деревни недоступны (защитный режим сохранений).", "Village storage is unavailable (protected save mode).");
            return 0;
        }
        var spec = ItemSpec.parse(claim.item());
        var inventory = player.getInventory();
        long available = 0;
        for (int slot = 0; slot < Inventory.INVENTORY_SIZE; slot++) {
            if (eligible(inventory.getItem(slot), spec)) available += inventory.getItem(slot).getCount();
        }
        long allowed = Membership.accept(claim, order.get().count(), available);
        if (allowed <= 0) {
            player.sendSystemMessage(Component.literal(PlayerText.t(player, "Для сдачи нет подходящих предметов: ", "Nothing to deliver: "))
                    .append(item(player, claim.item())).append(PlayerText.t(player,
                            " (простые стопки в инвентаре, без имени, чар и износа).", " (plain stacks in your inventory, no names, enchantments or wear)."))
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        var moved = new TreeMap<String, Long>();
        long total = 0;
        var skip = new HashSet<BlockPos>();
        for (int attempt = 0; attempt < DELIVERY_CHESTS && total < allowed; attempt++) {
            var target = WarehouseDelivery.nearestFree(here.level(), player.blockPosition(), here.village(), warehouses, skip);
            if (target == null || target.distSqr(player.blockPosition()) > (double) DELIVERY_RANGE * DELIVERY_RANGE) break;
            skip.add(target);
            var container = WarehouseDelivery.container(here.level(), target, here.village(), warehouses);
            if (container == null) continue;
            long before = total;
            for (int slot = 0; slot < Inventory.INVENTORY_SIZE && total < allowed; slot++) {
                var stack = inventory.getItem(slot);
                if (!eligible(stack, spec)) continue;
                var itemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                int count = stack.getCount();
                var part = stack.split((int) Math.min(count, allowed - total));
                int offered = part.getCount();
                var rest = HopperBlockEntity.addItem(null, container, part, null);
                if (!rest.isEmpty()) {
                    if (stack.isEmpty()) inventory.setItem(slot, rest);
                    else stack.grow(rest.getCount());
                }
                long put = offered - rest.getCount();
                if (put > 0) {
                    moved.merge(itemId, put, Long::sum);
                    total += put;
                }
            }
            if (total > before) container.setChanged();
        }
        if (total <= 0) {
            tell(player, ChatFormatting.RED, "Подойдите к складу деревни со свободным местом (не дальше " + DELIVERY_RANGE + " блоков от сундука).",
                    "Stand next to village storage with free space (within " + DELIVERY_RANGE + " blocks of a chest).");
            return 0;
        }
        inventory.setChanged();
        long gameTime = here.level().getGameTime();
        moved.forEach((itemId, count) -> warehouses.statistics().record(EconomyStatistics.Flow.DELIVERED, here.village().id(), gameTime,
                STATISTICS_SOURCE, itemId, count));
        var credited = member.credit(total, here.today());
        write(here.chunk(), here.roster().with(credited));
        boolean done = credited.claim().isEmpty();
        // P12: сданное закрывает долг по налогу по цене покупки прилавка.
        int tax = VillageTaxes.credit(here.level(), here.village(), member.id(), moved);
        ModConstants.LOGGER.info("[AUL Colonies] Player {} delivered {} for order {} in village {}{}", member.id(), total, claim.order(),
                here.village().id().value(), done ? " (completed)" : "");
        player.sendSystemMessage(Component.literal(PlayerText.t(player, "Сдано на склад: ", "Delivered to storage: ")).append(item(player, claim.item()))
                .append(" ×" + total + (done ? PlayerText.t(player, ". Заказ выполнен — спасибо!", ". Order completed — thank you!")
                        : PlayerText.t(player, ". Осталось " + (claim.remaining() - total) + ".", ". " + (claim.remaining() - total) + " to go."))
                        + (tax > 0 ? PlayerText.t(player, " В счёт налога: " + tax + " изум.", " Counted towards your tax: " + tax + " emerald(s).") : ""))
                .withStyle(done ? ChatFormatting.GOLD : ChatFormatting.GREEN));
        // G8: репутация соразмерно стоимости сданного (нарастающим итогом по заявке) и бонус за выполненный заказ.
        int stack = moved.keySet().stream().mapToInt(VillageMarket::maxStack).max().orElse(64);
        int earned = Reputation.contribution(claim.delivered(), total, stack) + (done ? Reputation.ORDER_DONE : 0);
        VillageReputation.add(player, here.level(), here.village(), earned, done ? PlayerText.t(player, "заказ выполнен", "order completed")
                : PlayerText.t(player, "сдача по заказу", "order delivery"));
        return 1;
    }

    /** Простая стопка нужного предмета: без имени, чар, износа и других изменений компонентов. */
    private static boolean eligible(ItemStack stack, ItemSpec spec) {
        return !stack.isEmpty() && stack.getComponentsPatch().isEmpty()
                && spec.matches(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), VillageEconomy.CATALOG);
    }

    /** Название предмета заказа: точный предмет переводит клиент; тег и категория — текстом. */
    private static MutableComponent item(ServerPlayer player, String key) {
        var spec = ItemSpec.parse(key);
        return switch (spec.kind()) {
            case ITEM -> VillageBoard.item(spec.id(), PlayerText.russian(player)).copy();
            case TAG, CATEGORY -> Component.literal(text(player, key));
        };
    }

    private static String text(ServerPlayer player, String key) {
        var spec = ItemSpec.parse(key);
        return switch (spec.kind()) {
            case ITEM -> VillageBoard.item(spec.id(), PlayerText.russian(player)).getString();
            case TAG -> "#" + spec.id();
            case CATEGORY -> ItemSpec.FOOD.equals(spec.id()) ? PlayerText.t(player, "еда", "food") : PlayerText.t(player, "брёвна", "logs");
        };
    }

    private static void tell(ServerPlayer player, ChatFormatting color, String ru, String en) {
        player.sendSystemMessage(Component.literal(PlayerText.t(player, ru, en)).withStyle(color));
    }
}
