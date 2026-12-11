package com.piksy.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** GroqClient's AI logic, with the network replaced by a scripted chat. */
public class GroqClientTest {
    private static List<Timeline.Span> cues(int count) {
        List<Timeline.Span> list = new ArrayList<>();
        for (int i = 0; i < count; i++) list.add(new Timeline.Span(i * 2000L, i * 2000L + 1500, "cue " + i));
        return list;
    }

    /** Answers a caption request by echoing every ID it was given, upper-cased. */
    private static JSONObject echoCaptions(String prompt) throws Exception {
        JSONArray input = new JSONArray(prompt.substring(prompt.indexOf("Captions: ") + "Captions: ".length()));
        JSONArray out = new JSONArray();
        for (int i = 0; i < input.length(); i++) {
            JSONObject cue = input.getJSONObject(i);
            out.put(new JSONObject().put("id", cue.getInt("id")).put("text", cue.getString("text").toUpperCase()));
        }
        return new JSONObject().put("captions", out);
    }

    @Test public void originalLanguageIsReturnedUnchanged() throws Exception {
        List<Timeline.Span> original = cues(3);
        assertSame(original, new GroqClient("k", prompt -> { throw new AssertionError("no AI call"); }).captionLanguage(original, 0));
    }

    @Test public void translationCoversEveryCueInBatchesOfThirty() throws Exception {
        int[] calls = {0};
        GroqClient client = new GroqClient("k", prompt -> { calls[0]++; return echoCaptions(prompt); });
        List<Timeline.Span> result = client.captionLanguage(cues(45), 1);
        assertEquals(2, calls[0]);
        assertEquals(45, result.size());
        assertEquals("CUE 44", result.get(44).text);
        assertEquals(88000L, result.get(44).start);
    }

    @Test public void dualLanguageKeepsTheOriginalAboveTheTranslation() throws Exception {
        List<Timeline.Span> result = new GroqClient("k", GroqClientTest::echoCaptions).captionLanguage(cues(2), 3);
        assertEquals("cue 1\nCUE 1", result.get(1).text);
    }

    @Test public void invalidOrMissingTranslatedCuesAreRejected() {
        GroqClient wrongId = new GroqClient("k", prompt -> new JSONObject().put("captions",
                new JSONArray().put(new JSONObject().put("id", 99).put("text", "x"))));
        assertThrows(IOException.class, () -> wrongId.captionLanguage(cues(2), 1));
        GroqClient omitted = new GroqClient("k", prompt -> new JSONObject().put("captions",
                new JSONArray().put(new JSONObject().put("id", 0).put("text", "x"))));
        assertThrows(IOException.class, () -> omitted.captionLanguage(cues(2), 1));
        assertThrows(IllegalArgumentException.class, () -> omitted.captionLanguage(cues(2), 7));
    }

    @Test public void highlightsKeepValidPicksAndDropOverlaps() throws Exception {
        List<Timeline.Span> transcript = cues(60);   // 0..120 s
        GroqClient client = new GroqClient("k", prompt -> new JSONObject().put("clips", new JSONArray()
                .put(new JSONObject().put("first", 5).put("last", 15).put("title", "A").put("reason", "good"))
                .put(new JSONObject().put("first", 10).put("last", 20).put("title", "Overlap"))
                .put(new JSONObject().put("first", 50).put("last", 45).put("title", "Backwards"))
                .put(new JSONObject().put("first", 30).put("last", 31).put("title", "Too short"))
                .put(new JSONObject().put("first", 40).put("last", 55).put("title", "B"))));
        List<Timeline.Span> picks = client.highlights(transcript, 5, 30, "", 120_000L);
        assertEquals(2, picks.size());
        assertTrue(picks.get(0).text.startsWith("A\n"));
        assertTrue(picks.get(1).text.startsWith("B\n"));
    }

    @Test public void postingTextKeepsOnlyValidHashtags() throws Exception {
        GroqClient client = new GroqClient("k", prompt -> new JSONObject().put("title", "Title").put("caption", "Caption")
                .put("hashtags", new JSONArray().put("#ok").put("not a tag").put("#हिंदी").put("#bad tag")));
        JSONObject post = client.postingText(cues(5), new Timeline.Span(0, 5000, "clip"));
        assertEquals(2, post.getJSONArray("hashtags").length());
    }
}
