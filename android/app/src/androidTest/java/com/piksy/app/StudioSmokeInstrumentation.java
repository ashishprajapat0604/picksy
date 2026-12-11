package com.piksy.app;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * On-device smoke test, run with:
 *   adb shell am instrument -w com.piksy.app.test/com.piksy.app.StudioSmokeInstrumentation
 * A plain Instrumentation (no AndroidX Test dependency) reporting in the standard format.
 */
public final class StudioSmokeInstrumentation extends Instrumentation {
    private static final String CLASS = "com.piksy.app.StudioOnDeviceTest";
    private static final String TEST = "testOriginalOfflinePipelineWithBundledFFmpeg";

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override
    public void onStart() {
        Bundle status = new Bundle();
        status.putString("id", "InstrumentationTestRunner");
        status.putInt("numtests", 1);
        status.putInt("current", 1);
        status.putString("class", CLASS);
        status.putString("test", TEST);
        sendStatus(1, status);
        Bundle result = new Bundle();
        long began = System.nanoTime();
        try {
            smoke();
            status.putString("stream", ".");
            sendStatus(0, status);
            result.putString("stream", "\nTime: " + TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began) + "\n\nOK (1 test)\n");
        } catch (Throwable failure) {
            StringWriter stack = new StringWriter();
            failure.printStackTrace(new PrintWriter(stack));
            status.putString("stack", stack.toString());
            status.putString("stream", "\nFailure in testOriginalOfflinePipelineWithBundledFFmpeg:\n" + stack);
            sendStatus(-2, status);
            result.putString("stream", "\nFAILURES!!!\nTests run: 1, Failures: 1\n" + stack);
        }
        finish(android.app.Activity.RESULT_OK, result);
    }

    /** Real device check: bundled Python, FFmpeg, libass and the original offline pipeline. */
    private void smoke() throws Exception {
        Context context = getTargetContext();
        String address = StudioRuntime.prepare(context).get(150, TimeUnit.SECONDS);

        JSONObject keys = new JSONObject(KeyStore.readAll(context));
        for (String name : new String[]{"GEMINI_API_KEY", "DEEPGRAM_API_KEY", "GROQ_API_KEY", "OPENROUTER_API_KEY"}) {
            require(keys.has(name), "Missing encrypted provider slot: " + name);
        }
        require(KeyStore.read(context).equals(keys.getString("GROQ_API_KEY")), "Quick editor and Studio keys differ");
        checkLibraryPersistence(context);

        HttpURLConnection anonymous = (HttpURLConnection) new URL(address + "/health").openConnection();
        try {
            require(anonymous.getResponseCode() == 403, "Local server accepted an unauthenticated request");
        } finally {
            anonymous.disconnect();
        }
        require("ok".equals(request("GET", "/health", null).getString("status")), "Authenticated Studio health failed");
        JSONObject device = request("GET", "/api/mobile/info", null);
        require(device.getBoolean("on_device"), "Studio is not using the local engine");

        File work = new File(context.getCacheDir(), "studio-smoke-" + System.nanoTime());
        require(work.mkdirs(), "Cannot create test files");
        SharedPreferences prefs = context.getSharedPreferences("job", Context.MODE_PRIVATE);
        JSONArray before = new JSONArray(prefs.getString("exports", "[]"));
        String job = null;
        try {
            File video = new File(work, "input.mp4");
            media("ffmpeg", "-hide_banner", "-y", "-f", "lavfi", "-i", "color=c=black:s=144x256:r=12",
                    "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100", "-t", "2", "-c:v",
                    "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", video.getPath());
            require(video.length() > 1000, "Bundled FFmpeg did not produce a video");
            JSONObject probe = new JSONObject(media("ffprobe", "-v", "error", "-show_entries",
                    "format=duration:stream=codec_name,width,height", "-of", "json", video.getPath()));
            require(probe.getJSONArray("streams").length() == 2, "FFprobe did not find video and audio");
            require(probe.getJSONObject("format").getDouble("duration") >= 1.9, "Generated video is incomplete");

            File ass = new File(work, "captions.ass");
            try (OutputStream output = new FileOutputStream(ass)) {
                output.write(("[Script Info]\nScriptType: v4.00+\nPlayResX: 144\nPlayResY: 256\n[V4+ Styles]\n"
                        + "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
                        + "Style: Default,Noto Sans Devanagari,16,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,2,4,4,12,1\n"
                        + "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
                        + "Dialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,Hello नमस्ते\n").getBytes(StandardCharsets.UTF_8));
            }
            File captioned = new File(work, "captioned.mp4");
            media("ffmpeg", "-hide_banner", "-y", "-i", video.getPath(), "-vf",
                    "subtitles='" + ass.getPath() + "':fontsdir='" + StudioRuntime.root() + "/fonts'",
                    "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "copy", captioned.getPath());
            require(captioned.length() > 1000, "Bundled libass/font processing failed");

            JSONObject options = new JSONObject().put("clip_mode", "sequential").put("chunk_len", 3)
                    .put("burn_subtitles", false).put("show_part_label", false).put("show_title", false)
                    .put("piksy_watermark", false).put("publish_kit", false).put("viral_council", false)
                    .put("aspect", "1:1").put("encoder", "cpu");
            job = upload(video, options).getString("job_id");
            JSONObject state = null;
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(4);
            while (System.nanoTime() < deadline) {
                state = request("GET", "/jobs/" + job, null);
                String phase = state.getString("status");
                require(!"failed".equals(phase) && !"cancelled".equals(phase), "Original pipeline failed: " + state);
                if ("done".equals(phase)) break;
                Thread.sleep(500);
            }
            require(state != null && "done".equals(state.getString("status")), "Original offline workflow timed out: " + state);

            JSONArray paths = state.getJSONArray("final_clips");
            for (int i = 0; i < paths.length(); i++) {
                String saved = NativeExports.publish(context, paths.getString(i));
                int count = NativeExports.library(context).length();
                require(saved.equals(NativeExports.publish(context, paths.getString(i)))
                        && count == NativeExports.library(context).length(),
                        "Saving the same finished clip duplicated the library or gallery entry");
            }
            JSONObject clips = request("GET", "/jobs/" + job + "/clips", null);
            require(clips.getBoolean("complete") && clips.getJSONArray("clips").length() == 1,
                    "Expected one finished sequential clip: " + clips);
            String clipPath = clips.getJSONArray("clips").getJSONObject(0).getString("download_url");
            HttpURLConnection download = StudioRuntime.connect(address + clipPath);
            try {
                require(download.getResponseCode() == 200, "Finished clip cannot be downloaded");
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (InputStream input = download.getInputStream()) {
                    copy(input, bytes);
                }
                require(bytes.size() > 1000, "Finished clip is empty");
            } finally {
                download.disconnect();
            }
        } finally {
            try {
                request("POST", "/api/mobile/cancel", new byte[0]);
                if (job != null) request("DELETE", "/jobs/" + job, null);
            } catch (Exception ignored) {
                // Cleanup only; the assertions above decide the result.
            }
            // Remove the gallery items and history entries this test created.
            JSONArray after = new JSONArray(prefs.getString("exports", "[]"));
            JSONArray remaining = new JSONArray();
            for (int i = 0; i < after.length(); i++) {
                JSONObject entry = after.getJSONObject(i);
                boolean existed = false;
                for (int j = 0; j < before.length(); j++) {
                    if (before.getJSONObject(j).optString("uri").equals(entry.optString("uri"))) existed = true;
                }
                if (existed) {
                    remaining.put(entry);
                } else {
                    Uri uri = Uri.parse(entry.getString("uri"));
                    try {
                        context.getContentResolver().delete(uri, null, null);
                    } catch (Exception ignored) {
                        // Already gone.
                    }
                    NativeExports.forget(context, uri);
                }
            }
            prefs.edit().putString("exports", remaining.toString()).commit();
            File[] files = work.listFiles();
            if (files != null) for (File file : files) file.delete();
            work.delete();
        }
    }

    private static String media(String... args) throws Exception {
        JSONObject response = new JSONObject(NativeEngine.execute(new JSONObject().put("args", new JSONArray(args)).put("timeout", 120).toString()));
        require(response.getInt("returncode") == 0, "Native media failed: " + response.optString("stderr"));
        return response.getString("stdout").trim();
    }

    private static void checkLibraryPersistence(final Context context) throws Exception {
        final String prefix = "studio-smoke-" + System.nanoTime() + "-";
        Context isolated = new ContextWrapper(context) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                return context.getSharedPreferences(prefix + name, mode);
            }
        };
        try {
            JSONObject clip = new JSONObject().put("uri", "content://studio-smoke/1").put("title", "First title");
            isolated.getSharedPreferences("job", 0).edit().putString("exports", new JSONArray().put(clip).toString()).commit();
            require(NativeExports.library(isolated).length() == 1, "Earlier export history was not imported");
            isolated.getSharedPreferences("job", 0).edit().clear().commit();
            require(NativeExports.library(isolated).length() == 1, "Library disappeared with the current job");
            clip.put("title", "Updated title");
            NativeExports.record(isolated, clip);
            JSONArray saved = NativeExports.library(isolated);
            require(saved.length() == 1 && "Updated title".equals(saved.getJSONObject(0).getString("title")), "Library duplicated the same saved URI");
            NativeExports.forget(isolated, Uri.parse(clip.getString("uri")));
            require(NativeExports.library(isolated).length() == 0, "Deleted clip remained in the library");
        } finally {
            context.deleteSharedPreferences(prefix + "job");
            context.deleteSharedPreferences(prefix + "library");
        }
    }

    private static JSONObject upload(File video, JSONObject options) throws Exception {
        String boundary = "PiksySmokeBoundary" + System.nanoTime();
        HttpURLConnection connection = StudioRuntime.connect(StudioRuntime.origin() + "/process/upload");
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        try {
            OutputStream output = connection.getOutputStream();
            try {
                String begin = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"options\"\r\n\r\n" + options + "\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"studio-smoke-input.mp4\"\r\nContent-Type: video/mp4\r\n\r\n";
                output.write(begin.getBytes(StandardCharsets.UTF_8));
                InputStream input = new FileInputStream(video);
                try {
                    copy(input, output);
                    input.close();
                    output.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
                    if (output != null) {
                        output.close();
                    }
                    JSONObject jSONObjectResponse = response(connection);
                    connection.disconnect();
                    return jSONObjectResponse;
                } catch (Throwable th) {
                    try {
                        input.close();
                    } catch (Throwable th2) {
                        th.addSuppressed(th2);
                    }
                    throw th;
                }
            } catch (Throwable th3) {
                if (output != null) {
                    try {
                        output.close();
                    } catch (Throwable th4) {
                        th3.addSuppressed(th4);
                    }
                }
                throw th3;
            }
        } catch (Throwable th5) {
            connection.disconnect();
            throw th5;
        }
    }

    private static JSONObject request(String method, String path, byte[] body) throws Exception {
        HttpURLConnection connection = StudioRuntime.connect(StudioRuntime.origin() + path);
        connection.setRequestMethod(method);
        if (body != null) {
            try {
                connection.setDoOutput(true);
                OutputStream output = connection.getOutputStream();
                try {
                    output.write(body);
                    if (output != null) {
                        output.close();
                    }
                } catch (Throwable th) {
                    if (output != null) {
                        try {
                            output.close();
                        } catch (Throwable th2) {
                            th.addSuppressed(th2);
                        }
                    }
                    throw th;
                }
            } catch (Throwable th3) {
                connection.disconnect();
                throw th3;
            }
        }
        JSONObject jSONObjectResponse = response(connection);
        connection.disconnect();
        return jSONObjectResponse;
    }

    private static JSONObject response(HttpURLConnection connection) throws Exception {
        int code = connection.getResponseCode();
        InputStream input = code < 400 ? connection.getInputStream() : connection.getErrorStream();
        boolean z = true;
        try {
            require(input != null, "HTTP " + code + " returned no body");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            copy(input, bytes);
            String text = bytes.toString(StandardCharsets.UTF_8.name());
            if (code < 200 || code >= 300) {
                z = false;
            }
            require(z, "HTTP " + code + ": " + text);
            JSONObject jSONObject = new JSONObject(text);
            if (input != null) {
                input.close();
            }
            return jSONObject;
        } catch (Throwable th) {
            if (input != null) {
                try {
                    input.close();
                } catch (Throwable th2) {
                    th.addSuppressed(th2);
                }
            }
            throw th;
        }
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[16384];
        while (true) {
            int count = input.read(buffer);
            if (count == -1) {
                return;
            } else {
                output.write(buffer, 0, count);
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
