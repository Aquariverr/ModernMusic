package dev.modernmusic.smoke;

import dev.modernmusic.client.*;
import dev.modernmusic.room.*;
import java.nio.file.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import static dev.modernmusic.room.RoomCommand.Action.*;

/** Public-room authorization and timing over real client connections. */
final class PublicRoomScenario {
    private final boolean host;
    private final Path peer;
    private boolean joined, controllerLeft;
    private int stage;
    private final Set<Integer> timedTracks = new HashSet<>();
    PublicRoomScenario(boolean host, Path peer) { this.host = host; this.peer = peer; }

    String tick(Minecraft game, RoomClient rooms, PlaybackController player) throws Exception {
        if (!joined) {
            joined = joinPublicRoom(rooms);
            return null;
        }
        var room = rooms.update().room();
        if (host && stage == 9) {
            var result = peer.resolve("room-result.txt");
            return Files.exists(result) && Files.readString(result).startsWith("PASS:")
                    ? "PASS: public requester can add after rejoin; kick clears the grant; room advances with last OP muted and after OP leaves" : null;
        }
        if (room != null && !room.isPublicRoom()) throw new AssertionError("Joined the wrong room");
        if (player.state() == PlaybackController.State.ERROR) throw new AssertionError(player.message());
        UUID playerId = game.player.getUUID();
        if (!host && stage < 4) {
            switch (stage) {
                case 0 -> {
                    if (room == null || !room.canRequest(playerId)) return null;
                    if (room.canControl(playerId)) throw new AssertionError("Requester unexpectedly received control permission");
                    rooms.command(LEAVE, "", 0); stage++;
                }
                case 1, 3 -> { if (room == null && joinPublicRoom(rooms)) stage++; }
                case 2 -> {
                    if (room == null) return null;
                    if (!room.canRequest(playerId) || room.canControl(playerId))
                        throw new AssertionError("Requester permissions changed after rejoining the public room");
                    rooms.command(ADD, "", 41); stage++;
                }
                default -> { }
            }
            return null;
        }
        if (room == null) return null;
        if (host) {
            switch (stage) {
                case 0 -> {
                    if (room.members().size() != 2) return null;
                    if (!room.canManage(playerId)) throw new AssertionError("Host must be OP");
                    if (!room.songs().isEmpty()) rooms.command(CLEAR, "", 0);
                    stage++;
                }
                case 1 -> {
                    if (room.songs().isEmpty()) { rooms.command(REQUESTER, guest(room, playerId).name(), 1); stage++; }
                }
                case 2 -> {
                    if (room.songs().equals(List.of("41"))) { rooms.command(KICK, guest(room, playerId).name(), 0); stage++; }
                }
                case 3 -> {
                    if (room.members().size() != 2 || room.canRequest(guest(room, playerId).id())) return null;
                    rooms.command(CLEAR, "", 0); stage++;
                }
                case 4 -> { if (room.songs().isEmpty()) { rooms.command(ADD, "", 42); stage++; } }
                case 5 -> { if (room.songs().size() == 1) { rooms.command(ADD, "", 43); stage++; } }
                case 6 -> { if (room.songs().size() == 2) { rooms.command(ADD, "", 44); stage++; } }
                case 7 -> {
                    if (room.songs().size() != 3) return null;
                    rooms.toggleListening(); rooms.command(PLAY, "", 0); stage++;
                }
                case 8 -> {
                    if (rooms.listening() || player.roomDurationMs() != 0) throw new AssertionError("Muted host retained decoded timing");
                    if (room.index() == 1 && room.durationMs() > 0) { rooms.command(LEAVE, "", 0); stage++; }
                }
                default -> { }
            }
        } else {
            if (room.canControl(playerId) || room.canRequest(playerId))
                throw new AssertionError("Kicked listener retained control or request permissions after rejoining");
            if (room.state() == RoomSnapshot.State.PLAYING && room.durationMs() > 0 && player.roomDurationMs() > 0) {
                if (room.durationMs() != player.roomDurationMs()) throw new AssertionError("Server did not use decoded duration");
                timedTracks.add(room.index());
                if (room.index() == 2 && room.members().size() == 1) controllerLeft = true;
            }
            if (controllerLeft && timedTracks.size() == 3 && room.state() == RoomSnapshot.State.STOPPED)
                return "PASS: requester added after public room rejoin, kick revoked access grants, listener decoded/reported all three tracks and auto-next/stop after last OP muted/left";
        }
        return null;
    }

    private static boolean joinPublicRoom(RoomClient rooms) {
        var entry = rooms.update().savedRooms().stream().filter(RoomUpdate.SavedRoom::isPublicRoom).findFirst();
        if (entry.isEmpty()) return false;
        rooms.join(entry.get());
        return true;
    }

    private static RoomSnapshot.Member guest(RoomSnapshot room, UUID host) {
        return room.members().stream().filter(member -> !member.id().equals(host)).findFirst().orElseThrow();
    }
}
