package dev.modernmusic.smoke;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.ftb.mods.ftbteams.api.FTBTeamsAPI;
import dev.ftb.mods.ftbteams.data.PartyTeam;
import dev.modernmusic.ModernMusic;
import dev.modernmusic.client.RoomClient;
import dev.modernmusic.network.RoomNetwork;
import dev.modernmusic.room.RoomSnapshot;
import dev.modernmusic.room.TeamStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.world.level.storage.LevelResource;
import static dev.modernmusic.room.RoomCommand.Action.*;

/** Stop and reopen the same integrated world; both real players must explicitly rejoin FTB listening. */
final class FtbRestartScenario {
    private static final String MARKER = "ftb-stage.txt";
    private final boolean host;
    private final Path directory, peer;
    private int stage;
    private long nextLog;
    private Path world;
    private IntegratedServer previousServer;
    private RoomSnapshot beforeRestart;

    FtbRestartScenario(boolean host, Path directory, Path peer) {
        this.host = host;
        this.directory = directory;
        this.peer = peer;
    }

    String tick(Minecraft game, RoomClient rooms) throws Exception {
        var room = rooms.update().room();
        if (RoomNetwork.now() >= nextLog) {
            nextLog = RoomNetwork.now() + 10_000;
            ModernMusic.LOGGER.info("FTB restart {} stage={} team={} room={} message={}", host ? "host" : "guest",
                    stage, rooms.update().team().state(), room == null ? "none" : room.state(), rooms.message());
        }
        return host ? host(game, rooms, room) : guest(game, rooms, room);
    }

    private String host(Minecraft game, RoomClient rooms, RoomSnapshot room) throws Exception {
        switch (stage) {
            case 0 -> {
                if (!peerSays("connected") || rooms.update().team().state() != TeamStatus.State.NO_PARTY) return null;
                var ownerId = game.player.getUUID();
                var server = game.getSingleplayerServer();
                server.submit(() -> {
                    var owner = server.getPlayerList().getPlayer(ownerId);
                    var guest = server.getPlayerList().getPlayerByName("RoomGuest");
                    check(guest != null, "Guest is not connected to the fixture world");
                    try {
                        var party = (PartyTeam) FTBTeamsAPI.api().getManager().createPartyTeam(owner, "FTB Restart Smoke", null, null);
                        party.invite(owner, List.of(guest.getGameProfile()));
                        party.join(guest);
                    } catch (CommandSyntaxException failure) {
                        throw new IllegalStateException("Cannot create the FTB restart fixture party", failure);
                    }
                }).get(5, TimeUnit.SECONDS);
                stage++;
            }
            case 1 -> { if (teamReady(rooms)) { rooms.joinTeam(); stage++; } }
            case 2 -> { if (room != null && room.members().size() == 2) { rooms.command(ADD, "", 42); stage++; } }
            case 3 -> { if (room.songs().size() == 1) { rooms.command(ADD, "", 43); stage++; } }
            case 4 -> { if (room.songs().size() == 2) { rooms.command(DJ, "RoomGuest", 1); stage++; } }
            case 5 -> { if (peerSays("granted")) { rooms.command(PLAY, "", 1); stage++; } }
            case 6 -> {
                if (room.state() != RoomSnapshot.State.PLAYING || room.index() != 1) return null;
                signal("stop-world");
                stage++;
            }
            case 7 -> {
                if (!peerSays("disconnected") || room.members().size() != 1) return null;
                previousServer = game.getSingleplayerServer();
                world = worldPath(previousServer);
                stage++;
                disconnect(game, rooms);
            }
            case 8 -> {
                if (game.level != null || game.getSingleplayerServer() != null || !(game.screen instanceof TitleScreen)) return null;
                stage++;
                game.createWorldOpenFlows().openWorld(world.getFileName().toString(), () -> game.setScreen(new TitleScreen()));
            }
            case 9 -> {
                if (game.level == null || game.getOverlay() != null || !teamReady(rooms)) return null;
                var server = game.getSingleplayerServer();
                check(server != previousServer && world.equals(worldPath(server)), "Integrated server did not reopen the original world");
                check(room == null, "Host automatically rejoined a room after restart");
                RoomNetworkSmoke.startLoopback(server, false);
                signal("restarted");
                stage++;
            }
            case 10 -> {
                if (peerSays("verified")) return "PASS: stopped and reopened the same Minecraft world; FTB guest reconnected and played the saved queue using the restored DJ grant";
            }
            default -> throw new IllegalStateException("Unexpected FTB restart host stage " + stage);
        }
        return null;
    }

    private String guest(Minecraft game, RoomClient rooms, RoomSnapshot room) throws Exception {
        switch (stage) {
            case 0 -> {
                if (!rooms.available() || rooms.update().team().state() != TeamStatus.State.NO_PARTY) return null;
                signal("connected");
                stage++;
            }
            case 1 -> { if (teamReady(rooms)) { rooms.joinTeam(); stage++; } }
            case 2 -> {
                if (room == null || !room.canControl(game.player.getUUID())) return null;
                signal("granted");
                stage++;
            }
            case 3 -> {
                if (!peerSays("stop-world") || room.state() != RoomSnapshot.State.PLAYING) return null;
                beforeRestart = room;
                stage++;
                disconnect(game, rooms);
                signal("disconnected");
            }
            case 4 -> {
                if (!peerSays("restarted")) return null;
                stage++;
                RoomNetworkSmoke.connectGuest(game);
            }
            case 5 -> {
                check(!(game.screen instanceof DisconnectedScreen), "Guest reconnect failed after world restart");
                if (game.player == null || !teamReady(rooms)) return null;
                check(room == null, "Guest automatically rejoined FTB listening after reconnect");
                rooms.joinTeam();
                stage++;
            }
            case 6 -> {
                if (room == null) return null;
                var player = game.player.getUUID();
                check(room.isTeamRoom() && room.teamId().equals(beforeRestart.teamId()) && !room.epoch().equals(beforeRestart.epoch()),
                        "Guest joined an unexpected team or server session");
                check(room.members().size() == 1 && room.owner().equals(beforeRestart.owner()), "Active membership or FTB ownership was incorrect on restart");
                check(room.canControl(player) && room.canRequest(player) && !room.canManage(player), "Original DJ grant did not restore correctly");
                check(room.songs().equals(List.of("42", "43")) && room.index() == 1 && room.state() == RoomSnapshot.State.STOPPED,
                        "Queue, selected track or initial playback state was incorrect after restart");
                rooms.command(PLAY, "", 1);
                stage++;
            }
            case 7 -> {
                if (room.state() != RoomSnapshot.State.PLAYING) return null;
                signal("verified");
                return "PASS: reconnected over TCP after a same-world restart, rejoined the original FTB team, recovered the queue and DJ grant, and controlled playback";
            }
            default -> throw new IllegalStateException("Unexpected FTB restart guest stage " + stage);
        }
        return null;
    }

    private static boolean teamReady(RoomClient rooms) {
        return rooms.available() && rooms.update().team().state() == TeamStatus.State.READY;
    }

    private static Path worldPath(IntegratedServer server) {
        return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }

    private static void disconnect(Minecraft game, RoomClient rooms) {
        game.level.disconnect();
        game.disconnect(new TitleScreen());
        game.setScreen(new TitleScreen());
        rooms.disconnect();
    }

    private void signal(String value) throws Exception {
        Files.writeString(directory.resolve(MARKER), value);
    }

    private boolean peerSays(String value) throws Exception {
        var marker = peer.resolve(MARKER);
        return Files.exists(marker) && Files.readString(marker).equals(value);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
