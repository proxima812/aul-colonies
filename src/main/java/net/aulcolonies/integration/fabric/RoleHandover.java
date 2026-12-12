package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Сдача груза прежней роли — общий шаг контроллера жителей при смене роли (планировщиком или командой), а не каждой
 * работы. Каждая работа сдаёт на склад только свой груз, поэтому без этого шага доски бывшего ремесленника остались бы
 * у лесоруба, а семена бывшего фермера — у ремесленника навсегда. Пока шаг не закончен, новая работа не начинается.
 *
 * <p>Груз прежней роли ({@link #isCargo(Profession, ItemStack)}) — всё, что ванильный житель не подбирает сам
 * (тег {@code #villager_picks_up}: хлеб, пшеница, морковь, картофель, свёкла и семена), а у бывшего фермера ещё груз его
 * работы ({@link FarmerWork#CARGO}), у бывшего курьера — еда размножения ({@link CourierWork#isFood}): её взяли со склада
 * для кормления, а своей еды у курьера нет — его работа сама сдаёт любую такую еду. Сдаётся и то, что прежняя работа
 * оставляла себе (саженцы лесоруба, семена фермера): новой роли оно не нужно. Своя еда жителя остаётся у него.
 *
 * <p>Незавершённая сдача отмечена тегом сущности {@code aul_colonies.handover.<роль>}. Тег сохраняется вместе с жителем,
 * поэтому выгрузка чанка и рестарт сервера сдачу не отменяют: контроллер продолжает её при следующем обходе. Склад полон
 * или недоступен — повтор раз в {@link #RETRY_TICKS} тиков с причиной в этапе работы. Работает днём, как все работы.
 */
final class RoleHandover implements CitizenJob {
    static final String TAG_PREFIX = "aul_colonies.handover.";
    static final int RETRY_TICKS = 100;
    private static final int UNREACHABLE_RETRY = 400;

    private Set<Profession> roles;
    private final WarehouseDelivery delivery;
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private long retryAt;
    private String reason = "";
    private boolean finished;

    /** {@code roles} — роли, груз которых житель ещё не сдал ({@link #pending}). */
    RoleHandover(Set<Profession> roles) {
        this.roles = roles.isEmpty() ? EnumSet.noneOf(Profession.class) : EnumSet.copyOf(roles);
        // Сданное записывается в суточную статистику на прежнюю роль: это её добыча или взятое ею со склада.
        this.delivery = new WarehouseDelivery(stack -> isCargo(this.roles, stack), stack -> 0,
                villager -> this.roles.isEmpty() ? Profession.UNASSIGNED : this.roles.iterator().next());
    }

    /** Роли, груз которых житель ещё не сдал (теги {@link #TAG_PREFIX}). */
    static Set<Profession> pending(Villager villager) {
        var result = EnumSet.noneOf(Profession.class);
        if (SiteFreight.internal(villager)) result.add(Profession.COURIER);
        for (var tag : villager.getTags()) {
            if (tag.startsWith(TAG_PREFIX)) Profession.byId(tag.substring(TAG_PREFIX.length())).ifPresent(result::add);
        }
        return result;
    }

    /**
     * Житель больше не работает ролью {@code from}: если он несёт её груз, сдача отмечается тегом. Возвращает, нужна ли
     * сдача, то есть отмечена ли теперь хоть одна прежняя роль.
     */
    static boolean begin(Villager villager, Profession from) {
        if (from != Profession.UNASSIGNED && carries(villager, EnumSet.of(from))) villager.addTag(TAG_PREFIX + from.id());
        return !pending(villager).isEmpty();
    }

    /**
     * Груз роли {@code role}: всё, что житель не подбирает сам, а у фермера ещё урожай и семена, у курьера — еда
     * размножения. Одна строка — одна роль с грузом из {@code #villager_picks_up}; новая такая роль добавляет свою строку.
     */
    static boolean isCargo(Profession role, ItemStack stack) {
        if (stack.isEmpty() || role == Profession.UNASSIGNED) return false;
        if (!stack.is(ItemTags.VILLAGER_PICKS_UP)) return true;
        return switch (role) {
            case HERDER -> stack.is(net.minecraft.world.item.Items.WHEAT) || stack.is(net.minecraft.world.item.Items.CARROT)
                    || stack.is(net.minecraft.world.item.Items.WHEAT_SEEDS);
            case FARMER -> FarmerWork.CARGO.contains(stack.getItem());
            case COURIER -> CourierWork.isFood(stack);
            default -> false;
        };
    }

    static boolean isCargo(Set<Profession> roles, ItemStack stack) {
        for (var role : roles) if (isCargo(role, stack)) return true;
        return false;
    }

    static boolean carries(Villager villager, Set<Profession> roles) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (isCargo(roles, inventory.getItem(slot))) return true;
        }
        return false;
    }

    /** Груз сдан (или сдавать нечего): можно начинать работу новой роли. */
    boolean finished() { return finished; }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (finished) return;
        roles = pending(villager);
        if (!carries(villager, roles)) {
            finish(villager);
            return;
        }
        if (CitizenJob.offDuty(level, villager)) return;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        if (delivery.target() == null) {
            if (now < retryAt) return;
            if (!delivery.start(level, villager, village, warehouses, blacklist.keySet())) {
                waitFor(now);
                return;
            }
            reason = "";
        }
        var chest = delivery.target();
        if (delivery.tick(level, villager, village, warehouses) == WarehouseDelivery.Result.FAILED) {
            // Груз остаётся у жителя; сундук (с парой) временно исключается, как у работ.
            delivery.clear();
            if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
            waitFor(now);
        }
    }

    private void waitFor(long now) {
        reason = "склад полон или недоступен";
        retryAt = now + RETRY_TICKS;
    }

    private void finish(Villager villager) {
        SiteFreight.unmark(villager);
        for (var tag : List.copyOf(villager.getTags())) {
            if (tag.startsWith(TAG_PREFIX)) villager.removeTag(tag);
        }
        release(villager);
        reason = "";
        finished = true;
    }

    /** Житель выгружен, умер или снова сменил роль: несданный груз остаётся отмеченным тегом и сдаётся позже. */
    @Override
    public void release(Villager villager) {
        delivery.clear();
        CitizenJob.super.release(villager);
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return true; }

    @Override
    public String stage() {
        var text = "HANDOVER " + roles.stream().map(Profession::id).collect(Collectors.joining(","));
        return reason.isEmpty() ? text : text + ": " + reason;
    }
}
