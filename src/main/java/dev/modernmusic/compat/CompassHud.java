package dev.modernmusic.compat;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

/** Uses the optional compasses' synced item components without loading their classes. */
public final class CompassHud {
    private static final ResourceLocation EXPLORERS_COMPASS = ResourceLocation.fromNamespaceAndPath("explorerscompass", "explorerscompass");
    private static final ResourceLocation EXPLORERS_STATE = ResourceLocation.fromNamespaceAndPath("explorerscompass", "compass_state");
    private static final ResourceLocation NATURES_COMPASS = ResourceLocation.fromNamespaceAndPath("naturescompass", "naturescompass");
    private static final ResourceLocation NATURES_STATE = ResourceLocation.fromNamespaceAndPath("naturescompass", "compass_state");
    private static final int SEARCHING = 1, FOUND = 2, NOT_FOUND = 3;

    private CompassHud() {}

    public static boolean isTracking(Player player) {
        if (player == null) return false;
        var main = player.getMainHandItem();
        var off = player.getOffhandItem();
        return isTracking(main, off, EXPLORERS_COMPASS, EXPLORERS_STATE)
                || isTracking(main, off, NATURES_COMPASS, NATURES_STATE);
    }

    private static boolean isTracking(ItemStack main, ItemStack off, ResourceLocation item, ResourceLocation state) {
        // Each compass overlay selects the main-hand copy before the off-hand copy.
        var held = main.getItemHolder().is(item) ? main : off.getItemHolder().is(item) ? off : ItemStack.EMPTY;
        if (held.isEmpty()) return false;
        var component = BuiltInRegistries.DATA_COMPONENT_TYPE.get(state);
        return component != null && held.get(component) instanceof Integer value
                && (value == SEARCHING || value == FOUND || value == NOT_FOUND);
    }
}
