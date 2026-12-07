package net.aulcolonies.construction;

import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

/** Чертёж, палитра которого проверена реестром игры: состояния блоков, свойства для расчётов и список материалов. */
public record ResolvedBlueprint(Blueprint blueprint, List<BlockState> states, List<BlockTraits> traits, MaterialList materials) {
    public ResolvedBlueprint {
        states = List.copyOf(states);
        traits = List.copyOf(traits);
        if (states.size() != blueprint.palette().size() || traits.size() != states.size()) {
            throw new IllegalArgumentException("states and traits must match palette");
        }
    }

    public String id() { return blueprint.id(); }

    /** Состояние записи палитры после отражения и поворота (ванильные правила для дверей, кроватей, факелов и т.д.). */
    public BlockState state(int paletteIndex, BlueprintTransform transform) {
        var state = states.get(paletteIndex);
        if (transform.mirror()) state = state.mirror(Mirror.FRONT_BACK);
        return state.rotate(Rotation.values()[transform.turns()]);
    }

    public List<BuildOrder.Step> steps(BlueprintTransform transform) { return BuildOrder.steps(blueprint, transform, traits); }
}
