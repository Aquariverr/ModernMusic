package dev.modernmusic.smoke;

import dev.modernmusic.ModernMusic;
import dev.modernmusic.client.HudSettings;
import dev.modernmusic.client.PlaybackController;
import dev.modernmusic.client.audio.AudioOutput;
import dev.modernmusic.client.ui.PlayerScreen;
import dev.modernmusic.client.ui.UiFont;
import dev.modernmusic.domain.Lyrics;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.GuiGraphics;

/** Known LRC cues on the real local JavaSound playback clock. */
final class SoloLyricsScenario {
    private static final long[] CUE_MS = {400, 1250, 2250, 3300, 4550, 5700};
    private static final String[] CUES = {"Intro at 0.400", "Verse at 1.250", "Chorus at 2.250",
            "Bridge at 3.300", "Refrain at 4.550", "Outro at 5.700"};
    private static final String[] TRANSLATIONS = {"序曲", "主歌", "副歌", "桥段", "间奏", "尾声"};
    static final Lyrics LYRICS = Lyrics.parse("""
            [offset:+100]
            [00:00.30]Intro at 0.400
            [00:01.15]Verse at 1.250
            [00:02.15]Chorus at 2.250
            [00:03.20]Bridge at 3.300
            [00:04.45]Refrain at 4.550
            [00:05.60]Outro at 5.700
            """, """
            [00:00.400]序曲
            [00:01.250]主歌
            [00:02.250]副歌
            [00:03.300]桥段
            [00:04.550]间奏
            [00:05.700]尾声
            """);
    private final Path directory;
    private final HudSettings hud;
    private final long[] initialLagMs = {-1, -1, -1};
    private int phase, latestCue = -2, screenTicks;
    private long pausePosition = -1, pauseStarted, resumeLagMs = -1;
    private IllegalStateException renderFailure;

    SoloLyricsScenario(Path directory) {
        this.directory = directory;
        hud = new HudSettings(directory.resolve("solo-lyrics-fixture.json"));
        hud.enabled(true);
        for (var part : HudSettings.Part.values()) hud.component(part).enabled(part == HudSettings.Part.LYRICS);
        UiFont.smooth(false);
    }

    void render(GuiGraphics graphics, PlaybackController player) {
        if (renderFailure != null || player.lyrics().lines().isEmpty()) return;
        var frame = LyricRenderProbe.render(graphics, player, hud);
        if (frame == null || frame.text().isEmpty()) return;
        latestCue = observedCue(frame.text());
        if (!matches(frame.text(), cueAt(frame.before().positionMs())) && !matches(frame.text(), cueAt(frame.after().positionMs()))) {
            renderFailure = new IllegalStateException("Rendered " + frame.text() + " at audio "
                    + frame.before().positionMs() + "–" + frame.after().positionMs() + "ms");
            return;
        }
        if (latestCue < 0) return;
        long lagMs = frame.after().positionMs() - CUE_MS[latestCue];
        if (phase == 0 && latestCue < initialLagMs.length && initialLagMs[latestCue] < 0) initialLagMs[latestCue] = lagMs;
        if (phase == 5 && latestCue == 1 && resumeLagMs < 0) resumeLagMs = lagMs;
    }

    String tick(Minecraft game, PlaybackController player) throws Exception {
        if (renderFailure != null) throw renderFailure;
        check(game.getSingleplayerServer() != null && !player.shared(), "Fixture must play in a local world");
        var audio = player.audio();
        long position = audio.positionMs();
        switch (phase) {
            case 0 -> {
                if (audio.state() != AudioOutput.State.PLAYING || position < 2700 || latestCue != 2) return null;
                check(audio.durationMs() > 8000 && audio.durationMs() < 8500, "Wrong decoded MP3 duration");
                check(Arrays.stream(initialLagMs).allMatch(lag -> lag >= 0 && lag <= 120), "Initial HUD change lag " + Arrays.toString(initialLagMs));
                capture(game, "solo-lyrics-hud-playing.png", position);
                player.togglePause(); phase++;
            }
            case 1 -> {
                if (audio.state() != AudioOutput.State.PAUSED) return null;
                if (pausePosition < 0) { pausePosition = position; pauseStarted = System.nanoTime(); }
                if (System.nanoTime() - pauseStarted < 650_000_000L) return null;
                check(Math.abs(position - pausePosition) <= 20 && latestCue == 2, "Paused audio or lyric advanced");
                game.setScreen(new PlayerScreen(null, player)); phase++;
            }
            case 2 -> {
                if (++screenTicks < 8) return null;
                check(Math.abs(position - pausePosition) <= 20, "Player screen advanced paused audio");
                capture(game, "solo-lyrics-paused-player.png", position);
                game.setScreen(null); player.seek(4800); phase++;
            }
            case 3 -> {
                if (audio.state() != AudioOutput.State.PAUSED || Math.abs(position - 4800) > 25 || latestCue != 4) return null;
                capture(game, "solo-lyrics-hud-seek-forward.png", position);
                player.seek(700); phase++;
            }
            case 4 -> {
                if (audio.state() != AudioOutput.State.PAUSED || Math.abs(position - 700) > 25 || latestCue != 0) return null;
                capture(game, "solo-lyrics-hud-seek-back.png", position);
                player.togglePause(); phase++;
            }
            case 5 -> {
                if (audio.state() != AudioOutput.State.PLAYING || position < 1450 || latestCue != 1) return null;
                check(resumeLagMs >= 0 && resumeLagMs <= 120, "Resumed HUD change lag " + resumeLagMs + "ms");
                return "PASS: solo rendered HUD lyric lag " + Arrays.toString(initialLagMs) + " ms, after resume " + resumeLagMs
                        + " ms against played PCM; pause held at " + pausePosition + " ms; forward/back seek selected current translated cue";
            }
            default -> throw new IllegalStateException("Unknown solo lyrics phase " + phase);
        }
        return null;
    }

    private static int observedCue(List<String> strings) {
        for (int i = 0; i < CUES.length; i++) if (strings.contains(CUES[i])) return i;
        return -1;
    }

    private static int cueAt(long position) {
        for (int i = CUE_MS.length - 1; i >= 0; i--) if (position >= CUE_MS[i]) return i;
        return -1;
    }

    private static boolean matches(List<String> strings, int index) {
        return index < 0 ? observedCue(strings) < 0 : strings.contains(CUES[index]) && strings.contains(TRANSLATIONS[index]);
    }

    private void capture(Minecraft game, String name, long position) throws Exception {
        try (var image = Screenshot.takeScreenshot(game.getMainRenderTarget())) { image.writeToFile(directory.resolve(name)); }
        ModernMusic.LOGGER.info("Solo lyrics screenshot {} at audio {} ms", name, position);
    }

    private static void check(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
}
