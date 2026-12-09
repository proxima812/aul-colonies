package net.aulcolonies.economy;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.village.VillageId;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Доска заказов работ всех поселений сессии. Каждый источник ({@code plan}, тесты, будущие команды) публикует свой
 * полный список для поселения, и новая публикация заменяет прежнюю. Хранится только в памяти; серверный поток.
 *
 * <p>Каждая публикация получает номер ({@link #revision()}). Для каждого заказа доска помнит номер публикации, с которой
 * действует его заявление ({@link #declaredAt}): план пересчитывает заказы по складу, и заказ, опубликованный заново с
 * другим количеством, — это нужда сверх того, что было на момент публикации.
 */
public final class WorkOrderBoard implements WorkOrderSource {
    private final Map<VillageId, Map<String, List<WorkOrder>>> published = new HashMap<>();
    /** Поселение → ID заказа → номер публикации, с которой действует его заявление. */
    private final Map<VillageId, Map<String, Long>> declared = new HashMap<>();
    /** Номер последней публикации на доске (всех поселений и источников). */
    private long revision;

    /**
     * Заменяет заказы источника {@code source} в поселении; пустой список тоже делает поселение управляемым.
     * ID заказов уникальны в пределах поселения по всем источникам.
     */
    public void publish(VillageId village, String source, Collection<WorkOrder> orders) {
        Objects.requireNonNull(village, "village");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(orders, "orders");
        if (source.isBlank()) throw new IllegalArgumentException("Work order source must not be blank");
        var sources = published.computeIfAbsent(village, ignored -> new TreeMap<>());
        var ids = new HashSet<String>();
        sources.forEach((other, list) -> { if (!other.equals(source)) list.forEach(order -> ids.add(order.id())); });
        for (var order : orders) {
            if (!ids.add(order.id())) throw new IllegalArgumentException("Duplicate work order: " + order.id());
        }
        var sorted = new ArrayList<>(orders);
        sorted.sort(WorkOrder.ORDER);
        revision++;
        var since = declared.computeIfAbsent(village, ignored -> new HashMap<>());
        var previous = new HashMap<String, WorkOrder>();
        for (var order : sources.getOrDefault(source, List.of())) previous.put(order.id(), order);
        for (var order : sorted) {
            if (!order.sameDeclaration(previous.remove(order.id()))) since.put(order.id(), revision);
        }
        previous.keySet().forEach(since::remove);
        sources.put(source, List.copyOf(sorted));
    }

    /** Забывает все заказы поселения; оно снова неуправляемое. */
    public void clear(VillageId village) {
        published.remove(village);
        declared.remove(village);
    }

    @Override
    public long revision() { return revision; }

    @Override
    public long declaredAt(VillageId village, String orderId) {
        return declared.getOrDefault(village, Map.of()).getOrDefault(orderId, 0L);
    }

    /** Все заказы поселения в порядке {@link WorkOrder#ORDER}. */
    public List<WorkOrder> orders(VillageId village) {
        var result = new ArrayList<WorkOrder>();
        published.getOrDefault(village, Map.of()).values().forEach(result::addAll);
        result.sort(WorkOrder.ORDER);
        return List.copyOf(result);
    }

    @Override
    public List<WorkOrder> orders(VillageId village, Profession profession) {
        return orders(village).stream().filter(order -> order.profession() == profession).toList();
    }

    @Override
    public boolean managed(VillageId village) { return published.containsKey(village); }
}
