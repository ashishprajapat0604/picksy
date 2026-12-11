package com.piksy.app;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.Build;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.security.SecureRandom;
import java.util.concurrent.*;

/** One private local Studio server per app process; activities may come and go. */
public final class StudioRuntime {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "piksy-studio");
        thread.setDaemon(true);
        return thread;
    });
    private static volatile CompletableFuture<String> ready;
    private static volatile Context application;
    private static volatile String origin = "";
    private static volatile String token = "";
    private static volatile File engineRoot;

    private StudioRuntime() { }

    public static synchronized CompletableFuture<String> prepare(Context context) {
        if (ready != null && !ready.isCompletedExceptionally()) return ready;
        application = context.getApplicationContext();
        ready = CompletableFuture.supplyAsync(() -> {
            try {
                engineRoot = new File(application.getFilesDir(), "engine");
                if (!engineRoot.isDirectory() && !engineRoot.mkdirs())
                    throw new IOException("Cannot create the Studio working directory.");
                copyAssets(application.getAssets(), "engine", engineRoot);
                NativeEngine.initialize(application);
                if (token.isEmpty()) {
                    byte[] random = new byte[32];
                    new SecureRandom().nextBytes(random);
                    StringBuilder secret = new StringBuilder();
                    for (byte value : random) secret.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
                    token = secret.toString();
                }
                int port;
                try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
                    port = socket.getLocalPort();
                }
                origin = "http://127.0.0.1:" + port;
                if (!Python.isStarted()) Python.start(new AndroidPlatform(application));
                port = Python.getInstance().getModule("mobile_runtime").callAttr("start", engineRoot.getAbsolutePath(), token, port).toInt();
                origin = "http://127.0.0.1:" + port;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(75);
                while (System.nanoTime() < deadline) {
                    HttpURLConnection connection = null;
                    try {
                        connection = connect(origin + "/health");
                        connection.setConnectTimeout(800);
                        connection.setReadTimeout(800);
                        if (connection.getResponseCode() == 200) return origin;
                    } catch (IOException ignored) {
                        // The Python module starts its server on a dedicated thread.
                    } finally {
                        if (connection != null) connection.disconnect();
                    }
                    Thread.sleep(150);
                }
                throw new IOException("The on-device Studio did not start. Close and reopen Piksy.");
            } catch (Exception error) {
                throw new CompletionException(error);
            }
        }, WORKER);
        return ready;
    }

    private static void copyAssets(AssetManager assets, String source, File destination) throws IOException {
        String[] entries = assets.list(source);
        if (entries != null && entries.length > 0) {
            if (!destination.isDirectory() && !destination.mkdirs()) throw new IOException("Cannot unpack Studio assets.");
            for (String entry : entries) copyAssets(assets, source + "/" + entry, new File(destination, entry));
            return;
        }
        File parent = destination.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot unpack Studio assets.");
        File temporary = new File(destination.getPath() + ".asset-partial");
        try (InputStream input = assets.open(source); OutputStream output = new FileOutputStream(temporary)) {
            byte[] buffer = new byte[32 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
        if (!temporary.renameTo(destination)) {
            if (!destination.delete() || !temporary.renameTo(destination)) throw new IOException("Cannot update Studio assets.");
        }
    }

    public static Context context() {
        if (application == null) throw new IllegalStateException("Studio is not initialized.");
        return application;
    }
    public static String origin() { return origin; }
    public static String token() { return token; }
    public static String root() { return engineRoot == null ? "" : engineRoot.getAbsolutePath(); }
    public static boolean isLocal(String address) {
        try {
            URI candidate = new URI(address);
            URI own = new URI(origin);
            return "http".equals(candidate.getScheme()) && "127.0.0.1".equals(candidate.getHost())
                    && candidate.getPort() == own.getPort() && candidate.getRawUserInfo() == null;
        } catch (Exception ignored) { return false; }
    }
    public static HttpURLConnection connect(String address) throws IOException {
        if (!isLocal(address)) throw new IOException("Only this device's Studio can be accessed.");
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Cookie", "piksy_session=" + token);
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(60_000);
        return connection;
    }
    // This reports currently free bytes; it does not allocate storage or evict caches.
    @android.annotation.SuppressLint("UsableSpace")
    public static String info() {
        try {
            JSONObject details = new JSONObject();
            details.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            details.put("android", Build.VERSION.RELEASE);
            details.put("processing", "On this phone · bundled FFmpeg");
            details.put("ai", "Your existing online providers");
            details.put("free_bytes", engineRoot == null ? 0 : engineRoot.getUsableSpace());
            details.put("busy", StudioService.active || ProcessingService.active);
            return details.toString();
        } catch (Exception ignored) { return "{}"; }
    }
    public static void cancelJobs() {
        WORKER.execute(() -> {
            try {
                if (Python.isStarted()) Python.getInstance().getModule("mobile_runtime").callAttr("cancel_all");
            } catch (Exception ignored) { }
        });
    }
}
