package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Работа боевой роли (M3) — стратегический слой боя, общий для всех боевых ролей; способ боя задаёт {@link CombatStyle}.
 * Работа выбирает цель и кладёт её в память мозга {@code ATTACK_TARGET}, а подход и удары каждый тик мозга ведёт
 * {@link CombatBehavior}: работы жителей обновляются по бюджету ({@code citizens.maxUpdatesPerTick}) и для боя слишком
 * редки.
 *
 * <p>Порядок решений за обновление:
 * <ol>
 *   <li>Без оружия — днём за лучшим доступным оружием роли на склад (резерв {@code task:combat:<UUID>}); его нет —
 *   ожидание (маг, M7, ждёт у колокола: {@link CombatStyle#rallyUnarmed()}). Безоружный житель не дерётся и паникует,
 *   как обычный. Роль с боеприпасами (лучник, M5) без них тоже безоружна и идёт за партией боеприпасов.</li>
 *   <li>Здоровье ниже {@link #RETREAT_HEALTH} — отступление к колоколу у центра (или к центру без колокола) и лечение
 *   настоящей едой: из инвентаря, а если её нет — со склада. Бой возобновляется с {@link #RECOVERED_HEALTH}.</li>
 *   <li>Цель — раз в {@link #SCAN_TICKS} тиков: тот, кто ранил жителя, если он враг ({@link CitizenCombat#enemy}), иначе
 *   ближайший видимый враг в {@link #SEARCH_RADIUS} блоках внутри территории. Спящий житель просыпается, только если враг
 *   ближе {@link #WAKE_RADIUS}. Цель, ушедшая дальше {@link #LEASH} блоков за край территории, бросается. Всадник (M9)
 *   за край своей территории не выезжает: там он спешивается, лошадь уходит в конюшню, погоня — пешком.</li>
 *   <li>Снаряжение (M4, {@link CombatGear}): броня из инвентаря надевается сразу; без цели днём раз в {@link #GEAR_TICKS}
 *   тиков — лишнее снаряжение на склад, затем поход за оружием или бронёй лучше надетой, затем материал для починки
 *   изношенного куска.</li>
 *   <li>Помощь союзникам (G17): раз в {@link #AID_TICKS} тиков — поселение своего государства или фракции в союзе под
 *   рейдом рядом ({@link VillageDiplomacy#aid}); боец идёт туда отрезками по {@link #LEG} блоков, бьёт врагов на его
 *   территории и обходит её, а после рейда возвращается домой тем же шагом. Всадник перед походом спешивается: лошадь
 *   деревни остаётся дома (M9).</li>
 *   <li>Без цели днём — пополнение боеприпасов, если их меньше половины партии, иначе обход территории: случайная
 *   точка в пределах территории раз в {@link #PATROL_TICKS} тиков.</li>
 * </ol>
 */
final class CombatWork implements CitizenJob {
    static final String OWNER_PREFIX = "task:combat:";
    static final int SEARCH_RADIUS = 16;
    static final int WAKE_RADIUS = 8;
    static final int LEASH = 8;
    static final float RETREAT_HEALTH = 0.4f;
    static final float RECOVERED_HEALTH = 0.9f;
    /** Еды за одну поездку на склад при лечении. */
    static final int FOOD_BATCH = 4;
    /** Еда для лечения, лучшая первой; лечит на свою питательность. */
    static final List<Item> FOOD = List.of(Items.COOKED_BEEF, Items.COOKED_PORKCHOP, Items.COOKED_MUTTON, Items.COOKED_SALMON,
            Items.BAKED_POTATO, Items.COOKED_CHICKEN, Items.COOKED_RABBIT, Items.COOKED_COD, Items.BREAD, Items.APPLE, Items.CARROT);
    private static final int SCAN_TICKS = 20;
    private static final int PATROL_TICKS = 300;
    /** Всадник доезжает до точки обхода быстрее и берёт следующую чаще. */
    private static final int MOUNTED_PATROL_TICKS = 160;
    private static final int EAT_TICKS = 40;
    private static final int VERTICAL = 6;
    private static final int RETRY_TICKS = 200;
    private static final int UNREACHABLE_RETRY = 1200;
    /** Как часто боец без цели проверяет снаряжение: сдача лишнего, улучшение, починка (M4). */
    static final int GEAR_TICKS = 600;
    /** Как часто боец ищет союзника под рейдом (G17). */
    static final int AID_TICKS = 100;
    /** Шаг пути к союзнику и обратно — по загруженной местности, как у торговца. */
    static final int LEG = 24;
    private static final String NO_PLACEHOLDER = "";

    private enum Stage { PATROL, FIGHT, FETCH, RETREAT, DEPOSIT }

    /** Поход на склад роли: из боевых предметов берутся только годные способу боя стопки (зелья мага по виду, M7). */
    private record SupplyTask(ReservationLedger ledger, String owner, CombatStyle style) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return NO_PLACEHOLDER; }
        @Override public boolean accepts(ItemStack stack) { return !style.gear().contains(stack.getItem()) || style.accepts(stack); }
    }

    private final ConstructionSites sites;
    private final CombatStyle style;
    private Stage stage = Stage.PATROL;
    private Stage afterFetch = Stage.PATROL;
    private String reason = "";
    private long nextScan;
    private long nextPatrol;
    private long nextBite;
    private long retryAt;
    private long retreatSince;
    private long nextGear;
    /** Оружие, которое боец оставляет себе при сдаче лишнего снаряжения на склад. */
    private Item keptWeapon = Items.AIR;
    private BlockPos post;
    private BlockPos rally;
    private SupplyTask task;
    private TreeMap<String, Long> wants = new TreeMap<>();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    /** Сдача на склад снятой брони и худшего оружия роли (M4); стрелы и прочие расходники не трогаются. */
    private final WarehouseDelivery delivery;
    /** Конница (M9): посадка на лошадь деревни для обхода и погони — только у воина ближнего боя. */
    private final Cavalry cavalry = new Cavalry();
    private final boolean rides;
    private boolean mounted;
    /** Союзник под рейдом, которому боец помогает (G17); пусто — своя территория. */
    private Village aid;
    private long nextAid;

    CombatWork(ConstructionSites sites, CombatStyle style) {
        this.sites = sites;
        this.style = style;
        this.delivery = new WarehouseDelivery(stack -> CombatGear.armor(stack)
                || stack.isDamageableItem() && style.gear().contains(stack.getItem()), stack -> stack.is(keptWeapon) ? 1 : 0);
        this.rides = style == MeleeStyle.INSTANCE;
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var economy = sites.economy();
        if (economy == null) {
            reason = "экономика сессии не подключена";
            return;
        }
        var ledger = economy.ledger(village.id());
        if (task == null || task.ledger() != ledger) task = new SupplyTask(ledger, OWNER_PREFIX + villager.getUUID(), style);
        long now = level.getGameTime();
        mounted = Cavalry.mounted(villager);
        blacklist.values().removeIf(until -> until < now);
        if (villager.isTrading()) {
            CitizenCombat.disengage(villager);
            Cavalry.dismount(villager);
            reason = "торгует";
            return;
        }
        if (stage == Stage.FETCH) {
            fetch(level, villager, village, warehouses, now);
            return;
        }
        if (stage == Stage.DEPOSIT) {
            deposit(level, villager, village, warehouses, now);
            return;
        }
        if (!style.armed(villager)) {
            CitizenCombat.disengage(villager);
            Cavalry.dismount(villager);
            stage = Stage.PATROL;
            arm(level, villager, village, warehouses, now);
            if (stage != Stage.FETCH && style.rallyUnarmed()) hold(level, villager, village);
            return;
        }
        if (CombatGear.equip(villager)) CitizenController.updateDisplay(level, villager);
        CombatGear.repair(villager, style.weapon(villager));
        if (stage == Stage.RETREAT || villager.getHealth() < villager.getMaxHealth() * RETREAT_HEALTH) {
            retreat(level, villager, village, warehouses, now);
            return;
        }
        Cavalry.spare(villager);
        // G17: при рейде у союзника рядом часть бойцов идёт к нему; бой и обход — на его территории.
        var theatre = theatre(level, villager, village, now);
        // M9: лошадь деревни не уходит с территории — к союзнику боец идёт пешком, лошадь возвращается в конюшню.
        if (theatre != village) Cavalry.dismount(villager);
        if (fight(level, villager, theatre, now)) return;
        if (theatre != village) {
            march(level, villager, theatre);
            return;
        }
        if (!within(village, villager, LEASH + LEG)) {
            // Вернулся с помощи союзнику (или ушёл далеко) — домой отрезками.
            march(level, villager, village);
            return;
        }
        if (restock(level, villager, village, warehouses, now)) return;
        if (maintain(level, villager, village, warehouses, now)) return;
        patrol(level, villager, village, now);
    }

    /**
     * Днём — на склад за лучшим доступным оружием роли, а если оружие есть, но роль стреляет (M5) и боеприпасов нет, —
     * за партией боеприпасов ({@link CombatStyle#ammoBatch()}).
     */
    private void arm(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (now < retryAt || CitizenJob.offDuty(level, villager)) return;
        if (!warehouses.writable()) {
            reason = "журнал складов в защитном режиме";
            retryAt = now + RETRY_TICKS;
            return;
        }
        boolean weaponless = style.weapon(villager).isEmpty();
        var ids = weaponless ? style.gearIds() : ids(style.ammo());
        long count = weaponless ? style.gearBatch() : Math.max(1, style.ammoBatch() - style.ammoCount(villager));
        if (startFetch(level, villager, village, warehouses, ids, count, NeedPolicy.CONSTRUCTION_PRIORITY, Stage.PATROL)) {
            reason = "";
            return;
        }
        reason = weaponless ? "нет оружия на складе" : "нет боеприпасов на складе";
        retryAt = now + RETRY_TICKS;
    }

    /**
     * Пополнение боеприпасов вне боя (M5): днём, когда их меньше половины партии, — поход на склад за недостающими.
     * {@code true} — поход начат.
     */
    private boolean restock(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (style.ammo().isEmpty() || now < retryAt || !warehouses.writable() || CitizenJob.offDuty(level, villager)) return false;
        int have = style.ammoCount(villager);
        if (have * 2 >= style.ammoBatch()) return false;
        if (startFetch(level, villager, village, warehouses, ids(style.ammo()), style.ammoBatch() - have,
                NeedPolicy.CONSTRUCTION_PRIORITY, Stage.PATROL)) {
            reason = "";
            return true;
        }
        retryAt = now + RETRY_TICKS;
        return false;
    }

    /** Отступление к колоколу и лечение едой; бой возобновляется, когда здоровье восстановлено. */
    private void retreat(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        CitizenCombat.disengage(villager);
        if (villager.getHealth() >= villager.getMaxHealth() * RECOVERED_HEALTH) {
            stage = Stage.PATROL;
            rally = null;
            reason = "";
            return;
        }
        if (stage != Stage.RETREAT) {
            stage = Stage.RETREAT;
            retreatSince = now;
            rally = rallyPoint(level, village);
        }
        // У колокола или после долгого пути (колокол недостижим) житель лечится там, где стоит.
        boolean arrived = CitizenJob.close(villager, rally, 3) || now - retreatSince > WalkProgress.TIMEOUT;
        if (!arrived) {
            // Всадник отступает верхом и спешивается у колокола (M9).
            if (!villager.isSleeping()) Cavalry.walk(villager, rally, 2);
            reason = "отступает к колоколу";
            return;
        }
        Cavalry.dismount(villager);
        var food = food(villager);
        if (food.isEmpty()) {
            if (now >= retryAt && warehouses.writable() && !villager.isSleeping()
                    && startFetch(level, villager, village, warehouses, ids(FOOD), FOOD_BATCH, NeedPolicy.FOOD_PRIORITY, Stage.RETREAT)) {
                reason = "";
                return;
            }
            if (now >= retryAt) retryAt = now + RETRY_TICKS;
            reason = "нет еды для лечения на складе";
            return;
        }
        if (now < nextBite) return;
        nextBite = now + EAT_TICKS;
        var properties = food.get(DataComponents.FOOD);
        food.shrink(1);
        villager.getInventory().setChanged();
        if (properties != null) villager.heal(properties.nutrition());
        level.playSound(null, villager.getX(), villager.getY(), villager.getZ(), SoundEvents.GENERIC_EAT.value(), SoundSource.NEUTRAL, 1.0f, 1.0f);
        reason = "лечится";
    }

    /** Безоружный житель роли с {@link CombatStyle#rallyUnarmed()} днём ждёт у колокола (маг без зелий, M7). */
    private void hold(ServerLevel level, Villager villager, Village village) {
        if (CitizenJob.offDuty(level, villager)) return;
        if (rally == null) rally = rallyPoint(level, village);
        if (!CitizenJob.close(villager, rally, 4)) CitizenJob.walk(villager, rally, 3);
    }

    /** Колокол у центра, без колокола — центр деревни. */
    private static BlockPos rallyPoint(ServerLevel level, Village village) {
        var center = village.center();
        return BellPost.find(level, village).orElseGet(() -> new BlockPos(center.x(), center.y(), center.z()));
    }

    /**
     * Где боец сейчас воюет: у союзника под рейдом ({@link VillageDiplomacy#aid}, проверка раз в {@link #AID_TICKS}) или у
     * себя. Спящий боец на помощь не поднимается.
     */
    private Village theatre(ServerLevel level, Villager villager, Village village, long now) {
        if (now >= nextAid) {
            nextAid = now + AID_TICKS;
            var found = aid != null || !villager.isSleeping() ? VillageDiplomacy.aid(level, village, villager).orElse(null) : null;
            if (found == null && aid != null) {
                CitizenCombat.disengage(villager);
                post = null;
            } else if (found != null && aid == null) {
                ModConstants.LOGGER.info("[AUL Colonies] Fighter {} of village {} goes to aid village {} in a raid", villager.getUUID(),
                        village.id().value(), found.id().value());
                post = null;
            }
            aid = found;
        }
        return aid == null ? village : aid;
    }

    /**
     * Путь к территории {@code target} отрезками по {@link #LEG} блоков (верхом, если боец в седле); на ней — обход случайных
     * точек, как дома.
     */
    private void march(ServerLevel level, Villager villager, Village target) {
        stage = Stage.PATROL;
        if (villager.isSleeping()) return;
        long now = level.getGameTime();
        if (CitizenController.inside(target, villager.getBlockX(), villager.getBlockZ())) {
            if (now >= nextPatrol || post == null) {
                nextPatrol = now + PATROL_TICKS;
                post = patrolPoint(level, villager, target);
            }
            if (post != null && !CitizenJob.close(villager, post, 2)) Cavalry.walk(villager, post, 1);
            reason = target == aid ? "помогает союзнику при рейде" : "";
            return;
        }
        var center = target.center();
        double dx = center.x() - villager.getX(), dz = center.z() - villager.getZ();
        double length = Math.max(1, Math.sqrt(dx * dx + dz * dz));
        double step = Math.min(LEG, length);
        int x = (int) Math.floor(villager.getX() + dx / length * step), z = (int) Math.floor(villager.getZ() + dz / length * step);
        var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        if (chunk == null) {
            reason = "путь через незагруженную местность";
            return;
        }
        post = new BlockPos(x, chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1, z);
        Cavalry.walk(villager, post, 2);
        reason = target == aid ? "идёт на помощь союзнику" : "возвращается домой";
    }

    /** Цель боя: держит текущую или раз в {@link #SCAN_TICKS} ищет новую; {@code true} — житель в бою. */
    private boolean fight(ServerLevel level, Villager villager, Village village, long now) {
        var target = CitizenCombat.target(villager).orElse(null);
        if (target != null && !within(village, target, LEASH)) {
            CitizenCombat.disengage(villager);
            target = null;
        }
        if (target == null && now >= nextScan) {
            nextScan = now + SCAN_TICKS;
            target = find(level, villager, village);
            if (target != null) {
                if (villager.isSleeping()) villager.stopSleeping();
                CitizenCombat.engage(villager, target);
                post = null;
            }
        }
        if (target == null) return false;
        // M9: погоня за край своей территории — пешком; лошадь уходит в конюшню.
        if (Cavalry.mounted(villager) && !within(village, villager, 0)) Cavalry.dismount(villager);
        stage = Stage.FIGHT;
        reason = "";
        return true;
    }

    private static LivingEntity find(ServerLevel level, Villager villager, Village village) {
        var hurtBy = villager.getBrain().getMemory(MemoryModuleType.HURT_BY_ENTITY).orElse(null);
        // Всадник (M9) отвечает и тому, кто ранил его лошадь.
        var horse = Cavalry.horse(villager);
        if (hurtBy == null && horse != null) hurtBy = horse.getLastHurtByMob();
        if (hurtBy != null && CitizenCombat.enemy(hurtBy) && within(village, hurtBy, 0)) return hurtBy;
        int radius = villager.isSleeping() ? WAKE_RADIUS : SEARCH_RADIUS;
        LivingEntity best = null;
        double bestDistance = Double.MAX_VALUE;
        for (var enemy : level.getEntitiesOfClass(LivingEntity.class, villager.getBoundingBox().inflate(radius, VERTICAL, radius),
                entity -> CitizenCombat.enemy(entity) && within(village, entity, 0))) {
            double distance = villager.distanceToSqr(enemy);
            if (distance >= bestDistance || !villager.hasLineOfSight(enemy)) continue;
            best = enemy;
            bestDistance = distance;
        }
        return best;
    }

    /**
     * Обход территории днём, верхом, если есть свободная осёдланная лошадь деревни (M9); вечером всадник едет к колоколу,
     * спешивается, и лошадь уходит в конюшню. Ночью житель спит по ванильному распорядку.
     */
    private void patrol(ServerLevel level, Villager villager, Village village, long now) {
        stage = Stage.PATROL;
        if (CitizenJob.offDuty(level, villager)) {
            post = null;
            cavalry.homeward(level, villager, village, now);
            return;
        }
        if (rides && cavalry.board(level, villager, village, now)) {
            post = null;
            return;
        }
        if (now >= nextPatrol) {
            nextPatrol = now + (Cavalry.mounted(villager) ? MOUNTED_PATROL_TICKS : PATROL_TICKS);
            post = patrolPoint(level, villager, village);
        }
        if (post == null) return;
        if (CitizenJob.close(villager, post, 2)) {
            post = null;
            return;
        }
        Cavalry.walk(villager, post, 1);
    }

    private static BlockPos patrolPoint(ServerLevel level, Villager villager, Village village) {
        var random = villager.getRandom();
        var center = village.center();
        int range = Math.max(4, village.radius() * 4 / 5);
        for (int attempt = 0; attempt < 4; attempt++) {
            double angle = random.nextDouble() * Math.PI * 2;
            double distance = Math.sqrt(random.nextDouble()) * range;
            int x = center.x() + (int) Math.round(Math.cos(angle) * distance);
            int z = center.z() + (int) Math.round(Math.sin(angle) * distance);
            var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
            if (chunk == null) continue;
            return new BlockPos(x, chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1, z);
        }
        return null;
    }

    /**
     * Уход за снаряжением без цели днём (M4), раз в {@link #GEAR_TICKS}: сначала лишнее снаряжение (снятая броня, худшее
     * оружие роли) — на склад; затем оружие роли лучше нынешнего и броня уровнем выше надетой — со склада; затем материал
     * для починки самого изношенного куска ({@link CombatGear#mostWorn}). {@code true} — житель ушёл к складу.
     */
    private boolean maintain(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (now < nextGear || CitizenJob.offDuty(level, villager) || !warehouses.writable()) return false;
        nextGear = now + GEAR_TICKS;
        var weapon = style.weapon(villager);
        keptWeapon = weapon.getItem();
        if (delivery.needed(villager, 1) && delivery.start(level, villager, village, warehouses, blacklist.keySet())) {
            stage = Stage.DEPOSIT;
            reason = "";
            return true;
        }
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        var ids = style.gearIds();
        int current = ids.indexOf(CombatGear.id(weapon.getItem()));
        if (current > 0 && startFetch(level, villager, village, warehouses, stock, ids.subList(0, current), 1,
                NeedPolicy.CONSTRUCTION_PRIORITY, Stage.PATROL)) return true;
        for (var slot : CombatGear.SLOTS) {
            var better = CombatGear.upgrades(villager, slot);
            if (!better.isEmpty() && startFetch(level, villager, village, warehouses, stock, better, 1,
                    NeedPolicy.CONSTRUCTION_PRIORITY, Stage.PATROL)) return true;
        }
        var worn = CombatGear.mostWorn(villager, weapon);
        return !worn.isEmpty() && startFetch(level, villager, village, warehouses, stock, CombatGear.repairIds(worn),
                CombatGear.repairUnits(worn), NeedPolicy.CONSTRUCTION_PRIORITY, Stage.PATROL);
    }

    /** Сдача лишнего снаряжения; склад недоступен — сундук временно исключается, боец возвращается к обходу. */
    private void deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> reason = "";
            case DELIVERED -> stage = Stage.PATROL;
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                reason = "склад полон или недоступен";
                stage = Stage.PATROL;
            }
        }
    }

    /** Поход на склад за первым из {@code ids}, свободный остаток которого больше нуля. */
    private boolean startFetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, List<String> ids,
                               long count, int priority, Stage after) {
        return startFetch(level, villager, village, warehouses, VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses)),
                ids, count, priority, after);
    }

    private boolean startFetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, Map<String, Long> stock,
                               List<String> ids, long count, int priority, Stage after) {
        for (var id : ids) {
            long free = stock.getOrDefault(id, 0L) - TaskReservations.reservedByOthers(task.ledger(), task.owner(), NO_PLACEHOLDER, id);
            if (free <= 0) continue;
            wants = new TreeMap<>(Map.of(id, Math.min(count, free)));
            TaskReservations.sync(task.ledger(), task.owner(), priority, wants, stock, item -> NO_PLACEHOLDER);
            if (withdrawal.start(level, villager, village, warehouses, task, wants, blacklist.keySet())) {
                // К складу — пешком: лошадь не проходит в двери (M9).
                Cavalry.dismount(villager);
                stage = Stage.FETCH;
                afterFetch = after;
                return true;
            }
            task.ledger().releaseOwner(task.owner());
        }
        return false;
    }

    private void fetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = withdrawal.target();
        switch (withdrawal.tick(level, villager, village, warehouses, task, wants)) {
            case WALKING -> reason = "";
            case TOOK, NOTHING -> {
                if (chest != null && !carries(villager, wants.keySet())) blacklist.put(chest, now + RETRY_TICKS);
                endFetch();
            }
            case FAILED -> {
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                endFetch();
            }
        }
    }

    private void endFetch() {
        task.ledger().releaseOwner(task.owner());
        withdrawal.clear();
        stage = afterFetch;
        afterFetch = Stage.PATROL;
    }

    private static boolean carries(Villager villager, java.util.Set<String> ids) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.isEmpty() && ids.contains(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString())) return true;
        }
        return false;
    }

    private static ItemStack food(Villager villager) {
        var inventory = villager.getInventory();
        for (var item : FOOD) {
            for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                var stack = inventory.getItem(slot);
                if (stack.is(item)) return stack;
            }
        }
        return ItemStack.EMPTY;
    }

    private static List<String> ids(List<Item> items) {
        return items.stream().map(item -> BuiltInRegistries.ITEM.getKey(item).toString()).toList();
    }

    /** Сущность внутри территории или не дальше {@code extra} блоков за её краем. */
    private static boolean within(Village village, LivingEntity entity, int extra) {
        long dx = (long) village.center().x() - entity.getBlockX();
        long dz = (long) village.center().z() - entity.getBlockZ();
        long radius = (long) village.radius() + extra;
        return dx * dx + dz * dz <= radius * radius;
    }

    /**
     * Оружие роли {@code role} у поселения: на складе ({@code stock} по ID) и по одному у каждого вооружённого жителя этой
     * роли. Верх спроса на роль ({@link net.aulcolonies.citizen.WorkforcePlanner#warriors}): оружие в руках воина тоже
     * считается, иначе спрос пропадал бы, как только воин его взял.
     */
    static long weapons(Profession role, Map<String, Long> stock, List<Villager> residents) {
        var style = CitizenCombat.style(role).orElse(null);
        if (style == null) return 0;
        long count = 0;
        for (var id : style.gearIds()) count += stock.getOrDefault(id, 0L);
        for (var villager : residents) {
            // Оружие, а не готовность к бою: лучник без стрел (M5) держит свой лук.
            if (CitizenRoles.get(villager).orElse(null) == role && !style.weapon(villager).isEmpty()) count++;
        }
        return count;
    }

    /** Житель больше не этой роли: цель и резерв снимаются; оружие, броню и еду сдаст общий шаг смены роли. */
    @Override
    public void release(Villager villager) {
        CitizenJob.super.release(villager);
        CitizenCombat.disengage(villager);
        cavalry.release(villager);
        withdrawal.clear();
        delivery.clear();
        // Житель больше не боец — броня снимается в инвентарь, и её сдаст общий шаг смены роли. Боец, чья работа просто
        // остановилась (выгрузка, деревня уснула), броню не снимает.
        if (CitizenCombat.style(villager).isEmpty()) CombatGear.unequip(villager);
        if (task != null) task.ledger().releaseOwner(task.owner());
        stage = Stage.PATROL;
        post = null;
        rally = null;
        mounted = false;
        aid = null;
    }

    @Override
    public String stage() {
        var text = new StringBuilder(stage.name().toLowerCase(Locale.ROOT));
        if (stage == Stage.FETCH && withdrawal.target() != null) text.append(' ').append(withdrawal.target().toShortString());
        if (stage == Stage.DEPOSIT && delivery.target() != null) text.append(' ').append(delivery.target().toShortString());
        if (stage == Stage.PATROL && post != null) text.append(' ').append(post.toShortString());
        var riding = cavalry.stage(mounted);
        if (!riding.isEmpty()) text.append(", ").append(riding);
        if (!reason.isEmpty()) text.append(" (").append(reason).append(')');
        return text.toString();
    }
}
