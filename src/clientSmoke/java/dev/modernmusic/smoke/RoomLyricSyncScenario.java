package dev.modernmusic.smoke;

import dev.modernmusic.client.HudSettings;
import dev.modernmusic.client.PlaybackController;
import dev.modernmusic.client.RoomClient;
import dev.modernmusic.client.audio.AudioOutput;
import dev.modernmusic.client.ui.LyricWindow;
import dev.modernmusic.client.ui.UiFont;
import dev.modernmusic.domain.Lyrics;
import dev.modernmusic.domain.SongId;
import dev.modernmusic.network.RoomNetwork;
import dev.modernmusic.room.RoomSnapshot;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.ToLongFunction;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.GuiGraphics;
import static dev.modernmusic.room.RoomCommand.Action.*;

/** Actual two-client HUD lyrics against Java Sound's played-frame clock and the server timeline. */
final class RoomLyricSyncScenario {
    private static final long CUE_MS = 750, FORWARD_MS = 12_375, BACK_MS = 4_375, PLAYING_SEEK_MS = 20_625;
    private static final String ACK = "room-hud-action.txt";
    private final boolean host;
    private final Path directory, peer;
    private final List<Sample> samples = new ArrayList<>();
    private Stage stage = Stage.LATE_JOIN;
    private long deadline = RoomNetwork.now() + 60_000;
    private long firstFrameAt, pausePosition, previousCue = -1, initialJoinError = -1;
    private int setup, frames, transitions;
    private boolean initialized, phaseChecked;
    private LyricRenderProbe.Frame latest, checked;

    private record Sample(Stage stage, SongId track, long deviceMs, long serverMs, long lyricMs, boolean transition) {
        long deviceLag() { return serverMs - deviceMs; }
        long clockError() { return Math.abs(deviceLag()); }
        long cueDelay() { return deviceMs - lyricMs; }
        long cueServerError() { return Math.abs(serverMs - lyricMs); }
        String csv() { return stage + "," + track + "," + deviceMs + "," + serverMs + "," + lyricMs + "," + transition; }
    }

    private enum Stage {
        LATE_JOIN(false, 0, 0, 3), PAUSE(true, 0, -1, 0), FORWARD(true, 0, FORWARD_MS, 0),
        BACK(true, 0, BACK_MS, 0), RESUME(false, 0, BACK_MS, 3), PLAYING_SEEK(false, 0, PLAYING_SEEK_MS, 3),
        NEXT_TRACK(false, 1, 0, 3);

        final boolean paused;
        final int index, transitions;
        final long seekPosition;

        Stage(boolean paused, int index, long seekPosition, int transitions) {
            this.paused = paused; this.index = index; this.seekPosition = seekPosition; this.transitions = transitions;
        }

        boolean matches(RoomSnapshot room) {
            return room.index() == index && room.state() == (paused ? RoomSnapshot.State.PAUSED : RoomSnapshot.State.PLAYING)
                    && (seekPosition < 0 || room.positionMs() == seekPosition);
        }
    }

    RoomLyricSyncScenario(boolean host, Path directory, Path peer) {
        this.host = host; this.directory = directory; this.peer = peer;
    }

    static Lyrics lyrics(SongId song) {
        var lines = new StringBuilder(); var translations = new StringBuilder();
        for (int index = 0; index < 100; index++) {
            long ms = index * CUE_MS;
            String tag = String.format(Locale.ROOT, "[%02d:%02d.%03d]", ms / 60_000, ms / 1000 % 60, ms % 1000);
            lines.append(tag).append(cue(song, index)).append('\n');
            translations.append(tag).append(translation(song, index)).append('\n');
        }
        return Lyrics.parse(lines.toString(), translations.toString());
    }

    private static String cue(SongId song, long index) { return "Track " + song + " cue " + index; }
    private static String translation(SongId song, long index) { return "Translation " + song + " cue " + index; }

    void render(GuiGraphics graphics, PlaybackController player, HudSettings hud) {
        if (initialized) latest = LyricRenderProbe.render(graphics, player, hud);
    }

