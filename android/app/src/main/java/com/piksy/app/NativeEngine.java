package com.piksy.app;

import android.content.Context;
import android.os.Build;
import com.arthenica.ffmpegkit.AbstractSession;
import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegKitConfig;
import com.arthenica.ffmpegkit.FFprobeKit;
import com.arthenica.ffmpegkit.LogRedirectionStrategy;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Private Python-to-Java bridge. This class is never exposed to JavaScript. */
public final class NativeEngine {
    // initialize retains only getApplicationContext(); no Activity or View survives here.
    @android.annotation.SuppressLint("StaticFieldLeak")
    private static Context context;
    private static final ConcurrentHashMap<Long, AbstractSession> sessions = new ConcurrentHashMap<>();

    private NativeEngine() {}

    public static synchronized void initialize(Context application) {
        if (context != null) return;
        context = application.getApplicationContext();
        FFmpegKitConfig.setSessionHistorySize(8);
        FFmpegKitConfig.setAsyncConcurrencyLimit(2);
        FFmpegKitConfig.setLogRedirectionStrategy(LogRedirectionStrategy.NEVER_PRINT_LOGS);
        FFmpegKitConfig.setFontDirectory(context, new File(engineRoot(), "fonts").getPath(), null);
        // Off the startup path: checking AICore can take seconds on a cold boot.
        Thread vision = new Thread(OnDeviceVision::prepare, "piksy-vision-prepare");
        vision.setDaemon(true);
        vision.start();
    }

    public static String engineRoot() {
        return new File(context.getFilesDir(), "engine").getAbsolutePath();
    }

    public static String keysRead() throws Exception { return KeyStore.readAll(context); }
    public static void keysWrite(String json) throws Exception { KeyStore.updateAll(context, json); }

    public static void setBusy(boolean busy) {
        if (busy && ProcessingService.active) {
            throw new IllegalStateException("Finish the Quick editor export before starting Studio.");
        }
        StudioService.setBusy(context, busy, "Processing video on this phone");
    }

    public static String visionStatus() { return OnDeviceVision.status(); }

    /** Describe a frame sheet the engine wrote inside its own working directory. */
    public static String visionDescribe(String path, String prompt, int timeoutSeconds) throws Exception {
        File image = new File(path).getCanonicalFile();
        File root = new File(engineRoot()).getCanonicalFile();
        if (!image.toPath().startsWith(root.toPath()) || !image.isFile()) {
            throw new IllegalArgumentException("Only Studio frame sheets can be described");
        }
        return OnDeviceVision.describe(image.getPath(), prompt == null ? "" : prompt, timeoutSeconds);
    }

    public static String publishVideo(String path) throws Exception {
        File video = new File(path).getCanonicalFile();
        File output = new File(engineRoot(), "output").getCanonicalFile();
        if (!video.toPath().startsWith(output.toPath()) || !video.isFile()) {
            throw new IllegalArgumentException("Only completed Studio clips can be saved");
        }
        return NativeExports.publish(context, video.getPath());
    }

    public static String engineInfo() {
        JSONObject info = new JSONObject();
        try {
            info.put("engine", "FFmpeg + libass");
            info.put("ffmpeg_version", FFmpegKitConfig.getFFmpegVersion());
            info.put("python_version", "3.12");
            info.put("android_version", Build.VERSION.RELEASE);
            info.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            info.put("app_version", "1.1.0-beta");
            info.put("processing", "On device");
            info.put("on_device_ai", OnDeviceVision.label());
            info.put("busy", StudioService.active);
            info.put("free_bytes", context.getFilesDir().getUsableSpace());
        } catch (Exception ignored) { /* All fields above are literal values. */ }
        return info.toString();
    }

    /** Each invocation owns its own session and timeout; no shell command is built. */
    public static String execute(String request) throws Exception {
        JSONObject input = new JSONObject(request);
        JSONArray raw = input.getJSONArray("args");
        if (raw.length() == 0) throw new IllegalArgumentException("Missing media command");
        String binary = new File(raw.getString(0)).getName();
        boolean probe = binary.equals("ffprobe");
        if (!probe && !binary.equals("ffmpeg")) throw new IllegalArgumentException("Unsupported media command");
        String[] arguments = new String[raw.length() - 1];
        for (int i = 1; i < raw.length(); i++) arguments[i - 1] = raw.getString(i);
        CountDownLatch completed = new CountDownLatch(1);
        AbstractSession session = probe
                ? FFprobeKit.executeWithArgumentsAsync(arguments, result -> completed.countDown())
                : FFmpegKit.executeWithArgumentsAsync(arguments, result -> completed.countDown());
        sessions.put(session.getSessionId(), session);
        boolean timedOut = false;
        try {
            double timeout = input.optDouble("timeout", 0);
            if (timeout > 0) {
                if (!completed.await(Math.max(1, (long) (timeout * 1000)), TimeUnit.MILLISECONDS)) {
                    timedOut = true;
                    session.cancel();
                    // Do not let a retry race a still-running command over its output file.
                    completed.await();
                }
            } else completed.await();
            String output = session.getAllLogsAsString(2000);
            if (output == null) output = "";
            int code = timedOut ? 124 : session.getReturnCode() == null ? 1 : session.getReturnCode().getValue();
            JSONObject result = new JSONObject();
            result.put("returncode", code);
            result.put("stdout", output);
            result.put("stderr", output.isEmpty() && code != 0 ? session.getFailStackTrace() : output);
            return result.toString();
        } catch (InterruptedException interrupted) {
            session.cancel();
            Thread.currentThread().interrupt();
            throw interrupted;
        } finally {
            sessions.remove(session.getSessionId());
        }
    }

    public static void cancelNative() {
        for (AbstractSession session : sessions.values()) session.cancel();
    }
}
