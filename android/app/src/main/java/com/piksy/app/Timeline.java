package com.piksy.app;

import java.util.ArrayList;
import java.util.List;

final class Timeline {
    Timeline() {
    }

    static final class Span {
        final long end;
        final long start;
        final String text;

        Span(long start, long end, String text) {
            if (start < 0 || end <= start) {
                throw new IllegalArgumentException("Invalid time range");
            }
            this.start = start;
            this.end = end;
            this.text = text;
        }
    }

    /** Back-to-back parts; a remainder under a third of a part (min 5 s) joins the last. */
    static List<Span> sequential(long duration, long length) {
        if (duration <= 0 || length <= 0) {
            throw new IllegalArgumentException("Invalid duration");
        }
        List<Span> clips = new ArrayList<>();
        long start = 0;
        while (start < duration) {
            long end = Math.min(duration, start + length);
            long remaining = duration - end;
            if (remaining > 0 && remaining < Math.max(5000L, length / 3)) {
                end = duration;
            }
            clips.add(new Span(start, end, "Part " + (clips.size() + 1)));
            start = end;
        }
        return clips;
    }

    static List<Span> relativeCaptions(List<Span> transcript, Span clip) {
        List<Span> result = new ArrayList<>();
        for (Span cue : transcript) {
            long start = Math.max(cue.start, clip.start);
            long end = Math.min(cue.end, clip.end);
            if (end > start) {
                result.add(new Span(start - clip.start, end - clip.start, cue.text));
            }
        }
        return result;
    }

    static String at(List<Span> captions, long timeMs) {
        for (Span cue : captions) {
            if (cue.start > timeMs) {
                return "";
            }
            if (timeMs >= cue.start && timeMs < cue.end) {
                return cue.text;
            }
        }
        return "";
    }
}
