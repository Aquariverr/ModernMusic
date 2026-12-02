package dev.modernmusic.smoke;

import dev.modernmusic.client.HudSettings;
import dev.modernmusic.client.PlaybackController;
import dev.modernmusic.client.audio.AudioOutput;
import dev.modernmusic.client.ui.MusicHud;
import dev.modernmusic.domain.SongId;
import dev.modernmusic.network.RoomNetwork;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.util.FormattedCharSequence;

/** Captures the text drawn by the real HUD and the device playback clock on either side of that render. */
final class LyricRenderProbe {
    record Frame(long timeMs, SongId track, AudioOutput.Snapshot before, AudioOutput.Snapshot after, List<String> text) {}

    static Frame render(GuiGraphics graphics, PlaybackController player, HudSettings settings) {
        var track = player.track();
        if (track == null) return null;
        var capture = new CapturingGraphics(graphics);
        var before = player.audio();
        long time = RoomNetwork.now();
        MusicHud.render(capture, player, settings, capture.guiWidth(), capture.guiHeight(), false);
        return new Frame(time, track.id(), before, player.audio(), List.copyOf(capture.text));
    }

    private static final class CapturingGraphics extends GuiGraphics {
        final List<String> text = new ArrayList<>();

        CapturingGraphics(GuiGraphics graphics) {
            super(Minecraft.getInstance(), graphics.bufferSource());
            pose().mulPose(graphics.pose().last().pose());
        }

        @Override public int drawString(Font font, FormattedCharSequence sequence, float x, float y, int color, boolean shadow) {
            var line = new StringBuilder();
            sequence.accept((index, style, codePoint) -> { line.appendCodePoint(codePoint); return true; });
            text.add(line.toString());
            return super.drawString(font, sequence, x, y, color, shadow);
        }
    }
}
