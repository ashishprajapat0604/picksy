package com.piksy.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.mlkit.genai.common.DownloadCallback;
import com.google.mlkit.genai.common.FeatureStatus;
import com.google.mlkit.genai.common.GenAiException;
import com.google.mlkit.genai.prompt.Candidate;
import com.google.mlkit.genai.prompt.GenerateContentRequest;
import com.google.mlkit.genai.prompt.GenerateContentResponse;
import com.google.mlkit.genai.prompt.Generation;
import com.google.mlkit.genai.prompt.ImagePart;
import com.google.mlkit.genai.prompt.TextPart;
import com.google.mlkit.genai.prompt.java.GenerativeModelFutures;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONObject;

/**
 * Gemini Nano image understanding through AICore (ML Kit Prompt API).
 *
 * Only the Python engine reaches this, through NativeEngine, and only off the UI
 * thread. Every call blocks with a deadline and reports failure as data: a missing,
 * busy or blocked model can only ever mean "titles without visual notes", never a
 * failed job. AICore may refuse inference while Piksy is in the background, so a job
 * that runs with the app closed simply gets transcript-only titles.
 */
final class OnDeviceVision {
    private static final Object LOCK = new Object();
    private static final int BUSY_ATTEMPTS = 4;
    private static GenerativeModelFutures model;
    private static volatile String lastStatus = "checking";
    private static volatile String downloadProblem = "";

    private OnDeviceVision() { }

    private static GenerativeModelFutures model() {
        synchronized (LOCK) {
            if (model == null) model = GenerativeModelFutures.from(Generation.INSTANCE.getClient());
            return model;
        }
    }

    /** "available", "downloading", "downloadable" or "unavailable". Blocks briefly. */
    static String status() {
        String status;
        try {
            int feature = model().checkStatus().get(15, TimeUnit.SECONDS);
            switch (feature) {
                case FeatureStatus.AVAILABLE: status = "available"; break;
                case FeatureStatus.DOWNLOADING: status = "downloading"; break;
                case FeatureStatus.DOWNLOADABLE: status = "downloadable"; break;
                default: status = "unavailable";
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return lastStatus;
        } catch (Exception | LinkageError missing) {
            // No AICore, no Gemini Nano on this phone, or an incompatible system image.
            status = "unavailable";
        }
        lastStatus = status;
        return status;
    }

    /** Ask AICore to fetch the model now, so it is ready by the first job. */
    static void prepare() {
        if (!"downloadable".equals(status())) return;
        try {
            model().download(new DownloadCallback() {
                @Override public void onDownloadStarted(long bytes) { lastStatus = "downloading"; }
                @Override public void onDownloadCompleted() { lastStatus = "available"; downloadProblem = ""; }
                @Override public void onDownloadFailed(GenAiException error) {
                    downloadProblem = reason(error.getErrorCode());
                    lastStatus = "downloadable";
                }
            });
            lastStatus = "downloading";
        } catch (Exception | LinkageError ignored) {
            // The next job checks the status again and simply skips vision.
        }
    }

    /** For the "On this phone" panel; never blocks. */
    static String label() {
        switch (lastStatus) {
            case "available": return "Gemini Nano · ready";
            case "downloading": return "Gemini Nano · downloading";
            case "downloadable": return downloadProblem.isEmpty()
                    ? "Gemini Nano · not downloaded yet"
                    : "Gemini Nano · download failed (" + downloadProblem + ")";
            case "checking": return "Checking…";
            default: return "Not available on this phone";
        }
    }

    /** Describe one image. Returns {"ok":true,"text":…} or {"ok":false,"reason":…,"fatal":…}. */
    static String describe(String imagePath, String prompt, int timeoutSeconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(5, timeoutSeconds));
        try {
            Bitmap image = BitmapFactory.decodeFile(imagePath);
            if (image == null) return failure("frames could not be read", false);
            GenerateContentRequest.Builder builder =
                    new GenerateContentRequest.Builder(new ImagePart(image), new TextPart(prompt));
            builder.setTemperature(0.2f);
            builder.setTopK(16);
            builder.setMaxOutputTokens(200);
            GenerateContentRequest request = builder.build();
            for (int attempt = 1; ; attempt++) {
                long left = deadline - System.nanoTime();
                if (left <= 0) return failure("timed out", false);
                ListenableFuture<GenerateContentResponse> pending = model().generateContent(request);
                try {
                    List<Candidate> candidates = pending.get(left, TimeUnit.NANOSECONDS).getCandidates();
                    String text = candidates.isEmpty() ? null : candidates.get(0).getText();
                    if (text == null || text.trim().isEmpty()) return failure("empty answer", false);
                    return new JSONObject().put("ok", true).put("text", text.trim()).toString();
                } catch (TimeoutException late) {
                    pending.cancel(true);
                    return failure("timed out", false);
                } catch (ExecutionException failed) {
                    if (!(failed.getCause() instanceof GenAiException)) {
                        return failure(String.valueOf(failed.getCause()), false);
                    }
                    GenAiException error = (GenAiException) failed.getCause();
                    int code = error.getErrorCode();
                    if (code == GenAiException.ErrorCode.BUSY && attempt < BUSY_ATTEMPTS) {
                        Duration hint = error.getRetryDelay();
                        long wait = hint != null && !hint.isZero() && !hint.isNegative()
                                ? hint.toMillis() : 1000L << (attempt - 1);
                        long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                        if (wait >= remaining) return failure(reason(code), false);
                        Thread.sleep(wait);
                        continue;
                    }
                    return failure(reason(code), fatal(code));
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return failure("cancelled", true);
        } catch (Exception | LinkageError unavailable) {
            return failure("Gemini Nano is not available (" + unavailable.getClass().getSimpleName() + ")", true);
        }
    }

    /** Errors after which no later clip in the same job can succeed either. */
    private static boolean fatal(int code) {
        switch (code) {
            case GenAiException.ErrorCode.NOT_AVAILABLE:
            case GenAiException.ErrorCode.NOT_SUPPORTED:
            case GenAiException.ErrorCode.FEATURE_NOT_FOUND:
            case GenAiException.ErrorCode.AICORE_INCOMPATIBLE:
            case GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE:
            case GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE:
            case GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED:
            case GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED:
                return true;
            default:
                return false;
        }
    }

    private static String reason(int code) {
        switch (code) {
            case GenAiException.ErrorCode.BUSY: return "Gemini Nano is busy";
            case GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED:
                return "Android blocks on-device AI while Piksy is in the background; keep Piksy open";
            case GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED:
                return "the phone's on-device AI battery quota is used up for now";
            case GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE: return "not enough free storage";
            case GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE: return "AICore needs a system update";
            case GenAiException.ErrorCode.INVALID_INPUT_IMAGE: return "the frame image was rejected";
            case GenAiException.ErrorCode.REQUEST_TOO_LARGE: return "the request was too large";
            case GenAiException.ErrorCode.NOT_AVAILABLE:
            case GenAiException.ErrorCode.NOT_SUPPORTED:
            case GenAiException.ErrorCode.FEATURE_NOT_FOUND:
            case GenAiException.ErrorCode.AICORE_INCOMPATIBLE:
                return "Gemini Nano is not available on this phone";
            default: return "on-device AI error " + code;
        }
    }

    private static String failure(String reason, boolean fatal) {
        try {
            return new JSONObject().put("ok", false).put("reason", reason).put("fatal", fatal).toString();
        } catch (org.json.JSONException impossible) {
            return "{\"ok\":false,\"fatal\":true}";
        }
    }
}
