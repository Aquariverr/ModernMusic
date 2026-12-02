package dev.modernmusic.smoke;

import dev.modernmusic.client.HudSettings;
import dev.modernmusic.client.PlaybackController;
import dev.modernmusic.client.RoomClient;
import dev.modernmusic.client.ui.PlayerTheme;
import dev.modernmusic.room.RoomSnapshot;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.neoforged.fml.ModList;
import static dev.modernmusic.room.RoomCommand.Action.*;

/** Exercises the real compass overlays and music HUD on a connected client. */
final class CompassHudScenario {
    private static final String EXPLORER = "explorerscompass", NATURE = "naturescompass", MARKER = "compass-stage.txt";
    private static final Held EMPTY = new Held("", 0);
    private static final Held EXPLORER_IDLE = new Held(EXPLORER, 0), EXPLORER_FOUND = new Held(EXPLORER, 2);
    private static final int COVER_X = 20, COVER_Y = 138;
    private static final List<Equipment> CASES = List.of(
            new Equipment("no-compass", EMPTY, EMPTY, true),
            new Equipment("explorer-idle", EXPLORER_IDLE, EMPTY, true),
            new Equipment("explorer-searching", new Held(EXPLORER, 1), EMPTY, false),
            new Equipment("explorer-found-off-hand", EMPTY, EXPLORER_FOUND, false),
            new Equipment("explorer-main-hand-priority", EXPLORER_IDLE, EXPLORER_FOUND, true),
            new Equipment("nature-idle-off-hand", EMPTY, new Held(NATURE, 0), true),
            new Equipment("nature-searching-off-hand", EMPTY, new Held(NATURE, 1), false),
            new Equipment("nature-found", new Held(NATURE, 2), EMPTY, false),
            new Equipment("nature-not-found", new Held(NATURE, 3), EMPTY, false),
            new Equipment("compass-put-away", EMPTY, EMPTY, true));
    private final boolean host;
    private final Path directory, peer;
    private int setup, caseIndex, renderTicks, coverPixel;
    private boolean equipped, hudReady;

    CompassHudScenario(boolean host, Path directory, Path peer) {
        this.host = host;
        this.directory = directory;
        this.peer = peer;
        if (!ModList.get().isLoaded(EXPLORER) || !ModList.get().isLoaded(NATURE))
            throw new IllegalStateException("Compass HUD smoke requires Explorer's Compass and Nature's Compass");
    }

    String tick(Minecraft game, RoomClient rooms, PlaybackController player, HudSettings hud) throws Exception {
        var room = rooms.update().room();
        if (host) return host(game, rooms, room);
        if (room == null) {
            if (!rooms.update().invitations().isEmpty()) rooms.join(rooms.update().invitations().getFirst());
            return null;
        }
        if (player.state() != PlaybackController.State.PLAYING || player.track() == null) return null;
        if (!hudReady) {
            hud.reset();
            PlayerTheme.apply(HudSettings.Theme.ADAPTIVE);
            for (var part : HudSettings.Part.values()) hud.component(part).enabled(part == HudSettings.Part.COVER);
            var window = game.getWindow();
            hud.component(HudSettings.Part.COVER).position(COVER_X, COVER_Y, window.getGuiScaledWidth(), window.getGuiScaledHeight());
            game.setScreen(null);
            hudReady = true;
        }

        var test = CASES.get(caseIndex);
        if (!peerSays(test.name()) || !test.main().matches(game.player.getMainHandItem())
                || !test.off().matches(game.player.getOffhandItem())) return null;
        if (++renderTicks < 8) return null;
        checkFrame(game, test);
        Files.writeString(directory.resolve(MARKER), test.name());
        caseIndex++;
        renderTicks = 0;
        return caseIndex == CASES.size()
                ? "PASS: actual compass overlays keep their HUD space in both hands; music HUD visible when idle or put away"
                : null;
    }

