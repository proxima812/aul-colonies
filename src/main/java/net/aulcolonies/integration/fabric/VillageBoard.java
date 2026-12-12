package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageNames;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Сводка поселения для любого игрока (P1): Shift+ПКМ по колоколу на территории зарегистрированного поселения вместо звона.
 * Только чтение памяти сессии — плана развития, плана запросов, мэра и строек; мир не меняется, чанки не загружаются.
 */
public final class VillageBoard {
    /** Предметов «нужно от игрока» в сводке не больше этого числа, остальное — счётчиком. */
    public static final int MAX_PLAYER_ITEMS = 5;
    /** Нужное от игрока: по убыванию количества, затем по ключу — порядок не зависит от карты плана. */
    static final Comparator<Map.Entry<String, Long>> WANTED_ORDER =
            Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey());

    private VillageBoard() {}

    /** Подключает обработчик; вызывается один раз в onInitialize. */
    public static void register(ModBootstrap bootstrap) {
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (world.isClientSide() || hand != InteractionHand.MAIN_HAND || !player.isShiftKeyDown() || player.isSpectator()) {
                return InteractionResult.PASS;
            }
            if (!(world instanceof ServerLevel level) || !(player instanceof ServerPlayer viewer)) return InteractionResult.PASS;
            if (!bootstrap.config().general().enabled()) return InteractionResult.PASS;
            var pos = hit.getBlockPos();
            if (!level.getBlockState(pos).is(Blocks.BELL)) return InteractionResult.PASS;
            var session = bootstrap.session(level.getServer());
            if (session.isEmpty()) return InteractionResult.PASS;
            var point = new VillageLocation(level.dimension().identifier().toString(), pos.getX(), pos.getY(), pos.getZ());
            var village = session.get().villages().findContaining(point);
            if (village.isEmpty()) return InteractionResult.PASS;
            for (var line : lines(level, bootstrap, session.get(), village.get(), viewer)) viewer.sendSystemMessage(line);
            viewer.sendSystemMessage(Component.literal(PlayerText.t(viewer, "Ваша репутация: ", "Your reputation: ")
                    + VillageReputation.describe(viewer, village.get().id()))
                    .withStyle(ChatFormatting.AQUA));
            // P12: члену деревни — налог, долг и срок.
            if (VillageMembers.member(level, village.get(), viewer.getUUID())) {
                VillageTaxes.status(level, village.get(), viewer.getUUID()).ifPresent(tax -> viewer.sendSystemMessage(Component.literal(
                        VillageTaxes.describe(tax, PlayerText.russian(viewer))).withStyle(tax.due().arrears() > 0 ? ChatFormatting.RED : ChatFormatting.AQUA)));
            }
            return InteractionResult.SUCCESS;
        });
    }

    public static List<Component> lines(ServerLevel level, ModBootstrap bootstrap, ServerSession session, Village village, ServerPlayer viewer) {
        var lines = new ArrayList<Component>();
        var id = village.id();
        boolean ru = PlayerText.russian(viewer);
        lines.add(Component.literal(PlayerText.village(viewer, id)).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));

        var plan = bootstrap.development(level.getServer()).flatMap(development -> development.plan(id));
        var requests = bootstrap.economy(level.getServer()).flatMap(economy -> economy.requests().plan(id));
        int residents = -1;
        if (plan.isPresent() && plan.get().input().territoryLoaded()) {
            var input = plan.get().input();
            residents = input.residents();
            lines.add(Component.literal(ru ? "Жителей " + input.residents() + ", кроватей " + input.beds() + ", свободных " + Math.max(0, input.freeBeds())
                    : "Residents " + input.residents() + ", beds " + input.beds() + ", free " + Math.max(0, input.freeBeds())));
        } else if (requests.isPresent()) {
            residents = requests.get().population();
            lines.add(Component.literal((ru ? "Жителей " : "Residents ") + requests.get().population()));
        } else {
            lines.add(Component.literal(ru ? "Жителей пока не пересчитывали" : "Residents not counted yet"));
        }
        if (residents >= 0) {
            int buildings = BuildingMarkers.of(level, village).size();
            var tier = net.aulcolonies.village.VillageTier.of(residents, buildings);
            lines.add(Component.literal((ru ? "Уровень: " : "Tier: ") + tier.label(ru) + " (" + net.aulcolonies.village.VillageTier.progress(residents, buildings, ru) + ")")
                    .withStyle(ChatFormatting.GOLD));
        }
        // G12: город и его участки (у деревни строки нет — поведение прежнее).
        VillageDistricts.census(level, village).ifPresent(census -> {
            var line = new StringBuilder(ru ? "Город, участков " + census.data().districts().size() + ": "
                    : "City, " + census.data().districts().size() + " districts: ");
            for (var district : census.data().districts()) {
                if (district.index() > 1) line.append(", ");
                line.append("№").append(district.index()).append(" — ").append(census.adults()[district.index() - 1])
                        .append(ru ? " взр." : " adults");
            }
            lines.add(Component.literal(line.toString()).withStyle(ChatFormatting.GOLD));
        });
        // Летопись: что жители сдали на склад за прошлый игровой день. В первый день мира вчерашнего дня нет.
        if (session.warehouses().writable()) chronicle(session.warehouses().statistics(), id, level.getGameTime(), ru).ifPresent(lines::add);

        var site = session.citizens().constructions().status(level, id);
        if (site.isPresent()) {
            var status = site.get();
            String progress = status.total() > 0 && status.completed() >= 0 ? " — " + (100 * status.completed() / status.total()) + "%" : "";
            String pause = ru && status.state() == ConstructionSites.State.PAUSED && !status.reason().isEmpty() ? ", пауза: " + status.reason()
                    : status.state() == ConstructionSites.State.PAUSED ? ", paused" : "";
            lines.add(Component.literal((ru ? "Стройка: " : "Construction: ") + building(status.blueprint(), ru) + progress + pause));
        } else {
            lines.add(Component.literal(ru ? "Стройки сейчас нет" : "No construction now"));
        }
        // Дороги к соседним деревням (этап 7.2): текущая с процентом готовых клеток и достроенные по меткам.
        var roads = session.citizens().constructions().roads();
        roads.status(id).ifPresent(road -> {
            String state = switch (road.state()) {
                case SEARCHING -> road.repair() ? (ru ? "ищется путь для проверки" : "finding a route to check") : ru ? "ищется путь" : "finding a route";
                case BUILDING -> (road.repair() ? (ru ? "ремонт " : "repair ") : "") + road.percent() + "%"
                        + (ru && !road.reason().isEmpty() ? ", пауза: " + road.reason() : "");
                case NO_PATH -> ru ? "путь не найден: " + road.reason() : "no route found";
            };
            lines.add(Component.literal((ru ? "Дорога к " : "Road to ") + PlayerText.village(viewer, road.target()) + " — " + state));
        });
        for (var target : roads.done(level, village)) {
            lines.add(Component.literal((ru ? "Дорога к " : "Road to ") + PlayerText.village(viewer, target) + (ru ? " — готова" : " — done"))
                    .withStyle(ChatFormatting.GRAY));
        }

        // J4: карта разведчика — сколько осмотрено и лучшее место для нового поселения (пустая карта строки не даёт).
        VillageSurvey.read(level, village).filter(map -> !map.isEmpty()).ifPresent(map -> {
            var best = VillageSurvey.best(level, village, session.villages().villages());
            String place = best.map(spot -> (ru ? "лучшее место для нового поселения — " : "best site for a new settlement: ")
                    + spot.x() + ", " + spot.z()).orElse(ru ? "места для нового поселения пока нет" : "no site for a new settlement yet");
            lines.add(Component.literal((ru ? "Разведка: осмотрено участков " : "Scouting: chunks surveyed ") + map.size() + "; " + place)
                    .withStyle(ChatFormatting.GRAY));
        });

        var mayor = bootstrap.economy(level.getServer()).flatMap(economy -> economy.governance().report(id));
        if (mayor.isPresent()) {
            var reasons = mayor.get().decision().reasons();
            var acting = PlayerText.citizen(viewer, citizenName(level, mayor.get().mayor()));
            // Свежее состояние выборов: день присутствия мэра-игрока (G10) обновляется чаще, чем решение дня.
            var term = VillageElections.read(level, village).or(() -> mayor.get().term());
            var player = term.flatMap(VillageElections.Data::mayor);
            long absent = term.map(data -> VillageElections.acting(level.getServer(), data, level.getGameTime() / VillageGovernance.DAY_TICKS)).orElse(0L);
            // G13: в городе главная строка — мэр участка с колоколом, он принимает решения дня за весь город.
            var bell = mayor.get().districts().stream().filter(entry -> entry.seat().bell()).findFirst();
            String title = bell.map(entry -> ru ? "Мэр участка №" + entry.seat().district() + " (колокол): " : "Mayor of district #" + entry.seat().district() + " (bell): ")
                    .orElse(ru ? "Мэр: " : "Mayor: ");
            if (player.isPresent() && absent > 0) {
                // G10: мэра-игрока нет дольше 3 дней — NPC-заместитель действует как и. о.
                lines.add(Component.literal(title + player.get().name() + (ru ? " (игрок, нет " + absent + " дн.); и. о. мэра — "
                        : " (player, away " + absent + " days); acting mayor: ") + acting + (reasons.isEmpty() || !ru ? "" : " — " + reasons.getFirst()))
                        .withStyle(ChatFormatting.YELLOW));
            } else if (player.isPresent()) {
                // Мэр-игрок (G3): за него решает NPC-заместитель.
                lines.add(Component.literal(title + player.get().name() + (ru ? " (игрок); за мэра решает " : " (player); acting: ") + acting
                        + (reasons.isEmpty() || !ru ? "" : " — " + reasons.getFirst())));
            } else {
                lines.add(Component.literal(title + acting + (reasons.isEmpty() || !ru ? "" : " — " + reasons.getFirst())));
            }
            if (term.isPresent()) {
                long days = term.get().electionDay() - mayor.get().day();
                boolean voting = term.get().votingOpen(mayor.get().day());
                boolean early = term.get().pendingRecall().isPresent();
                lines.add(Component.literal(voting ? (early ? (ru ? "Мэр отозван, идёт голосование на досрочных выборах: /aul vote"
                        : "The mayor is recalled, early election vote is open: /aul vote")
                        : (ru ? "Идёт голосование за мэра: /aul vote" : "Mayor vote is open: /aul vote"))
                        : ru ? (early ? "Досрочные выборы мэра " : "Выборы мэра ") + (days <= 0 ? "на рассвете" : "через " + days + " дн.") + " (/aul candidate — баллотироваться)"
                        : (early ? "Early mayor election " : "Mayor election ") + (days <= 0 ? "at dawn" : "in " + days + " days") + " (/aul candidate to stand)")
                        .withStyle(voting ? ChatFormatting.GOLD : ChatFormatting.GRAY));
            }
            districtMayors(viewer, level, village, mayor.get(), ru).ifPresent(lines::add);
        }
        // G16: фракция поселения и её цвет.
        lines.add(VillageFactions.summary(viewer, level.getServer(), village));
        // G17: союзы, напряжённость и вражда фракции.
        VillageDiplomacy.summary(viewer, level.getServer(), village).ifPresent(lines::add);
        // G15: государство, раис и открытые перевозки раиса.
        lines.addAll(VillageStates.summary(viewer, level.getServer(), village, level.getGameTime() / VillageGovernance.DAY_TICKS));

        if (requests.isEmpty()) {
            lines.add(Component.literal(ru ? "Нужды ещё не посчитаны" : "Needs not calculated yet").withStyle(ChatFormatting.GRAY));
        } else if (requests.get().plan().player().isEmpty()) {
            lines.add(Component.literal(ru ? "От игрока ничего не нужно: деревня справляется сама" : "The village needs nothing from players")
                    .withStyle(ChatFormatting.GREEN));
        } else {
            var wanted = requests.get().plan().player().entrySet().stream().sorted(WANTED_ORDER).toList();
            MutableComponent line = Component.literal(ru ? "Деревне нужно: " : "The village needs: ").withStyle(ChatFormatting.YELLOW);
            for (int index = 0; index < Math.min(MAX_PLAYER_ITEMS, wanted.size()); index++) {
                if (index > 0) line.append(", ");
                line.append(item(wanted.get(index).getKey(), ru)).append(" ×" + wanted.get(index).getValue());
            }
            if (wanted.size() > MAX_PLAYER_ITEMS) line.append((ru ? " и ещё " : " and ") + (wanted.size() - MAX_PLAYER_ITEMS) + (ru ? "" : " more"));
            lines.add(line);
            lines.add(Component.literal(ru ? "Продайте это деревне: Shift+ПКМ пустой рукой по сундуку склада"
                    : "Sell it to the village: sneak + right-click a warehouse chest with an empty hand").withStyle(ChatFormatting.GRAY));
        }
        return lines;
    }

    /**
     * Летопись сводки: три предмета, больше всего сданных на склад за прошлый игровой день. В первый день мира вчерашнего дня
     * нет, и пустой день строки не даёт.
     */
    public static java.util.Optional<Component> chronicle(net.aulcolonies.economy.EconomyStatistics statistics, VillageId id, long gameTime, boolean ru) {
        if (gameTime < net.aulcolonies.economy.EconomyStatistics.TICKS_PER_DAY) return java.util.Optional.empty();
        var yesterday = statistics.summary(id, gameTime - net.aulcolonies.economy.EconomyStatistics.TICKS_PER_DAY, 1);
        var top = yesterday.items().stream().filter(line -> line.delivered() > 0)
                .sorted(java.util.Comparator.comparingLong(net.aulcolonies.economy.EconomyStatistics.Line::delivered).reversed()).limit(3).toList();
        if (top.isEmpty()) return java.util.Optional.empty();
        MutableComponent chronicle = Component.literal(ru ? "Вчера добыто: " : "Gathered yesterday: ").withStyle(ChatFormatting.GRAY);
        for (int index = 0; index < top.size(); index++) {
            if (index > 0) chronicle.append(", ");
            chronicle.append(item(top.get(index).item(), ru)).append(" ×" + top.get(index).delivered());
        }
        return java.util.Optional.of(chronicle);
    }

    /**
     * Мэры участков города (G13): «Мэры участков: №1 — Имя, №2 — Игрок (игрок), …», с пометкой открытого голосования или
     * досрочных выборов в участке; у деревни строки нет.
     */
    private static Optional<Component> districtMayors(ServerPlayer viewer, ServerLevel level, Village village, VillageGovernance.Report report, boolean ru) {
        if (report.districts().isEmpty()) return Optional.empty();
        long today = level.getGameTime() / VillageGovernance.DAY_TICKS;
        var line = new StringBuilder(ru ? "Мэры участков: " : "District mayors: ");
        boolean voting = false;
        for (var entry : report.districts()) {
            if (entry != report.districts().getFirst()) line.append(", ");
            line.append("№").append(entry.seat().district()).append(" — ");
            var data = VillageElections.read(level, village, entry.seat());
            var player = data.flatMap(VillageElections.Data::mayor);
            if (player.isPresent()) {
                long absent = VillageElections.acting(level.getServer(), data.get(), today);
                line.append(player.get().name()).append(absent > 0 ? (ru ? " (игрок, нет " + absent + " дн.)" : " (player, away " + absent + " days)")
                        : ru ? " (игрок)" : " (player)");
            } else {
                line.append(entry.mayor().map(id -> PlayerText.citizen(viewer, citizenName(level, id))).orElse(ru ? "нет" : "none"));
            }
            if (data.filter(value -> value.votingOpen(today)).isPresent()) {
                voting = true;
                line.append(ru ? " (голосование)" : " (voting)");
            } else if (data.flatMap(VillageElections.Data::pendingRecall).isPresent()) {
                line.append(ru ? " (отозван)" : " (recalled)");
            }
        }
        return Optional.of(Component.literal(line.toString()).withStyle(voting ? ChatFormatting.GOLD : ChatFormatting.WHITE));
    }

    /** Имя из бирки, если житель загружен и назван игроком; иначе имя из UUID. */
    static String citizenName(ServerLevel level, UUID id) {
        var entity = level.getEntity(id);
        if (entity != null && entity.hasCustomName()) return entity.getCustomName().getString();
        return VillageNames.citizen(id);
    }

    /** Ключ запроса: предмет — переводимое ванильное имя, тег и категория — словами. */
    static Component item(String key) { return item(key, true); }

    static Component item(String key, boolean ru) {
        if (key.equals("@food")) return Component.literal(ru ? "еда" : "food");
        if (key.equals("#minecraft:logs")) return Component.literal(ru ? "брёвна" : "logs");
        if (key.startsWith("@") || key.startsWith("#")) return Component.literal(key);
        var parsed = Identifier.tryParse(key);
        if (parsed == null) return Component.literal(key);
        return BuiltInRegistries.ITEM.getOptional(parsed).map(item -> new ItemStack(item).getHoverName()).orElse(Component.literal(key));
    }

    /** ID чертежа (с вариантом подстановки породы) → слово для игрока. */
    static String building(String blueprint) { return building(blueprint, true); }

    static String building(String blueprint, boolean ru) {
        String path = blueprint.substring(blueprint.indexOf(':') + 1);
        int variant = path.indexOf('.');
        if (variant >= 0) path = path.substring(0, variant);
        if (!ru) return path.equals("timber_warehouse") ? "small warehouse" : path.replace('_', ' ');
        return switch (path) {
            case "small_cottage" -> "дом";
            case "family_house" -> "большой дом";
            case "stone_cottage" -> "каменный дом";
            case "long_house" -> "длинный дом";
            case "small_workshop" -> "мастерская";
            case "small_warehouse", "timber_warehouse" -> "малый склад";
            case "town_hall" -> "ратуша";
            case "stable" -> "конюшня";
            case "sawmill" -> "лесопилка";
            default -> path;
        };
    }

}
