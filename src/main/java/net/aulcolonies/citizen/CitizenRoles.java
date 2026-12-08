package net.aulcolonies.citizen;

import net.minecraft.world.entity.Entity;

import java.util.List;
import java.util.Optional;

/**
 * Роль хранится штатными тегами сущности: сохраняется вместе с жителем без отдельной схемы. Роль, назначенная командой,
 * закрепляется отдельным тегом {@link #PINNED_TAG}: планировщик рабочей силы её не меняет. Жители старых миров
 * (роль без этого тега) считаются незакреплёнными.
 */
public final class CitizenRoles {
    public static final String ROLE_TAG_PREFIX = "aul_colonies.role.";
    /** Маркер текстовой сущности-тега над головой жителя. */
    public static final String DISPLAY_MARKER = "aul_colonies.role_display";
    /** Роль закреплена командой. Не начинается с {@link #ROLE_TAG_PREFIX}: смена роли закрепление не снимает. */
    public static final String PINNED_TAG = "aul_colonies.role_pinned";

    private CitizenRoles() {}

    public static Optional<Profession> get(Entity entity) {
        for (var tag : entity.getTags()) {
            if (tag.startsWith(ROLE_TAG_PREFIX)) {
                var role = Profession.byId(tag.substring(ROLE_TAG_PREFIX.length()));
                if (role.isPresent()) return role;
            }
        }
        return Optional.empty();
    }

    public static void set(Entity entity, Profession profession) {
        for (var tag : List.copyOf(entity.getTags())) {
            if (tag.startsWith(ROLE_TAG_PREFIX)) entity.removeTag(tag);
        }
        entity.addTag(ROLE_TAG_PREFIX + profession.id());
    }

    public static boolean pinned(Entity entity) { return entity.getTags().contains(PINNED_TAG); }

    public static void setPinned(Entity entity, boolean pinned) {
        if (pinned) entity.addTag(PINNED_TAG);
        else entity.removeTag(PINNED_TAG);
    }
}
