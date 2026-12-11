package com.piksy.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.provider.MediaStore;
import android.webkit.URLUtil;
import android.widget.Toast;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Saves Studio results to the phone (Movies/Piksy, Download/Piksy) and lists saved clips. */
public final class NativeExports {
    private static final String VIDEO_MP4 = "video/mp4";

    private NativeExports() {
    }

    public static String publish(String path) throws Exception {
        return publish(StudioRuntime.context(), path);
    }

    /** Copies one rendered clip to the gallery once; republishing returns the same item. */
    @android.annotation.SuppressLint("ApplySharedPref")
    public static synchronized String publish(Context context, String path) throws Exception {
        File source = new File(path).getCanonicalFile();
        File allowed = new File(StudioRuntime.root(), "output").getCanonicalFile();
        if (!source.getPath().startsWith(allowed.getPath() + File.separator)
                || !source.getName().toLowerCase(Locale.ROOT).endsWith(".mp4") || source.length() == 0) {
            throw new IOException("The rendered clip could not be found.");
        }
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                (source.getPath() + ":" + source.length() + ":" + source.lastModified()).getBytes(StandardCharsets.UTF_8));
        StringBuilder id = new StringBuilder();
        for (byte value : digest) id.append(String.format(Locale.ROOT, "%02x", value & 255));
        SharedPreferences index = context.getSharedPreferences("gallery-index", Context.MODE_PRIVATE);
        String previous = index.getString(id.toString(), "");
        if (!previous.isEmpty()) {
            // Still in the gallery? Then this clip was already published.
            try (AssetFileDescriptor existing = context.getContentResolver().openAssetFileDescriptor(Uri.parse(previous), "r")) {
                if (existing != null) return previous;
            } catch (Exception gone) {
                // Deleted from the gallery since: publish it again.
            }
        }
        Uri saved;
        try (InputStream input = new FileInputStream(source)) {
            saved = write(context, input, source.getName(), VIDEO_MP4);
        }
        index.edit().putString(id.toString(), saved.toString()).commit();
        SharedPreferences jobs = context.getSharedPreferences("job", Context.MODE_PRIVATE);
        JSONArray exports = new JSONArray(jobs.getString("exports", "[]"));
        exports.put(new JSONObject().put("uri", saved.toString()).put("title", source.getName())
                .put("posting", JSONObject.NULL).put("start_ms", 0).put("end_ms", 0));
        jobs.edit().putString("exports", exports.toString()).commit();
        record(context, exports.getJSONObject(exports.length() - 1));
        return saved.toString();
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    static synchronized void record(Context context, JSONObject clip) throws JSONException {
        LinkedHashMap<String, JSONObject> items = libraryItems(context);
        items.put(clip.getString("uri"), clip);
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().putString("exports", array(items).toString()).commit();
    }

    static synchronized void forget(Context context, Uri uri) throws JSONException {
        LinkedHashMap<String, JSONObject> items = libraryItems(context);
        items.remove(uri.toString());
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().putString("exports", array(items).toString()).apply();
    }

