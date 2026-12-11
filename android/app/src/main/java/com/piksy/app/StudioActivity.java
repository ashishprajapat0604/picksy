package com.piksy.app;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import java.util.concurrent.*;

/** The original Studio runs against a private Python/FFmpeg engine on this device. */
public final class StudioActivity extends Activity {
    private static final int PICK_FILE = 701;
    private static final int NOTIFICATIONS = 702;
    private static final int BACKGROUND = Color.rgb(11, 11, 12);
    private static final int TEXT = Color.rgb(244, 243, 240);
    private static final ExecutorService DOWNLOADS = Executors.newSingleThreadExecutor();
    private static final int MAX_DRAFT_BYTES = 100_000;
    private static final String[] DRAFT_FIELDS = {
            "preset", "src", "quality", "mode", "lenMin", "lenMax", "count", "autoCount",
            "partLen", "partLabel", "podStyle", "hostColor", "guestColor", "burn", "layout", "lang", "pos",
            "style", "accent", "capColor", "words", "capSize", "titleSize", "posHi", "posEn", "hindiFont", "latinFont",
            "showTitle", "council", "kit", "aspect", "fit", "model", "titleStyle", "titleFont", "titleColor",
            "logoScale", "logoOpacity", "piksyMark"
    };
    private FrameLayout root;
    private WebView browser;
    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private ValueCallback<Uri[]> fileCallback;
    private boolean destroyed;
    private android.window.OnBackInvokedCallback backCallback;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);
        if (Build.VERSION.SDK_INT >= 30) root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = this::handleBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) controller.setSystemBarsAppearance(0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
        startStudio();
    }

    private void startStudio() {
        showLoading("Starting your on-device Studio…", false);
        StudioRuntime.prepare(this).whenComplete((address, failure) -> runOnUiThread(() -> {
            if (destroyed || isFinishing()) return;
            if (failure != null) {
                Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
                String message = cause.getMessage();
                showLoading("Studio could not start.\n" + (message == null ? "Close and reopen Piksy to try again." : message), true);
                return;
            }
            openStudio(address);
            requestNotificationPermission();
        }));
    }

    private void showLoading(String message, boolean error) {
        root.removeAllViews();
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        int space = dp(28);
        content.setPadding(space, space, space, space);
        TextView brand = new TextView(this);
        brand.setText("Piksy"); brand.setTextColor(TEXT); brand.setTextSize(34);
        brand.setTypeface(null, android.graphics.Typeface.BOLD);
        content.addView(brand);
        TextView description = new TextView(this);
        description.setText(message); description.setTextColor(Color.rgb(163, 162, 158));
        description.setTextSize(15); description.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams words = new LinearLayout.LayoutParams(-1, -2);
        words.topMargin = dp(20); content.addView(description, words);
        if (error) {
            Button retry = new Button(this); retry.setText("Try again");
            retry.setOnClickListener(view -> startStudio()); content.addView(retry);
        } else {
            ProgressBar progress = new ProgressBar(this);
            progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(TEXT));
            LinearLayout.LayoutParams indicator = new LinearLayout.LayoutParams(dp(28), dp(28));
            indicator.topMargin = dp(28); content.addView(progress, indicator);
        }
        root.addView(content, new FrameLayout.LayoutParams(-1, -1));
    }

    @android.annotation.SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void openStudio(String address) {
        browser = new WebView(this);
        browser.setBackgroundColor(BACKGROUND);
        WebSettings settings = browser.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(true);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setUserAgentString(settings.getUserAgentString() + " PiksyAndroid/1.1");
        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(browser, false);
        WebView.setWebContentsDebuggingEnabled((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0);
        browser.addJavascriptInterface(new StudioBridge(), "AndroidStudio");
        browser.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String target = request.getUrl().toString();
                if (StudioRuntime.isLocal(target)) return false;
                if (request.isForMainFrame()) openExternal(request.getUrl());
                return true;
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (StudioRuntime.isLocal(request.getUrl().toString())) return null;
                String scheme = request.getUrl().getScheme();
                if (!request.isForMainFrame() && ("data".equals(scheme) || "blob".equals(scheme))) return null;
                return new WebResourceResponse("text/plain", "UTF-8", 403, "External resource blocked",
                        java.util.Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
            }
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (!StudioRuntime.isLocal(url)) view.stopLoading();
            }
            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) Toast.makeText(StudioActivity.this,
                        "The local Studio connection was interrupted. Reopen Piksy if it does not recover.", Toast.LENGTH_LONG).show();
            }
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                root.removeView(view); view.destroy(); browser = null;
                showLoading("The Studio display was closed by Android. Completed clips remain saved.", true);
                return true;
            }
        });
        browser.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent pick = params.createIntent().setAction(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                if (pick.getType() == null || pick.getType().isEmpty()) pick.setType("*/*");
                try { startActivityForResult(pick, PICK_FILE); }
                catch (ActivityNotFoundException error) {
                    fileCallback.onReceiveValue(null); fileCallback = null;
                    Toast.makeText(StudioActivity.this, "No file picker is available on this phone.", Toast.LENGTH_LONG).show();
                }
                return true;
            }
            @Override public boolean onCreateWindow(WebView view, boolean dialog, boolean userGesture, Message message) {
                if (!userGesture) return false;
                WebView popup = new WebView(StudioActivity.this);
                popup.setWebViewClient(new WebViewClient() {
                    @Override public boolean shouldOverrideUrlLoading(WebView unused, WebResourceRequest request) {
                        openExternal(request.getUrl()); popup.destroy(); return true;
                    }
                });
                ((WebView.WebViewTransport) message.obj).setWebView(popup); message.sendToTarget();
                return true;
            }
            @Override public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) { callback.onCustomViewHidden(); return; }
                customView = view; customViewCallback = callback;
                browser.setVisibility(View.GONE);
                root.addView(view, new FrameLayout.LayoutParams(-1, -1));
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            @Override public void onHideCustomView() { hideCustomView(); }
        });
        browser.setDownloadListener((url, userAgent, disposition, mime, length) -> {
            if (!StudioRuntime.isLocal(url)) return;
            Context context = getApplicationContext();
            Toast.makeText(this, "Saving to this phone…", Toast.LENGTH_SHORT).show();
            DOWNLOADS.execute(() -> {
                String result;
                try {
                    NativeExports.saveDownload(context, url, mime, disposition);
                    result = mime != null && mime.startsWith("video/") ? "Saved to Movies/Piksy" : "Saved to Downloads/Piksy";
                } catch (Exception failure) { result = failure.getMessage() == null ? "The download could not be saved." : failure.getMessage(); }
                String text = result;
                runOnUiThread(() -> { if (!destroyed) Toast.makeText(this, text, Toast.LENGTH_LONG).show(); });
            });
        });
        root.removeAllViews(); root.addView(browser, new FrameLayout.LayoutParams(-1, -1));
        cookies.setCookie(address, "piksy_session=" + StudioRuntime.token() + "; Path=/; HttpOnly; SameSite=Strict", success -> {
            cookies.flush();
            if (!destroyed && browser != null) browser.loadUrl(address + "/");
        });
    }

    private void openExternal(Uri target) {
        if (!"https".equalsIgnoreCase(target.getScheme())) return;
        try { startActivity(new Intent(Intent.ACTION_VIEW, target).addCategory(Intent.CATEGORY_BROWSABLE)); }
        catch (ActivityNotFoundException error) { Toast.makeText(this, "Install a browser to open this link.", Toast.LENGTH_SHORT).show(); }
    }
    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("notifications-asked", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("notifications-asked", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATIONS);
        }
    }
    private int dp(int size) { return Math.round(getResources().getDisplayMetrics().density * size); }
    private void hideCustomView() {
        if (customView == null) return;
        root.removeView(customView); customView = null;
        if (browser != null) browser.setVisibility(View.VISIBLE);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (customViewCallback != null) customViewCallback.onCustomViewHidden();
        customViewCallback = null;
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_FILE && fileCallback != null) {
            fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
            fileCallback = null;
        }
    }
    // API 29–32 need this callback; API 33+ use OnBackInvokedDispatcher above.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() {
        handleBack();
    }
    private void handleBack() {
        if (customView != null) hideCustomView();
        else if (browser != null && browser.canGoBack()) browser.goBack();
        else finish();
    }
    @Override public void onDestroy() {
        destroyed = true;
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null)
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        if (fileCallback != null) { fileCallback.onReceiveValue(null); fileCallback = null; }
        hideCustomView();
        if (browser != null) {
            root.removeView(browser); browser.removeJavascriptInterface("AndroidStudio"); browser.destroy(); browser = null;
        }
        super.onDestroy();
    }
    private final class StudioBridge {
        @JavascriptInterface public String readDraft() {
            String saved = getSharedPreferences("studio-ui", MODE_PRIVATE).getString("draft", "");
            return saved != null && saved.getBytes(StandardCharsets.UTF_8).length <= MAX_DRAFT_BYTES ? saved : "";
        }
        // This runs on WebView's bridge thread and flushes before reporting a saved draft.
        @android.annotation.SuppressLint("ApplySharedPref")
        @JavascriptInterface public void saveDraft(String raw) {
            if (raw == null || raw.length() > MAX_DRAFT_BYTES || raw.getBytes(StandardCharsets.UTF_8).length > MAX_DRAFT_BYTES)
                throw new IllegalArgumentException("The editor draft is too large.");
            try {
                JSONObject incoming = new JSONObject(raw);
                if (incoming.optInt("version") != 1) throw new IllegalArgumentException("Unsupported draft version.");
                JSONObject original = incoming.getJSONObject("state"), state = new JSONObject();
                // Keep only editor settings. Provider setup, files and job state have separate storage.
                for (String field : DRAFT_FIELDS) {
                    Object value = original.opt(field);
                    if (value instanceof String || value instanceof Number || value instanceof Boolean) state.put(field, value);
                }
                JSONObject positions = new JSONObject(), sourcePositions = original.optJSONObject("xy");
                for (String overlay : new String[]{"cap", "capEn", "title", "part", "logo"}) {
                    JSONObject position = sourcePositions == null ? null : sourcePositions.optJSONObject(overlay);
                    double x = position == null ? Double.NaN : position.optDouble("x", Double.NaN);
                    double y = position == null ? Double.NaN : position.optDouble("y", Double.NaN);
                    positions.put(overlay, Double.isFinite(x) && Double.isFinite(y)
                            ? new JSONObject().put("x", x).put("y", y) : JSONObject.NULL);
                }
                state.put("xy", positions);
                JSONObject saved = new JSONObject().put("version", 1).put("savedAt", incoming.optLong("savedAt"))
                        .put("state", state);
                for (String field : new String[]{"url", "brief", "seriesTitle"}) {
                    Object value = incoming.opt(field);
                    saved.put(field, value instanceof String ? value : "");
                }
                if (!getSharedPreferences("studio-ui", MODE_PRIVATE).edit().putString("draft", saved.toString()).commit())
                    throw new IllegalStateException("The draft could not be saved.");
            } catch (org.json.JSONException malformed) {
                throw new IllegalArgumentException("The editor draft is invalid.", malformed);
            }
        }
        @android.annotation.SuppressLint("ApplySharedPref")
        @JavascriptInterface public void clearDraft() {
            if (!getSharedPreferences("studio-ui", MODE_PRIVATE).edit().remove("draft").commit())
                throw new IllegalStateException("The draft could not be removed.");
        }
        @JavascriptInterface public String readTheme() {
            String theme = getSharedPreferences("studio-ui", MODE_PRIVATE).getString("theme", "dark");
            return "light".equals(theme) ? "light" : "dark";
        }
        @JavascriptInterface public void saveTheme(String theme) {
            if (!"light".equals(theme) && !"dark".equals(theme)) throw new IllegalArgumentException("Choose a light or dark theme.");
            getSharedPreferences("studio-ui", MODE_PRIVATE).edit().putString("theme", theme).apply();
        }
        @JavascriptInterface public void openLibrary() { runOnUiThread(() -> { if (!destroyed) NativeExports.showLibrary(StudioActivity.this); }); }
        @JavascriptInterface public String engineInfo() { return StudioRuntime.info(); }
        @JavascriptInterface public void cancelJob() { StudioRuntime.cancelJobs(); }
        @JavascriptInterface public void copyText(String text) {
            if (text == null || text.length() > 1_048_576) throw new IllegalArgumentException("Text is too large to copy.");
            runOnUiThread(() -> {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Piksy", text));
                if (Build.VERSION.SDK_INT < 33) Toast.makeText(StudioActivity.this, "Copied", Toast.LENGTH_SHORT).show();
            });
        }
        @JavascriptInterface public void saveText(String name, String text, String mime) {
            if (name == null || name.length() > 240 || text == null || text.length() > 1_048_576)
                throw new IllegalArgumentException("This text export is too large.");
            Context context = getApplicationContext();
            DOWNLOADS.execute(() -> {
                String result;
                try { NativeExports.saveText(context, name, text, mime); result = "Saved to Downloads/Piksy"; }
                catch (Exception error) { result = "The text export could not be saved. Check free storage."; }
                String message = result;
                runOnUiThread(() -> { if (!destroyed) Toast.makeText(StudioActivity.this, message, Toast.LENGTH_LONG).show(); });
            });
        }
    }
}
