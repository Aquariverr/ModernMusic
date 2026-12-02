package dev.modernmusic.smoke;

import dev.modernmusic.ModernMusic;
import dev.modernmusic.client.PlaybackController;
import dev.modernmusic.client.RoomClient;
import dev.modernmusic.client.ui.PlayerScreen;
import dev.modernmusic.client.ui.RoomScreen;
import dev.modernmusic.domain.SongId;
import dev.modernmusic.provider.netease.NeteaseMusicProvider;
import dev.modernmusic.room.RoomSnapshot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.lwjgl.glfw.GLFW;
import static dev.modernmusic.room.RoomCommand.Action.*;

/** Production import widgets and NetEase JSON adapter over an actual two-player room connection. */
final class AlbumImportScenario {
    private static final String PERSONAL_LINK = "https://music.163.com/album?id=7001";
    private static final String ROOM_LINK = "https://music.163.com/#/album?id=7001";
    private static final List<SongId> PERSONAL_TRACKS = List.of(new SongId(40), new SongId(42), new SongId(43), new SongId(44));
    private static final List<String> ROOM_TRACKS = List.of("42", "43", "44");
    private final boolean host;
    private final Path directory, peer;
    private int stage;
    private int loggedStage = -1;
    private int resultFrames;
    private String guest;

    AlbumImportScenario(boolean host, Path directory, Path peer) {
        this.host = host;
        this.directory = directory;
        this.peer = peer;
    }

    static NeteaseMusicProvider provider() {
        return new NeteaseMusicProvider((uri, maxBytes) -> {
            check("music.163.com".equals(uri.getHost()) && "/api/v1/album/7001".equals(uri.getPath()), "Unexpected test album request: " + uri);
            return """
                    {"code":200,"album":{"id":7001,"name":"专辑导入测试","size":3},"songs":[
                    {"id":42,"name":"专辑第一首","ar":[{"name":"测试歌手"}],"dt":230000},
                    {"id":43,"name":"专辑第二首","ar":[{"name":"测试歌手"}],"dt":230000},
                    {"id":44,"name":"专辑第三首","ar":[{"name":"测试歌手"}],"dt":230000}
                    ]}
                    """.getBytes(StandardCharsets.UTF_8);
        }, Clock.systemUTC());
    }

    String tick(Minecraft game, RoomClient rooms, PlaybackController player) throws IOException {
        if (loggedStage != stage) {
            loggedStage = stage;
            ModernMusic.LOGGER.info("NetEase album smoke {} stage={}", host ? "host" : "guest", stage);
        }
        if (player.state() == PlaybackController.State.ERROR) throw new IllegalStateException(player.message());
        var room = rooms.update().room();
        return host ? host(game, rooms, room) : guest(game, rooms, player, room);
    }

    private String host(Minecraft game, RoomClient rooms, RoomSnapshot room) throws IOException {
        switch (stage) {
            case 0 -> {
                if (!rooms.available()) return null;
                rooms.command(CREATE, "NetEase album smoke", 0); stage++;
            }
            case 1 -> {
                if (room == null) return null;
                rooms.command(ADD, "", 42); stage++;
            }
            case 2 -> {
                if (!room.songs().equals(List.of("42"))) return null;
                var other = game.level.players().stream().filter(player -> !player.getUUID().equals(game.player.getUUID())).findFirst();
                if (other.isEmpty()) return null;
                guest = other.get().getGameProfile().getName();
                rooms.command(INVITE, guest, 0); stage++;
            }
            case 3 -> {
                if (room.members().size() != 2 || !Files.isRegularFile(peer.resolve("room-import.txt"))) return null;
                rooms.command(REQUESTER, guest, 1); stage++;
            }
            case 4 -> {
                Path result = peer.resolve("room-result.txt");
                if (!Files.isRegularFile(result) || !Files.readString(result).startsWith("PASS:")) return null;
                check(room.songs().equals(ROOM_TRACKS), "Server room queue lost album order or duplicated its existing song");
                return "PASS: real host received the album in server queue order after granting the requester role";
            }
        }
        return null;
    }