    /** Studio exports and Quick editor exports, merged by URI, oldest first. */
    private static LinkedHashMap<String, JSONObject> libraryItems(Context context) throws JSONException {
        LinkedHashMap<String, JSONObject> items = new LinkedHashMap<>();
        String[] histories = {
                context.getSharedPreferences("job", Context.MODE_PRIVATE).getString("exports", "[]"),
                context.getSharedPreferences("library", Context.MODE_PRIVATE).getString("exports", "[]")
        };
        for (String history : histories) {
            JSONArray entries = new JSONArray(history);
            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.getJSONObject(i);
                String uri = item.optString("uri");
                if (!uri.isEmpty()) items.put(uri, item);
            }
        }
        return items;
    }

    private static JSONArray array(LinkedHashMap<String, JSONObject> items) {
        JSONArray entries = new JSONArray();
        for (JSONObject item : items.values()) entries.put(item);
        return entries;
    }

    static synchronized JSONArray library(Context context) throws JSONException {
        JSONArray merged = array(libraryItems(context));
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().putString("exports", merged.toString()).apply();
        return merged;
    }

    /** Saves a Studio download (clip, ZIP, posting sheet) from the private loopback server. */
    public static Uri saveDownload(Context context, String address, String mime, String disposition) throws Exception {
        HttpURLConnection connection = StudioRuntime.connect(address);
        try {
            if (connection.getResponseCode() != 200) {
                throw new IOException("The result is not available yet. Try again when processing finishes.");
            }
            String contentType = connection.getContentType();
            if (contentType != null && !contentType.isEmpty()) mime = contentType.split(";", 2)[0];
            if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
            String header = connection.getHeaderField("Content-Disposition");
            String name = URLUtil.guessFileName(address, header == null ? disposition : header, mime);
            try (InputStream input = connection.getInputStream()) {
                return write(context, input, name, mime);
            }
        } finally {
            connection.disconnect();
        }
    }

    public static Uri saveText(Context context, String filename, String text, String mime) throws IOException {
        if (text == null || text.length() > 1_048_576) throw new IOException("This text export is too large.");
        String type = "application/json".equals(mime) ? mime : "text/plain";
        return write(context, new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), filename, type);
    }

    /** Writes through MediaStore as a pending item, published only once complete. */
    private static Uri write(Context context, InputStream input, String filename, String mime) throws IOException {
        String safe = filename.replaceAll("[\\\\/\\p{Cntrl}]", "_");
        if (safe.trim().isEmpty()) safe = "Piksy_download";
        if (safe.length() > 180) safe = safe.substring(safe.length() - 180);
        boolean video = mime.startsWith("video/");
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, safe);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, video ? "Movies/Piksy" : "Download/Piksy");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        ContentResolver resolver = context.getContentResolver();
        Uri uri = resolver.insert(video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Cannot create the exported file. Check free storage.");
        try {
            try (OutputStream output = resolver.openOutputStream(uri, "w")) {
                if (output == null) throw new IOException("Cannot write the exported file.");
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            return uri;
        } catch (Exception error) {
            // Never leave a half-written, permanently pending item in the gallery.
            resolver.delete(uri, null, null);
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("Could not save the exported file.", error);
        }
    }

    static void showLibrary(Activity activity) {
        try {
            JSONArray exports = library(activity);
            String[] titles = new String[exports.length()];
            for (int i = 0; i < titles.length; i++) {
                titles[i] = exports.getJSONObject(titles.length - i - 1).optString("title", "Piksy clip");   // newest first
            }
            AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setTitle("Saved clips · Beta")
                    .setNegativeButton("Close", null)
                    .setNeutralButton("Quick editor · Beta", (choice, which) -> {
                        if (ProcessingGate.studioBusy()) {
                            Toast.makeText(activity, "Wait for Studio processing to finish before opening the Quick editor.", Toast.LENGTH_LONG).show();
                        } else {
                            activity.startActivity(new Intent(activity, MainActivity.class));
                        }
                    });
            if (titles.length == 0) {
                dialog.setMessage("Finished videos appear here and in Movies/Piksy on this phone.");
            } else {
                dialog.setItems(titles, (choice, which) -> {
                    try {
                        showActions(activity, exports.getJSONObject(titles.length - which - 1));
                    } catch (JSONException broken) {
                        Toast.makeText(activity, "This saved clip could not be opened.", Toast.LENGTH_SHORT).show();
                    }
                });
            }
            dialog.show();
        } catch (JSONException e) {
            Toast.makeText(activity, "The saved clips list could not be opened.", Toast.LENGTH_SHORT).show();
        }
    }

    public static void showActions(Activity activity, JSONObject item) throws JSONException {
        Uri uri = Uri.parse(item.getString("uri"));
        new AlertDialog.Builder(activity).setTitle(item.optString("title", "Piksy clip"))
                .setItems(new String[]{"Play clip", "Share clip"}, (dialog, choice) -> {
                    try {
                        Intent intent = choice == 0
                                ? new Intent(Intent.ACTION_VIEW).setDataAndType(uri, VIDEO_MP4)
                                : new Intent(Intent.ACTION_SEND).setType(VIDEO_MP4).putExtra(Intent.EXTRA_STREAM, uri);
                        if (choice != 0) intent.setClipData(ClipData.newRawUri("Piksy clip", uri));
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        activity.startActivity(choice == 0 ? intent : Intent.createChooser(intent, "Share clip"));
                    } catch (ActivityNotFoundException e) {
                        Toast.makeText(activity, "Install a video player to open this clip.", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Close", null).show();
    }
}
