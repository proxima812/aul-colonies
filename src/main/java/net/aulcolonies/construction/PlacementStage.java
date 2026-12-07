package net.aulcolonies.construction;

/** Этапы установки: расчистка сверху вниз, несущие блоки снизу вверх, затем зависимые от опоры (факелы, двери, кровати). */
public enum PlacementStage {
    CLEAR,
    STRUCTURE,
    DEPENDENT
}
