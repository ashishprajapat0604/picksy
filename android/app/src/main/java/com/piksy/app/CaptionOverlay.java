package com.piksy.app;

import android.text.SpannableString;
import android.text.TextPaint;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.BackgroundColorSpan;
import android.text.style.CharacterStyle;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Spanned;
import androidx.media3.common.OverlaySettings;
import androidx.media3.effect.StaticOverlaySettings;
import androidx.media3.effect.TextOverlay;
import java.util.List;

/** Quick editor captions drawn by Media3, one cue at a time. */
// Media3's overlay and Transformer APIs are marked unstable; opting in here keeps
// that requirement inside the Quick editor instead of spreading to callers.
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class CaptionOverlay extends TextOverlay {
    private SpannableString cached = new SpannableString("");
    private final List<Timeline.Span> cues;
    private String previous;
    private final OverlaySettings settings;
    private final CaptionStyle style;

    CaptionOverlay(List<Timeline.Span> cues, CaptionStyle style, boolean title) {
        this.cues = cues;
        this.style = style;
        this.settings = new StaticOverlaySettings.Builder().setBackgroundFrameAnchor(0.0f, title ? 0.82f : style.anchorY()).build();
    }

    @Override
    public SpannableString getText(long presentationTimeUs) {
        String value = wrap(Timeline.at(this.cues, presentationTimeUs / 1000));
        if (!value.equals(this.previous)) {
            this.previous = value;
            this.cached = styled(value, this.style);
        }
        return this.cached;
    }

    @Override
    public OverlaySettings getOverlaySettings(long presentationTimeUs) {
        return this.settings;
    }

    static SpannableString styled(String value, CaptionStyle style) {
        int color;
        SpannableString text = new SpannableString(value);
        if (value.isEmpty()) {
            return text;
        }
        if (style.look == 3) {
            color = Color.BLACK;
        } else {
            color = style.look == 2 ? Color.YELLOW : Color.WHITE;
        }
        text.setSpan(new ForegroundColorSpan(color), 0, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new StyleSpan(Typeface.BOLD), 0, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new AbsoluteSizeSpan(style.textSize()), 0, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (style.look == 1 || style.look == 3) {
            text.setSpan(new BackgroundColorSpan(style.look != 3 ? 0xCC000000 : Color.WHITE), 0, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else {
            text.setSpan(new CharacterStyle() {
                @Override public void updateDrawState(TextPaint paint) {
                    paint.setShadowLayer(3.0f, 1.5f, 2.0f, Color.BLACK);
                }
            }, 0, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return text;
    }

    private static String wrap(String value) {
        StringBuilder out = new StringBuilder();
        int column = 0;
        for (String word : value.replace("\n", " \n ").split("[ \\t]+")) {
            if (word.equals("\n")) {
                out.append('\n');
                column = 0;
            } else {
                if (column > 0) {
                    if (word.length() + column > 28) {
                        out.append('\n');
                        column = 0;
                    } else {
                        out.append(' ');
                        column++;
                    }
                }
                out.append(word);
                column += word.length();
            }
        }
        return out.toString();
    }
}