    private String host(Minecraft game, RoomClient rooms, RoomSnapshot room) throws Exception {
        switch (setup) {
            case 0 -> { if (rooms.available()) { rooms.command(CREATE, "Compass HUD Smoke", 0); setup++; } return null; }
            case 1 -> {
                if (room != null && game.level.players().size() == 2) { rooms.command(INVITE, "RoomGuest", 0); setup++; }
                return null;
            }
            case 2 -> { if (room.members().size() == 2) { rooms.command(ADD, "", 42); setup++; } return null; }
            case 3 -> { if (!room.songs().isEmpty()) { rooms.command(PLAY, "", 0); setup++; } return null; }
        }
        if (caseIndex == CASES.size())
            return "PASS: synchronized both compass items and locating states on the real client while room playback continued";
        var test = CASES.get(caseIndex);
        if (!equipped) {
            var server = game.getSingleplayerServer();
            server.submit(() -> {
                var guest = server.getPlayerList().getPlayerByName("RoomGuest");
                guest.setItemInHand(InteractionHand.MAIN_HAND, test.main().stack());
                guest.setItemInHand(InteractionHand.OFF_HAND, test.off().stack());
                guest.containerMenu.broadcastChanges();
            }).get(5, TimeUnit.SECONDS);
            Files.writeString(directory.resolve(MARKER), test.name());
            equipped = true;
        } else if (peerSays(test.name())) {
            caseIndex++;
            equipped = false;
        }
        return null;
    }

    private void checkFrame(Minecraft game, Equipment test) throws Exception {
        int x = (int) ((COVER_X + 12) * game.getWindow().getGuiScale());
        int y = (int) ((COVER_Y + 12) * game.getWindow().getGuiScale());
        try (var frame = Screenshot.takeScreenshot(game.getMainRenderTarget())) {
            frame.writeToFile(directory.resolve("compass-hud-" + test.name() + ".png"));
            int pixel = frame.getPixelRGBA(x, y);
            if (caseIndex == 0) {
                if ((pixel & 0xff) >= 100 || (pixel >> 8 & 0xff) >= 100 || (pixel >> 16 & 0xff) >= 100)
                    throw new IllegalStateException("Music HUD cover was not visible in the baseline frame");
                coverPixel = pixel;
            }
            if ((pixel == coverPixel) != test.hudVisible())
                throw new IllegalStateException("Unexpected music HUD visibility for " + test.name());
        }
    }

    private boolean peerSays(String name) throws Exception {
        var marker = peer.resolve(MARKER);
        return Files.exists(marker) && Files.readString(marker).equals(name);
    }

    private record Equipment(String name, Held main, Held off, boolean hudVisible) {}
    private record Held(String mod, int state) {
        ItemStack stack() {
            if (mod.isEmpty()) return ItemStack.EMPTY;
            var stack = new ItemStack(BuiltInRegistries.ITEM.get(ResourceLocation.fromNamespaceAndPath(mod, mod)));
            if (state == 0) return stack;
            set(stack, "compass_state", state);
            set(stack, "found_x", 100);
            set(stack, "found_z", 100);
            set(stack, "search_radius", 96);
            set(stack, "display_coords", true);
            if (mod.equals(EXPLORER)) set(stack, "structure_id", "minecraft:village_plains");
            else set(stack, "biome_id", "minecraft:plains");
            return stack;
        }

        boolean matches(ItemStack stack) {
            if (mod.isEmpty()) return stack.isEmpty();
            if (!stack.getItemHolder().is(ResourceLocation.fromNamespaceAndPath(mod, mod))) return false;
            var value = stack.get(BuiltInRegistries.DATA_COMPONENT_TYPE.get(ResourceLocation.fromNamespaceAndPath(mod, "compass_state")));
            return state == 0 && value == null || Integer.valueOf(state).equals(value);
        }

        @SuppressWarnings("unchecked")
        private <T> void set(ItemStack stack, String key, T value) {
            stack.set((DataComponentType<T>) BuiltInRegistries.DATA_COMPONENT_TYPE.get(ResourceLocation.fromNamespaceAndPath(mod, key)), value);
        }
    }
}
