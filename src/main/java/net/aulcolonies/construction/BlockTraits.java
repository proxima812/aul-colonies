package net.aulcolonies.construction;

import java.util.Objects;

/**
 * Свойства записи палитры, нужные чистым расчётам: этап установки и стоимость в предметах.
 * {@code item == null} при {@code count == 0}: блок ничего не стоит (воздух, верхняя половина двери, изголовье кровати).
 * {@code obtainable == false}: блок нельзя получить предметом (например, огонь); такой чертёж стройке не подходит.
 */
public record BlockTraits(PlacementStage stage, String item, int count, boolean obtainable) {
    public static final BlockTraits AIR = new BlockTraits(PlacementStage.CLEAR, null, 0, true);

    public BlockTraits {
        Objects.requireNonNull(stage);
        if (count < 0 || (count == 0) != (item == null)) throw new IllegalArgumentException("item and count must agree");
    }

    public static BlockTraits of(PlacementStage stage, String item, int count) { return new BlockTraits(stage, item, count, true); }
    public static BlockTraits free(PlacementStage stage) { return new BlockTraits(stage, null, 0, true); }
}
