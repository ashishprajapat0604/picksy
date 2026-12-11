package com.piksy.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;

/** Quick editor · Beta: the earlier native Media3 editor, opened from Saved clips. */
public class MainActivity extends Activity {
    private static final int PICK_VIDEO = 10;
    private static final int NOTIFICATIONS = 11;
    private static final int PICK_LOGO = 12;
    private static final int PICK_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
    private EditText brief;
    private Button cancel;
    private Spinner captionLanguage;
    private Spinner captionLook;
    private Spinner captionPosition;
    private TextView captionPreview;
    private Spinner captionSize;
    private CheckBox captions;
    private Button choose;
    private EditText count;
    private Button generate;
    private CheckBox headline;
    private Spinner language;
    private Uri logo;
    private Spinner mode;
    private CheckBox posting;
    private SharedPreferences prefs;
    private LinearLayout results;
    private EditText seconds;
    private Spinner shape;
    private Uri source;
    private TextView sourceLabel;
    private TextView status;
    private CheckBox watermark;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String rendered = "";
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            update();
            main.postDelayed(this, 1000L);
        }
    };

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("studio", MODE_PRIVATE);
        String saved = prefs.getString("source", "");
        if (!saved.isEmpty()) source = Uri.parse(saved);
        String savedLogo = prefs.getString("logo", "");
        if (!savedLogo.isEmpty()) logo = Uri.parse(savedLogo);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(11, 11, 12));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(root);
        ScrollView scroll = new ScrollView(this);
        root.addView(scroll);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(12), dp(20), dp(24));
        scroll.addView(content);

        content.addView(text("Piksy", 32));
        content.addView(text("Long video → ready-to-post shorts", 18));
        content.addView(text("Videos are edited on this phone. AI features send audio and transcript text directly to Groq.", 14));
        content.addView(button("AI key", view -> showKey()));
        content.addView(text("Source video", 20));
        sourceLabel = text(source == null ? "Choose a video from your phone." : prefs.getString("sourceName", "Video selected"), 14);
        content.addView(sourceLabel);
        choose = button("Choose video", view -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .setType("video/*").addCategory(Intent.CATEGORY_OPENABLE).addFlags(PICK_FLAGS), PICK_VIDEO));
        content.addView(choose);
        content.addView(button("Preview source video", view -> {
            if (source == null) {
                toast("Choose a video first.");
                return;
            }
            try {
                startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(source, "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            } catch (ActivityNotFoundException e) {
                toast("Install a video player to preview the source.");
            }
        }));

        content.addView(text("Clip settings", 20));
        mode = spinner(content, "Mode", new String[]{"Sequential parts · offline", "AI highlights"});
        shape = spinner(content, "Frame", new String[]{"9:16 · fill and crop", "9:16 · fit whole video", "4:5 · fill and crop", "Original"});
        language = spinner(content, "Source language", new String[]{"Hindi", "English", "Auto-detect"});
        brief = field(content, "Describe the moments you want (optional)", prefs.getString("brief", ""), false);
        seconds = field(content, "Seconds per clip (10–300)", prefs.getString("seconds", "30"), true);
        count = field(content, "Number of AI highlights (1–20)", prefs.getString("count", "5"), true);
        captions = new CheckBox(this);
        captions.setText(R.string.burn_captions);
        captions.setChecked(prefs.getBoolean("captions", false));
        content.addView(captions);
        captionLanguage = spinner(content, "Caption language", new String[]{"Original language", "English translation", "Hinglish · Latin letters", "Original + English"});
        captionLook = spinner(content, "Caption appearance", new String[]{"White with shadow", "Dark box", "Bold yellow", "White box"});
        captionPosition = spinner(content, "Caption position", new String[]{"Bottom", "Middle", "Top"});
        captionSize = spinner(content, "Caption size", new String[]{"80%", "100%", "120%", "140%"});
        captionLanguage.setSelection(prefs.getInt("captionLanguage", 0));
        captionLook.setSelection(prefs.getInt("captionLook", 1));
        captionPosition.setSelection(prefs.getInt("captionPosition", 0));
        captionSize.setSelection(prefs.getInt("captionSize", 1));
        captionPreview = text("", 18);
        captionPreview.setGravity(Gravity.CENTER);
        captionPreview.setBackgroundColor(Color.rgb(40, 40, 44));
        captionPreview.setMinHeight(dp(140));
        content.addView(captionPreview);
        AdapterView.OnItemSelectedListener styleListener = new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                previewCaption();
            }

            @Override public void onNothingSelected(AdapterView<?> parent) {
            }
        };
        for (Spinner control : new Spinner[]{captionLanguage, captionLook, captionPosition, captionSize}) {
            control.setOnItemSelectedListener(styleListener);
        }
        previewCaption();
        headline = new CheckBox(this);
        headline.setText(R.string.show_headline);
        headline.setChecked(prefs.getBoolean("headline", true));
        content.addView(headline);
        posting = new CheckBox(this);
        posting.setText(R.string.generate_post);
        posting.setChecked(prefs.getBoolean("posting", false));
        content.addView(posting);
        watermark = new CheckBox(this);
        watermark.setText(R.string.add_watermark);
        watermark.setChecked(prefs.getBoolean("watermark", true));
        content.addView(watermark);
        content.addView(button("Choose custom logo", view -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .setType("image/*").addCategory(Intent.CATEGORY_OPENABLE).addFlags(PICK_FLAGS), PICK_LOGO)));
        content.addView(button("Use Piksy watermark", view -> {
            logo = null;
            prefs.edit().remove("logo").apply();
            toast("Piksy watermark selected.");
        }));
        mode.setSelection(prefs.getInt("mode", 0));
        shape.setSelection(prefs.getInt("shape", 0));
        language.setSelection(prefs.getInt("language", 0));
        generate = button("Generate clips", view -> generate());
        content.addView(generate);
        cancel = button("Cancel processing", view ->
                startService(new Intent(this, ProcessingService.class).setAction(ProcessingService.CANCEL)));
        content.addView(cancel);
        status = text("", 15);
        content.addView(status);
        content.addView(text("Exported clips", 20));
        results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        content.addView(results);
        content.addView(button("Open Piksy videos", view -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video/*"));
            } catch (ActivityNotFoundException e) {
                toast("Find your clips in Movies/Piksy using your gallery.");
            }
        }));
    }

    private void generate() {
        if (ProcessingGate.studioBusy()) {
            toast("Finish or cancel the Studio task before using the Quick editor.");
            return;
        }
        if (source == null) {
            toast("Choose a video first.");
            return;
        }
        try {
            int length = Integer.parseInt(seconds.getText().toString());
            int number = Integer.parseInt(count.getText().toString());
            if (length < 10 || length > 300 || number < 1 || number > 20) throw new IllegalArgumentException();
            boolean ai = mode.getSelectedItemPosition() == 1;
            if ((ai || captions.isChecked() || posting.isChecked()) && KeyStore.read(this).isEmpty()) {
                toast("Add a Groq key for AI highlights or captions.");
                showKey();
                return;
            }
            prefs.edit().putString("brief", brief.getText().toString()).putString("seconds", "" + length)
                    .putString("count", "" + number).putInt("mode", mode.getSelectedItemPosition())
                    .putInt("shape", shape.getSelectedItemPosition()).putInt("language", language.getSelectedItemPosition())
                    .putInt("captionLanguage", captionLanguage.getSelectedItemPosition())
                    .putInt("captionLook", captionLook.getSelectedItemPosition())
                    .putInt("captionPosition", captionPosition.getSelectedItemPosition())
                    .putInt("captionSize", captionSize.getSelectedItemPosition())
                    .putBoolean("watermark", watermark.isChecked()).putBoolean("posting", posting.isChecked())
                    .putBoolean("captions", captions.isChecked()).putBoolean("headline", headline.isChecked()).apply();
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATIONS);
            }
            Intent intent = new Intent(this, ProcessingService.class).setAction(ProcessingService.RUN)
                    .putExtra("source", source.toString()).putExtra("seconds", length).putExtra("count", number)
                    .putExtra("ai", ai).putExtra("captions", captions.isChecked()).putExtra("headline", headline.isChecked())
                    .putExtra("shape", shape.getSelectedItemPosition()).putExtra("language", language.getSelectedItemPosition())
                    .putExtra("captionLanguage", captionLanguage.getSelectedItemPosition())
                    .putExtra("captionLook", captionLook.getSelectedItemPosition())
                    .putExtra("captionPosition", captionPosition.getSelectedItemPosition())
                    .putExtra("captionSize", captionSize.getSelectedItemPosition() * 20 + 80)
                    .putExtra("watermark", watermark.isChecked()).putExtra("logo", logo == null ? "" : logo.toString())
                    .putExtra("posting", posting.isChecked()).putExtra("brief", brief.getText().toString());
            startForegroundService(intent);
            generate.setEnabled(false);
        } catch (NumberFormatException e) {
            toast("Enter valid clip lengths and counts.");
        } catch (IllegalArgumentException e) {
            toast("Use 10–300 seconds and 1–20 highlights.");
        } catch (Exception e) {
            toast("Unable to start: " + e.getMessage());
        }
    }

    private void showKey() {
        EditText key = new EditText(this);
        key.setSingleLine(true);
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setHint("Groq API key");
        try {
            key.setText(KeyStore.read(this));
        } catch (Exception e) {
            toast("Saved key unavailable; enter it again.");
        }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Groq API key")
                .setMessage("Stored encrypted on this phone. Audio goes to Groq for transcription; transcript text goes to Groq for highlight selection. Leave blank to remove the key. Sequential cuts without captions work offline.")
                .setView(key).setPositiveButton("Save", null).setNegativeButton("Cancel", null).create();
        // Our own click handler, so a failed save keeps the dialog open.
        dialog.setOnShowListener(shown -> dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(view -> {
            try {
                KeyStore.save(this, key.getText().toString().trim());
                dialog.dismiss();
            } catch (Exception e) {
                key.setError("Could not save key. Try again.");
            }
        }));
        dialog.show();
    }

    private void previewCaption() {
        int target = captionLanguage.getSelectedItemPosition();
        String sample = target == 1 ? "Every story has a moment."
                : target == 2 ? "Har kahaani mein ek pal hota hai."
                : target == 3 ? "हर कहानी में एक पल होता है।\nEvery story has a moment."
                : "हर कहानी में एक पल होता है।";
        CaptionStyle style = new CaptionStyle(captionLook.getSelectedItemPosition(),
                captionPosition.getSelectedItemPosition(), captionSize.getSelectedItemPosition() * 20 + 80);
        captionPreview.setText(CaptionOverlay.styled(sample, style));
        int vertical = style.position == 0 ? Gravity.BOTTOM : style.position == 2 ? Gravity.TOP : Gravity.CENTER_VERTICAL;
        captionPreview.setGravity(vertical | Gravity.CENTER_HORIZONTAL);
    }

    private void update() {
        SharedPreferences job = getSharedPreferences("job", MODE_PRIVATE);
        boolean running = ProcessingService.active;
        String message = job.getString("status", "Choose a video to begin.");
        if (!running && job.getBoolean("running", false)) {
            message = "Processing was interrupted. Completed exports are saved; generate again to restart.";
        }
        status.setText(message);
        generate.setEnabled(!running && !ProcessingGate.studioBusy());
        choose.setEnabled(!running);
        cancel.setVisibility(running ? View.VISIBLE : View.GONE);
        String data = job.getString("exports", "[]");
        if (data.equals(rendered)) return;
        rendered = data;
        results.removeAllViews();
        try {
            JSONArray list = new JSONArray(data);
            for (int i = list.length() - 1; i >= 0; i--) {
                JSONObject item = list.getJSONObject(i);
                Uri uri = Uri.parse(item.getString("uri"));
                String postText = formatPost(item.optJSONObject("posting"));
                results.addView(text(item.getString("title"), 16));
                if (!postText.isEmpty()) {
                    results.addView(button("Copy post title, caption and hashtags", view -> {
                        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Piksy post", postText));
                        if (Build.VERSION.SDK_INT < 33) toast("Posting text copied.");
                    }));
                }
                results.addView(button("Play clip", view -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                    } catch (ActivityNotFoundException e) {
                        toast("Install a video player to preview clips.");
                    }
                }));
                results.addView(button("Share clip", view -> {
                    Intent share = new Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    if (!postText.isEmpty()) share.putExtra(Intent.EXTRA_TEXT, postText);
                    share.setClipData(ClipData.newRawUri("Piksy clip", uri));
                    startActivity(Intent.createChooser(share, "Share clip"));
                }));
                results.addView(button("Delete clip", view -> {
                    if (ProcessingService.active || ProcessingGate.studioBusy()) {
                        toast("Wait for processing to finish before deleting exports.");
                        return;
                    }
                    new AlertDialog.Builder(this).setTitle("Delete exported clip?")
                            .setMessage("This removes the clip from your phone and export history.")
                            .setNegativeButton("Keep clip", null)
                            .setPositiveButton("Delete", (dialog, which) -> deleteClip(uri)).show();
                }));
            }
        } catch (Exception e) {
            toast("Could not load export history.");
        }
    }

    private void deleteClip(Uri uri) {
        if (ProcessingService.active || ProcessingGate.studioBusy()) {
            toast("Wait for processing to finish before deleting exports.");
            return;
        }
        try {
            getContentResolver().delete(uri, null, null);
            SharedPreferences job = getSharedPreferences("job", MODE_PRIVATE);
            JSONArray old = new JSONArray(job.getString("exports", "[]"));
            JSONArray remaining = new JSONArray();
            for (int i = 0; i < old.length(); i++) {
                JSONObject item = old.getJSONObject(i);
                if (!uri.toString().equals(item.getString("uri"))) remaining.put(item);
            }
            job.edit().putString("exports", remaining.toString()).apply();
            NativeExports.forget(this, uri);
            update();
        } catch (Exception e) {
            toast("Unable to delete clip. You can remove it from your gallery.");
        }
    }

    private String formatPost(JSONObject post) {
        if (post == null) return "";
        StringBuilder text = new StringBuilder(post.optString("title"));
        text.append("\n\n").append(post.optString("caption")).append("\n\n");
        JSONArray tags = post.optJSONArray("hashtags");
        if (tags != null) {
            for (int i = 0; i < tags.length(); i++) text.append(tags.optString(i)).append(' ');
        }
        return text.toString().trim();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if ((request != PICK_VIDEO && request != PICK_LOGO) || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri selected = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(selected, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException e) {
            toast("Keep the source file available while processing.");
        }
        if (request == PICK_LOGO) {
            logo = selected;
            prefs.edit().putString("logo", logo.toString()).apply();
            toast("Custom logo selected. It will replace the Piksy watermark.");
            return;
        }
        source = selected;
        String name = "Video selected";
        try (Cursor cursor = getContentResolver().query(source, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
        } catch (Exception ignored) {
            // The provider does not expose a display name; keep the generic label.
        }
        prefs.edit().putString("source", source.toString()).putString("sourceName", name).apply();
        sourceLabel.setText(name);
    }

    @Override
    protected void onResume() {
        super.onResume();
        main.post(refresh);
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(refresh);
        super.onPause();
    }

    private TextView text(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(Color.rgb(244, 243, 240));
        view.setPadding(0, dp(10), 0, dp(10));
        return view;
    }

    private Button button(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(listener);
        return button;
    }

    private Spinner spinner(LinearLayout parent, String label, String[] values) {
        parent.addView(text(label, 14));
        Spinner spinner = new Spinner(this);
        spinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, values));
        parent.addView(spinner);
        return spinner;
    }

    private EditText field(LinearLayout parent, String label, String value, boolean numeric) {
        parent.addView(text(label, 14));
        EditText input = new EditText(this);
        input.setText(value);
        if (numeric) input.setInputType(InputType.TYPE_CLASS_NUMBER);
        parent.addView(input);
        return input;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toast(String value) {
        Toast.makeText(this, value, Toast.LENGTH_LONG).show();
    }
}
