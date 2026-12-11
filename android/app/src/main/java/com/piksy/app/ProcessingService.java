package com.piksy.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.graphics.drawable.Icon;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.effect.BitmapOverlay;
import androidx.media3.effect.OverlayEffect;
import androidx.media3.effect.Presentation;
import androidx.media3.effect.StaticOverlaySettings;
import androidx.media3.effect.TextOverlay;
import androidx.media3.effect.TextureOverlay;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONObject;

/** The Quick editor's renderer: Media3 Transformer on the phone, Groq for AI options. */
// Media3's overlay and Transformer APIs are marked unstable; opting in here keeps
// that requirement inside the Quick editor instead of spreading to callers.
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public class ProcessingService extends Service {
    static final String CANCEL = "com.piksy.CANCEL";
    static final String RUN = "com.piksy.RUN";
    private static final String CHANNEL = "processing";
    private static final int NOTIFICATION = 1;
    /** Audio is transcribed in two-minute pieces to stay under Groq's upload size. */
    private static final long CHUNK_MS = 120_000L;
    static volatile boolean active;
    private static volatile ProcessingService owner;
    private volatile GroqClient ai;
    private volatile boolean cancelled;
    private boolean destroyed;
    private CompletableFuture<Void> export;
    private SharedPreferences job;
    private NotificationManager notifications;
    private Transformer transformer;
    private PowerManager.WakeLock wakeLock;
    private File workDir;
    private boolean workStarted;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile String stage = "Starting";

    @Override
    public void onCreate() {
        super.onCreate();
        job = getSharedPreferences("job", MODE_PRIVATE);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "Video processing", NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (CANCEL.equals(intent.getAction())) {
            cancelWork();
            if (!active) stopSelf();
            return START_NOT_STICKY;
        }
        if (!RUN.equals(intent.getAction()) || active) return START_NOT_STICKY;
        if (!ProcessingGate.reserveQuick(this)) {
            job.edit().putBoolean("running", false).putString("status",
                    "Video processing is already running or stopping. Wait for that task to finish, then try again.").apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        cancelled = false;
        active = true;
        owner = this;
        int type = Build.VERSION.SDK_INT >= 35 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        if (Build.VERSION.SDK_INT >= 35 && (intent.getBooleanExtra("ai", false)
                || intent.getBooleanExtra("captions", false) || intent.getBooleanExtra("posting", false))) {
            type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;   // network calls to the AI provider
        }
        try {
            startForeground(NOTIFICATION, notification("Starting video processing"), type);
            wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Piksy:VideoProcessing");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(TimeUnit.HOURS.toMillis(6));
            job.edit().putBoolean("running", true).putString("status", "Starting video processing").apply();
            worker.submit(() -> process(intent));
            return START_NOT_STICKY;
        } catch (RuntimeException e) {
            ProcessingGate.releaseQuick(this);
            active = false;
            owner = null;
            job.edit().putBoolean("running", false).putString("status",
                    "Android could not start background processing. Reopen Piksy and try again.").apply();
            stopSelf();
            return START_NOT_STICKY;
        }
    }

    @android.annotation.SuppressLint("ApplySharedPref")   // job state must be on disk before the next step
    private void process(Intent options) {
        // Only the start check is locked: onDestroy takes the same lock on the main
        // thread, and rendering itself needs the main thread.
        synchronized (this) {
            if (destroyed) {
                ProcessingGate.releaseQuick(this);
                return;
            }
            workStarted = true;
        }
        try {
            workDir = new File(getCacheDir(), "processing-" + UUID.randomUUID());
            cleanWorkDir();
            if (!workDir.exists() && !workDir.mkdirs()) throw new IOException("Unable to create temporary storage.");
            Uri source = Uri.parse(options.getStringExtra("source"));
            int seconds = options.getIntExtra("seconds", 30);
            int count = options.getIntExtra("count", 5);
            if (seconds < 10 || seconds > 300 || count < 1 || count > 20) throw new IOException("Invalid clip settings.");

            long duration;
            boolean hasAudio;
            try (MediaMetadataRetriever metadata = new MediaMetadataRetriever()) {
                metadata.setDataSource(this, source);
                String value = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (value == null || !"yes".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))) {
                    throw new IOException("Choose a playable video file.");
                }
                duration = Long.parseLong(value);
                hasAudio = "yes".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO));
            }
            if (duration <= 0) throw new IOException("The source video is empty.");

            boolean highlights = options.getBooleanExtra("ai", false);
            boolean captions = options.getBooleanExtra("captions", false);
            boolean posting = options.getBooleanExtra("posting", false);
            List<Timeline.Span> transcript = new ArrayList<>();
            if (highlights || captions || posting) {
                if (!hasAudio) throw new IOException("This video has no audio. Turn off captions and use sequential mode.");
                String key = KeyStore.read(this);
                if (key.isEmpty()) throw new IOException("Add your Groq API key first.");
                ai = new GroqClient(key);
                int language = options.getIntExtra("language", 0);
                String lang = language == 0 ? "hi" : language == 1 ? "en" : "";
                int total = (int) ((duration + CHUNK_MS - 1) / CHUNK_MS);
                for (long offset = 0; offset < duration; offset += CHUNK_MS) {
                    check();
                    int chunk = (int) (offset / CHUNK_MS + 1);
                    File audio = new File(workDir, "audio.m4a");
                    update("Extracting audio on phone · " + chunk + "/" + total);
                    try {
                        transform(source, offset, Math.min(duration, offset + CHUNK_MS), audio, true, Collections.emptyList());
                        check();
                        update("Transcribing with Groq · " + chunk + "/" + total);
                        transcript.addAll(ai.transcribe(audio, offset, lang));
                    } finally {
                        audio.delete();
                    }
                }
                transcript.sort(Comparator.comparingLong(span -> span.start));
                if (transcript.isEmpty()) {
                    throw new IOException("No speech was detected. Use sequential mode without captions for silent video.");
                }
            }
            check();

            List<Timeline.Span> clips;
            if (highlights) {
                update("Selecting AI highlights");
                clips = ai.highlights(transcript, count, seconds, options.getStringExtra("brief"), duration);
                if (clips.isEmpty()) throw new IOException("No matching complete clips found. Try a broader brief or longer clip length.");
            } else {
                clips = Timeline.sequential(duration, seconds * 1000L);
            }

            List<Timeline.Span> captionTrack = transcript;
            int captionLanguage = options.getIntExtra("captionLanguage", 0);
            if (captions && captionLanguage != 0) {
                // Translate only the cues the clips actually show.
                List<Timeline.Span> selected = new ArrayList<>();
                for (Timeline.Span cue : transcript) {
                    for (Timeline.Span clip : clips) {
                        if (cue.start < clip.end && cue.end > clip.start) {
                            selected.add(cue);
                            break;
                        }
                    }
                }
                update("Preparing translated captions");
                captionTrack = ai.captionLanguage(selected, captionLanguage);
            }

            String batch = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            JSONArray exports = new JSONArray(job.getString("exports", "[]"));
            for (int i = 0; i < clips.size(); i++) {
                check();
                Timeline.Span clip = clips.get(i);
                String title = clip.text.split("\n", 2)[0];
                JSONObject post = null;
                if (posting) {
                    update("Preparing posting text · " + (i + 1) + "/" + clips.size());
                    try {
                        post = ai.postingText(transcript, clip);
                    } catch (Exception e) {
                        check();
                        update("Posting text unavailable for this clip; continuing video export");
                    }
                }
                List<Effect> effects = effects(options, captionTrack, clip, title);
                File video = new File(workDir, "clip.mp4");
                update("Rendering on phone · " + (i + 1) + "/" + clips.size());
                transform(source, clip.start, clip.end, video, false, effects);
                check();
                update("Saving clip · " + (i + 1) + "/" + clips.size());
                Uri uri = publish(video, "Piksy_" + batch + "_" + (i + 1) + ".mp4");
                JSONObject entry = new JSONObject().put("uri", uri.toString()).put("title", title).put("posting", post)
                        .put("start_ms", clip.start).put("end_ms", clip.end);
                exports.put(entry);
                job.edit().putString("exports", exports.toString()).commit();
                NativeExports.record(this, entry);
                video.delete();
            }
            update("Done · " + clips.size() + " clips saved to Movies/Piksy");
        } catch (Exception error) {
            if (cancelled || error instanceof InterruptedException || error instanceof CancellationException) {
                update("Cancelled. Completed clips are saved.");
            } else {
                update("Processing stopped: " + readable(error) + " Completed clips are saved.");
            }
        } finally {
            finish();
        }
    }

    /** Stops any Transformer, clears temporary files and releases the service. */
    @android.annotation.SuppressLint("ApplySharedPref")   // job state must be on disk before the next step
    private void finish() {
        CompletableFuture<Void> stopped = new CompletableFuture<>();
        main.post(() -> {
            if (transformer != null) {
                transformer.cancel();
                transformer = null;
            }
            stopped.complete(null);
        });
        try {
            stopped.get(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // The main thread is gone or busy; continue releasing everything else.
        }
        cleanWorkDir();
        if (workDir != null) workDir.delete();
        ai = null;
        if (owner == this) job.edit().putBoolean("running", false).commit();
        ProcessingGate.releaseQuick(this);
        main.post(() -> {
            if (owner != this) return;
            releaseWakeLock();
            active = false;
            owner = null;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        });
    }

    private List<Effect> effects(Intent options, List<Timeline.Span> transcript, Timeline.Span clip, String title) throws IOException {
        List<Effect> effects = new ArrayList<>();
        int shape = options.getIntExtra("shape", 0);   // 0 9:16 crop, 1 9:16 fit, 2 4:5 crop, 3 original
        if (shape != 3) {
            effects.add(Presentation.createForAspectRatio(shape == 2 ? 0.8f : 0.5625f,
                    shape == 1 ? Presentation.LAYOUT_SCALE_TO_FIT : Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP));
            effects.add(Presentation.createForHeight(shape == 2 ? 900 : 1280));
        }
        List<TextureOverlay> overlays = new ArrayList<>();
        CaptionStyle style = new CaptionStyle(options.getIntExtra("captionLook", 1),
                options.getIntExtra("captionPosition", 0), options.getIntExtra("captionSize", 100));
        if (options.getBooleanExtra("captions", false)) {
            overlays.add(new CaptionOverlay(Timeline.relativeCaptions(transcript, clip), style, false));
        }
        if (options.getBooleanExtra("headline", true)) {
            String shortTitle = title.length() > 85 ? title.substring(0, 85) : title;
            overlays.add(new CaptionOverlay(Collections.singletonList(new Timeline.Span(0L, clip.end - clip.start, shortTitle)),
                    new CaptionStyle(1, 2, 80), true));
        }
        if (options.getBooleanExtra("watermark", true)) {
            StaticOverlaySettings placement = new StaticOverlaySettings.Builder()
                    .setBackgroundFrameAnchor(0.78f, 0.86f).setAlphaScale(0.4f).build();
            String logo = options.getStringExtra("logo");
            if (logo != null && !logo.isEmpty()) {
                Bitmap bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(), Uri.parse(logo)),
                        (decoder, info, ignored) -> {
                            // A watermark never needs more than 128 px; decode it small.
                            int width = info.getSize().getWidth();
                            int height = info.getSize().getHeight();
                            float scale = Math.min(128.0f / width, 128.0f / height);
                            decoder.setTargetSize(Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)));
                            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        });
                overlays.add(BitmapOverlay.createStaticBitmapOverlay(bitmap, placement));
            } else {
                overlays.add(TextOverlay.createStaticTextOverlay(CaptionOverlay.styled("PIKSY", new CaptionStyle(0, 2, 60)), placement));
            }
        }
        if (!overlays.isEmpty()) effects.add(new OverlayEffect(overlays));
        return effects;
    }

    /** Runs one Transformer export on the main looper and waits for it (30 min cap). */
    private void transform(Uri source, long start, long end, File output, boolean audioOnly, List<Effect> effects) throws Exception {
        check();
        if (output.exists() && !output.delete()) throw new IOException("Cannot replace temporary file.");
        CompletableFuture<Void> done = new CompletableFuture<>();
        main.post(() -> startExport(done, source, start, end, audioOnly, effects, output));
        try {
            done.get(30, TimeUnit.MINUTES);
            check();
            if (!output.isFile() || output.length() == 0) throw new IOException("The phone produced an empty output file.");
        } catch (TimeoutException e) {
            throw new IOException("The phone took too long to encode this clip. Try a shorter clip.", e);
        }
    }

    private void startExport(CompletableFuture<Void> done, Uri source, long start, long end, boolean audioOnly,
                             List<Effect> effects, File output) {
        if (cancelled) {
            done.cancel(false);
            return;
        }
        try {
            export = done;
            MediaItem media = new MediaItem.Builder().setUri(source)
                    .setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(start).setEndPositionMs(end).build())
                    .build();
            EditedMediaItem edited = new EditedMediaItem.Builder(media).setRemoveVideo(audioOnly)
                    .setEffects(new Effects(Collections.emptyList(), effects)).build();
            transformer = new Transformer.Builder(this).setLooper(Looper.getMainLooper())
                    .setAudioMimeType(MimeTypes.AUDIO_AAC).setVideoMimeType(MimeTypes.VIDEO_H264)
                    .addListener(new Transformer.Listener() {
                        @Override public void onCompleted(Composition composition, ExportResult result) {
                            transformer = null;
                            export = null;
                            done.complete(null);
                        }

                        @Override public void onError(Composition composition, ExportResult result, ExportException error) {
                            transformer = null;
                            export = null;
                            done.completeExceptionally(error);
                        }
                    }).build();
            transformer.start(edited, output.getAbsolutePath());
            pollProgress(done);
        } catch (Exception e) {
            done.completeExceptionally(e);
        }
    }

    private void pollProgress(CompletableFuture<Void> done) {
        if (done.isDone() || transformer == null) return;
        ProgressHolder progress = new ProgressHolder();
        if (transformer.getProgress(progress) == Transformer.PROGRESS_STATE_AVAILABLE) {
            String message = stage + " · " + progress.progress + "%";
            job.edit().putString("status", message).apply();
            notifyStatus(message);
        }
        main.postDelayed(() -> pollProgress(done), 1000L);
    }

    private Uri publish(File file, String name) throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, MimeTypes.VIDEO_MP4);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Piksy");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Could not create a gallery export. Check free storage.");
        try {
            try (InputStream input = new FileInputStream(file);
                 OutputStream output = getContentResolver().openOutputStream(uri)) {
                if (output == null) throw new IOException("Could not open gallery storage.");
                byte[] buffer = new byte[65536];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    check();
                    output.write(buffer, 0, read);
                }
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (getContentResolver().update(uri, values, null, null) != 1) throw new IOException("Could not finalize gallery export.");
            return uri;
        } catch (Exception e) {
            getContentResolver().delete(uri, null, null);
            throw e;
        }
    }

    private void update(String message) {
        if (owner != this) return;
        stage = message;
        job.edit().putString("status", message).apply();
        notifyStatus(message);
    }

    private void notifyStatus(String message) {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            notifications.notify(NOTIFICATION, notification(message));
        }
    }

    private Notification notification(String message) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent cancel = PendingIntent.getService(this, 1, new Intent(this, ProcessingService.class).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_upload)
                .setContentTitle("Piksy").setContentText(message).setContentIntent(open).setOngoing(true)
                .addAction(new Notification.Action.Builder((Icon) null, "Cancel", cancel).build()).build();
    }

    private void cancelWork() {
        cancelled = true;
        if (transformer != null) {
            transformer.cancel();
            transformer = null;
        }
        if (export != null) {
            export.cancel(false);
            export = null;
        }
        GroqClient current = ai;
        if (current != null) new Thread(current::cancel, "piksy-cancel").start();   // disconnect off the main thread
    }

    private void check() {
        if (cancelled || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    private void cleanWorkDir() {
        File[] files = workDir == null ? null : workDir.listFiles();
        if (files != null) for (File file : files) file.delete();
    }

    private String readable(Exception error) {
        Throwable cause = error instanceof ExecutionException ? error.getCause() : error;
        if (cause instanceof ExportException) {
            return "This phone could not process the video (" + ((ExportException) cause).getErrorCodeName()
                    + "). Try a standard H.264/AAC MP4 or a different frame setting.";
        }
        if (cause instanceof SecurityException) return "Video access expired. Choose the source again.";
        return cause == null || cause.getMessage() == null ? "Unexpected media error." : cause.getMessage();
    }

    // Android 15+ ends long foreground work; stop cleanly instead of being killed.
    @Override public void onTimeout(int startId, int fgsType) {
        cancelWork();
        update("Android's processing time limit was reached. Completed clips are saved.");
        job.edit().putBoolean("running", false).apply();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        synchronized (this) {
            destroyed = true;
            if (!workStarted) ProcessingGate.releaseQuick(this);
        }
        cancelWork();
        releaseWakeLock();
        if (owner == this) {
            active = false;
            owner = null;
        }
        worker.shutdownNow();
        super.onDestroy();
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