    String tick(Minecraft game, RoomClient rooms, PlaybackController player, HudSettings hud) throws Exception {
        if (!initialized) {
            UiFont.smooth(false);
            fixtureHud(hud);
            game.setScreen(null);
            initialized = true;
        }
        if (player.state() == PlaybackController.State.ERROR) throw new IllegalStateException(player.message());
        var room = rooms.update().room();
        if (RoomNetwork.now() > deadline) throw new IllegalStateException("Lyric phase timeout " + stage
                + " setup=" + setup + " frames=" + frames + " room=" + (room == null ? null : room.state() + "/" + room.positionMs())
                + " audio=" + player.audio());
        if (host && setup < 5) {
            setupRoom(game, rooms, room, player);
            return null;
        }
        if (room == null) {
            if (!host && !rooms.update().invitations().isEmpty()) rooms.join(rooms.update().invitations().getFirst());
            return null;
        }
        if (!phaseChecked && (room.members().size() != 2 || !stage.matches(room))) return null;

        if (!phaseChecked && verifyFrame(room, player.lyrics())) {
            phaseChecked = true;
            writeTelemetry();
            if (stage == Stage.LATE_JOIN || stage == Stage.FORWARD || stage == Stage.NEXT_TRACK)
                try (var image = Screenshot.takeScreenshot(game.getMainRenderTarget())) {
                    image.writeToFile(directory.resolve("room-lyric-" + stage.name().toLowerCase(Locale.ROOT) + ".png"));
                }
            if (!host || stage == Stage.NEXT_TRACK) Files.writeString(directory.resolve(ACK), stage.name());
        }
        if (!phaseChecked || host && !acknowledged()) return null;
        if (stage == Stage.NEXT_TRACK && !finishedTogether()) return null;
        return nextPhase(rooms);
    }

    private static void fixtureHud(HudSettings hud) {
        hud.reset();
        for (var part : HudSettings.Part.values()) hud.component(part).enabled(part == HudSettings.Part.LYRICS);
    }

    private void setupRoom(Minecraft game, RoomClient rooms, RoomSnapshot room, PlaybackController player) {
        if (setup == 0 && rooms.available()) { rooms.command(CREATE, "Lyric Clock Smoke", 0); setup++; return; }
        if (room == null) return;
        if (setup == 1) { rooms.command(ADD, "", 42); setup++; }
        else if (setup == 2 && room.songs().size() == 1) { rooms.command(ADD, "", 43); setup++; }
        else if (setup == 3 && room.songs().size() == 2) { rooms.command(PLAY, "", 0); setup++; }
        else if (setup == 4 && player.audio().positionMs() >= 2_500) {
            var guest = game.level.players().stream().filter(p -> !p.getUUID().equals(game.player.getUUID())).findFirst();
            if (guest.isPresent()) {
                rooms.command(INVITE, guest.get().getGameProfile().getName(), 0); setup++;
                deadline = RoomNetwork.now() + 20_000;
            }
        }
    }

    private boolean verifyFrame(RoomSnapshot room, Lyrics lyrics) {
        var frame = latest;
        if (frame == null || frame == checked || lyrics.lines().isEmpty()) return false;
        checked = frame;
        var state = stage.paused ? AudioOutput.State.PAUSED : AudioOutput.State.PLAYING;
        if (frame.track().value() != 42 + stage.index || frame.before().state() != state || frame.after().state() != state
                || !stage.paused && frame.timeMs() < room.anchorMs() + 100) return false;

        long server = room.positionAt(frame.timeMs()), position = frame.before().positionMs();
        if (!host && stage == Stage.LATE_JOIN && initialJoinError < 0) {
            initialJoinError = Math.abs(server - position);
            require(position > 2_000 && initialJoinError <= 350, "Late join started at " + position + " ms, room at " + server + " ms");
        }
        if (firstFrameAt == 0) firstFrameAt = frame.timeMs();
        if (frame.timeMs() - firstFrameAt < 250) return false;

        if (stage.paused) {
            require(Math.abs(server - position) <= 100, "Paused/seek PCM position " + position + " ms, room at " + server + " ms");
            if (frames == 0) pausePosition = position;
            require(Math.abs(pausePosition - position) <= 30, "Paused lyrics clock moved " + (position - pausePosition) + " ms");
        }
        // The audio worker can publish a new timestamp while this render is in progress.
        long index = position / CUE_MS;
        if (!frame.text().equals(List.of(cue(frame.track(), index), translation(frame.track(), index)))) {
            position = frame.after().positionMs();
            index = position / CUE_MS;
            require(frame.text().equals(List.of(cue(frame.track(), index), translation(frame.track(), index))),
                    "HUD drew " + frame.text() + " at device position " + frame.before().positionMs() + "–" + position + " ms");
        }
        var playerScreenRows = LyricWindow.rows(lyrics, position, 4).stream().filter(LyricWindow.Row::current)
                .map(LyricWindow.Row::text).toList();
        require(playerScreenRows.equals(frame.text()), "Player lyric window disagreed with rendered HUD at " + position + " ms");
        boolean transition = !stage.paused && previousCue >= 0 && index == previousCue + 1;
        if (transition) transitions++;
        samples.add(new Sample(stage, frame.track(), position, server, index * CUE_MS, transition));
        previousCue = index;
        frames++;
        return stage.paused ? frames >= 16 && frame.timeMs() - firstFrameAt >= 850 : frames >= 30 && transitions >= stage.transitions;
    }

