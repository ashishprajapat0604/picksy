package com.piksy.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class TimelineTest {
    @Test public void sequentialPartsCoverTheWholeVideoWithoutGaps() {
        for (long duration : new long[]{1000, 9999, 30000, 31000, 45000, 61000, 125000, 3600000}) {
            for (long length : new long[]{10000, 30000, 60000}) {
                List<Timeline.Span> parts = Timeline.sequential(duration, length);
                assertEquals(0, parts.get(0).start);
                assertEquals(duration, parts.get(parts.size() - 1).end);
                for (int i = 1; i < parts.size(); i++) assertEquals(parts.get(i - 1).end, parts.get(i).start);
                assertEquals("Part " + parts.size(), parts.get(parts.size() - 1).text);
            }
        }
    }

    @Test public void aShortRemainderJoinsTheLastPart() {
        assertEquals(1, Timeline.sequential(34000, 30000).size());   // 4 s left: merged
        assertEquals(2, Timeline.sequential(45000, 30000).size());   // 15 s left: its own part
    }

    @Test public void invalidRangesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> Timeline.sequential(0, 1000));
        assertThrows(IllegalArgumentException.class, () -> new Timeline.Span(5, 5, "x"));
    }

    @Test public void captionsAreClippedAndShiftedToTheClip() {
        List<Timeline.Span> transcript = Arrays.asList(new Timeline.Span(0, 4000, "a"),
                new Timeline.Span(9000, 12000, "b"), new Timeline.Span(20000, 21000, "c"));
        List<Timeline.Span> captions = Timeline.relativeCaptions(transcript, new Timeline.Span(3000, 10000, "clip"));
        assertEquals(2, captions.size());
        assertEquals(0, captions.get(0).start);
        assertEquals(1000, captions.get(0).end);
        assertEquals("b", Timeline.at(captions, 6500));
        assertEquals("", Timeline.at(captions, 3000));
    }

    @Test public void retryPolicyHonoursRetryAfterWithinLimits() {
        assertTrue(AiPolicy.retryable(429));
        assertTrue(AiPolicy.retryable(503));
        assertFalse(AiPolicy.retryable(401));
        assertEquals(1000, AiPolicy.delay(0, null));
        assertEquals(30000, AiPolicy.delay(0, "600"));
        assertEquals(2000, AiPolicy.delay(1, "junk"));
    }
}
