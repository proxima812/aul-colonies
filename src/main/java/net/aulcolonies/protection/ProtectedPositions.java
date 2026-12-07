package net.aulcolonies.protection;

import java.util.Arrays;

/**
 * Неизменяемое ограниченное множество упакованных координат защищённых блоков одного чанка.
 * Значения хранятся отсортированными, поэтому поиск выполняется двоичным поиском без упаковки в объекты.
 */
public final class ProtectedPositions {
    /** Предел на чанк: 4096 координат дают не более 32 КиБ данных чанка в NBT. */
    public static final int MAX_PER_CHUNK = 4096;
    private static final ProtectedPositions EMPTY = new ProtectedPositions(new long[0]);

    private final long[] sorted;

    private ProtectedPositions(long[] sorted) {
        this.sorted = sorted;
    }

    public static ProtectedPositions empty() {
        return EMPTY;
    }

    /** Восстановление из сохранения: сортировка, удаление повторов и обрезка до {@link #MAX_PER_CHUNK}. */
    public static ProtectedPositions of(long[] positions) {
        var normalized = Arrays.stream(positions).sorted().distinct().limit(MAX_PER_CHUNK).toArray();
        return normalized.length == 0 ? EMPTY : new ProtectedPositions(normalized);
    }

    public boolean contains(long position) {
        return Arrays.binarySearch(sorted, position) >= 0;
    }

    public int size() {
        return sorted.length;
    }

    public boolean isEmpty() {
        return sorted.length == 0;
    }

    public boolean isFull() {
        return sorted.length >= MAX_PER_CHUNK;
    }

    /** Возвращает этот же объект, если координата уже есть или лимит чанка исчерпан. */
    public ProtectedPositions with(long position) {
        int index = Arrays.binarySearch(sorted, position);
        if (index >= 0 || isFull()) return this;
        int insertion = -index - 1;
        var result = new long[sorted.length + 1];
        System.arraycopy(sorted, 0, result, 0, insertion);
        result[insertion] = position;
        System.arraycopy(sorted, insertion, result, insertion + 1, sorted.length - insertion);
        return new ProtectedPositions(result);
    }

    /** Возвращает этот же объект, если координаты нет. */
    public ProtectedPositions without(long position) {
        int index = Arrays.binarySearch(sorted, position);
        if (index < 0) return this;
        if (sorted.length == 1) return EMPTY;
        var result = new long[sorted.length - 1];
        System.arraycopy(sorted, 0, result, 0, index);
        System.arraycopy(sorted, index + 1, result, index, sorted.length - index - 1);
        return new ProtectedPositions(result);
    }

    public long[] toArray() {
        return sorted.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ProtectedPositions positions && Arrays.equals(sorted, positions.sorted);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(sorted);
    }

    @Override
    public String toString() {
        return "ProtectedPositions[size=" + sorted.length + "]";
    }
}