    private boolean acknowledged() throws java.io.IOException {
        var marker = peer.resolve(ACK);
        return Files.isRegularFile(marker) && Files.readString(marker).equals(stage.name());
    }

    private boolean finishedTogether() throws java.io.IOException {
        if (!host) return acknowledged();
        var result = peer.resolve("room-result.txt");
        return Files.isRegularFile(result) && Files.readString(result).startsWith("PASS:");
    }

    private String nextPhase(RoomClient rooms) throws java.io.IOException {
        if (stage == Stage.NEXT_TRACK) {
            var cues = samples.stream().filter(Sample::transition).toList();
            long cueDelay = p95(cues, Sample::cueDelay);
            require(cueDelay <= 150, "HUD cue lagged the local audio device by P95 " + cueDelay + " ms");
            return "PASS: " + (host ? "host" : "guest") + " rendered lyrics matched local PCM, "
                    + timing(samples)
                    + (!host ? ", initial late-join error=" + initialJoinError + " ms" : "");
        }
        if (host) switch (stage) {
            case LATE_JOIN, BACK -> rooms.command(PAUSE, "", 0);
            case PAUSE -> rooms.command(SEEK, "", FORWARD_MS);
            case FORWARD -> rooms.command(SEEK, "", BACK_MS);
            case RESUME -> rooms.command(SEEK, "", PLAYING_SEEK_MS);
            case PLAYING_SEEK -> rooms.command(NEXT, "", 0);
            case NEXT_TRACK -> throw new IllegalStateException();
        }
        stage = Stage.values()[stage.ordinal() + 1];
        deadline = RoomNetwork.now() + 20_000;
        frames = transitions = 0; firstFrameAt = 0; previousCue = -1; phaseChecked = false;
        return null;
    }

    private void writeTelemetry() throws java.io.IOException {
        var csv = new ArrayList<>(List.of("phase,track,device_ms,server_ms,lyric_ms,transition"));
        samples.stream().map(Sample::csv).forEach(csv::add);
        Files.write(directory.resolve("room-lyric-samples.csv"), csv);
        var summary = new ArrayList<String>();
        if (!host) summary.add("Initial late-join device/server error=" + initialJoinError + " ms");
        for (Stage phase : Stage.values()) {
            var phaseSamples = samples.stream().filter(sample -> sample.stage == phase).toList();
            if (!phaseSamples.isEmpty()) summary.add(phase + " " + timing(phaseSamples));
        }
        summary.add("TOTAL " + timing(samples));
        Files.write(directory.resolve("room-lyric-summary.txt"), summary);
    }

    private static String timing(List<Sample> samples) {
        var cues = samples.stream().filter(Sample::transition).toList();
        var lag = samples.stream().mapToLong(Sample::deviceLag).summaryStatistics();
        long drift = p95(samples, Sample::clockError);
        long serverCue = cues.isEmpty() ? 0 : p95(cues, Sample::cueServerError);
        return samples.size() + " frames, " + cues.size() + " cue transitions, P95 device/server=" + drift
                + " ms, signed device lag=" + lag.getMin() + " to " + lag.getMax() + " ms"
                + (cues.isEmpty() ? "" : ", P95 HUD cue/device=" + p95(cues, Sample::cueDelay) + " ms, HUD cue/server=" + serverCue + " ms")
                + (drift > 120 || serverCue > 200 ? " [ROOM DRIFT EXCEEDED diagnostic thresholds]" : "");
    }

    private static long p95(List<Sample> samples, ToLongFunction<Sample> value) {
        var ordered = samples.stream().mapToLong(value).sorted().toArray();
        return ordered[(ordered.length * 95 + 99) / 100 - 1];
    }

    private void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(stage + " " + message);
    }
}