    private String guest(Minecraft game, RoomClient rooms, PlaybackController player, RoomSnapshot room) throws IOException {
        switch (stage) {
            case 0 -> {
                check(game.screen instanceof PlayerScreen, "Personal music screen missing");
                player.personalQueue().add(new SongId(40));
                input(game).setValue(PERSONAL_LINK);
                submit(game); stage++;
            }
            case 1 -> {
                if (player.importing() || ++resultFrames < 8) return null;
                check(player.queue().entries().equals(PERSONAL_TRACKS), "Personal album import order: " + player.importMessage());
                check(player.importedCount() == 3 && player.importTotal() == 3 && player.importSkipped() == 0,
                        "Unexpected personal album counts");
                var last = player.track(new SongId(44));
                check(last != null && last.title().equals("专辑第三首"), "Album metadata did not reach the personal queue");
                capture(game, "album-personal.png"); resultFrames = 0; stage++;
            }
            case 2 -> {
                if (rooms.update().invitations().isEmpty()) return null;
                rooms.join(rooms.update().invitations().getFirst()); stage++;
            }
            case 3 -> {
                if (room == null) return null;
                game.setScreen(new RoomScreen(null, rooms));
                input(game).setValue(ROOM_LINK);
                game.screen.tick();
                check(!addButton(game).active && !rooms.canRequest(), "Listener was allowed to import an album");
                Files.writeString(directory.resolve("room-import.txt"), "Waiting for requester grant\n"); stage++;
            }
            case 4 -> {
                if (!rooms.canRequest()) return null;
                check(!room.canControl(game.player.getUUID()), "Requester was given playback control");
                submit(game); stage++;
            }
            case 5 -> {
                if (player.importing() || ++resultFrames < 8) return null;
                check(room.songs().equals(ROOM_TRACKS), "Shared album import order: " + player.importMessage());
                check(room.state() == RoomSnapshot.State.STOPPED, "Album import changed shared playback state");
                check(player.importedCount() == 2 && player.importTotal() == 3 && player.importSkipped() == 1,
                        "Shared album did not count the existing song as a duplicate");
                check(player.personalQueue().entries().equals(PERSONAL_TRACKS), "Shared album changed the personal queue");
                capture(game, "album-group.png");
                game.setScreen(new PlayerScreen(null, player));
                var draft = input(game);
                draft.setValue(PERSONAL_LINK);
                game.screen.setFocused(draft);
                draft.setFocused(true);
                check(game.screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0) && input(game).getValue().isEmpty(),
                        "Enter did not submit the personal album while in the room");
                stage++;
            }
            case 6 -> {
                if (player.importing()) return null;
                check(player.importedCount() == 0 && player.importTotal() == 3 && player.importSkipped() == 3,
                        "Unexpected personal album duplicate counts while in the room");
                check(player.personalQueue().entries().equals(PERSONAL_TRACKS) && room.songs().equals(ROOM_TRACKS),
                        "Personal album changed the active shared queue or duplicated a personal song");
                return "PASS: real personal/room Add and Enter accepted NetEase album URLs, decoded fixture metadata, respected requester permission, and preserved queue isolation, order and duplicate counts";
            }
        }
        return null;
    }

    private static EditBox input(Minecraft game) {
        return game.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast).findFirst().orElseThrow();
    }

    private static AbstractWidget addButton(Minecraft game) {
        return game.screen.children().stream().filter(AbstractWidget.class::isInstance).map(AbstractWidget.class::cast)
                .filter(widget -> widget.getMessage().getContents() instanceof TranslatableContents text
                        && (text.getKey().equals("modernmusic.add") || text.getKey().equals("modernmusic.playlist.import")))
                .findFirst().orElseThrow();
    }

    private static void submit(Minecraft game) {
        game.screen.tick();
        var add = addButton(game);
        check(add.active && add.mouseClicked(add.getX() + add.getWidth() / 2.0, add.getY() + add.getHeight() / 2.0, 0),
                "Album Add widget was not active");
        check(input(game).getValue().isEmpty(), "Album URL was not accepted by the Add widget");
    }

    private void capture(Minecraft game, String name) throws IOException {
        try (var frame = Screenshot.takeScreenshot(game.getMainRenderTarget())) {
            frame.writeToFile(directory.resolve(name));
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
