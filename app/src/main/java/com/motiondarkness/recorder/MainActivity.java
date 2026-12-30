package com.motiondarkness.recorder;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;

/** UI satu layar, dibuat programatis supaya tanpa dependency UI apa pun. */
public class MainActivity extends Activity {
    private static final int REQ_PROJECTION = 100;
    private static final int REQ_PERMISSIONS = 101;
    private static final int[] TARGETS = {480, 720, 1080};

    private static final int BG = Color.parseColor("#14161A");
    private static final int SURFACE = Color.parseColor("#1E2128");
    private static final int TEXT = Color.parseColor("#F2F3F5");
    private static final int MUTED = Color.parseColor("#9AA0AB");
    private static final int ACCENT = Color.parseColor("#E5484D");

    private SharedPreferences prefs;
    private Button[] resolutionButtons;
    private Button[] orientationButtons;
    private CheckBox internalCheck;
    private CheckBox micCheck;
    private CheckBox floatingCheck;
    private Button recordButton;
    private TextView statusText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("recorder", MODE_PRIVATE);
        setContentView(buildUi());
        RecorderService.setListener((recording, message) -> runOnUiThread(() -> {
            statusText.setText(message);
            refreshRecordButton(recording);
        }));
        refreshRecordButton(RecorderService.isRecording());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshRecordButton(RecorderService.isRecording());
    }

    private LinearLayout buildUi() {
        int pad = dp(24);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(pad, pad, pad, pad);

        TextView title = text("Darkness Recorder", 28, TEXT, true);
        root.addView(title);
        TextView subtitle = text("Perekam layar ringan · inti Rust · 30 fps", 14, MUTED, false);
        subtitle.setPadding(0, dp(4), 0, dp(28));
        root.addView(subtitle);

        root.addView(text("Resolusi", 13, MUTED, true));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, dp(20));
        resolutionButtons = new Button[TARGETS.length];
        for (int i = 0; i < TARGETS.length; i++) {
            final int target = TARGETS[i];
            Button b = new Button(this);
            b.setText(target + "p");
            b.setAllCaps(false);
            LinearLayout.LayoutParams lp =
                    new LinearLayout.LayoutParams(0, dp(52), 1f);
            if (i > 0) lp.leftMargin = dp(10);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                prefs.edit().putInt("target", target).apply();
                refreshResolutionButtons();
            });
            resolutionButtons[i] = b;
            row.addView(b);
        }
        root.addView(row);
        refreshResolutionButtons();

        root.addView(text("Orientasi video", 13, MUTED, true));
        LinearLayout orow = new LinearLayout(this);
        orow.setOrientation(LinearLayout.HORIZONTAL);
        orow.setPadding(0, dp(8), 0, dp(20));
        orientationButtons = new Button[2];
        String[] labels = {"Lanskap (game)", "Potret"};
        for (int i = 0; i < 2; i++) {
            final boolean landscape = i == 0;
            Button b = new Button(this);
            b.setText(labels[i]);
            b.setAllCaps(false);
            LinearLayout.LayoutParams lp =
                    new LinearLayout.LayoutParams(0, dp(52), 1f);
            if (i > 0) lp.leftMargin = dp(10);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                prefs.edit().putBoolean("landscape", landscape).apply();
                refreshOrientationButtons();
            });
            orientationButtons[i] = b;
            orow.addView(b);
        }
        root.addView(orow);
        refreshOrientationButtons();

        internalCheck = checkBox("Suara game (internal)", "internal", true);
        root.addView(internalCheck);

        micCheck = new CheckBox(this);
        micCheck.setText("Rekam suara mikrofon");
        micCheck.setTextColor(TEXT);
        micCheck.setTextSize(15);
        micCheck.setChecked(prefs.getBoolean("mic", false));
        micCheck.setOnCheckedChangeListener((v, checked) ->
                prefs.edit().putBoolean("mic", checked).apply());
        root.addView(micCheck);

        floatingCheck = checkBox("Ikon melayang saat merekam", "floating", true);
        root.addView(floatingCheck);

        TextView note = text(
                "Hasil tersimpan di Movies/DarknessRecorder. "
                        + "Ikon melayang bisa digeser, ketuk untuk berhenti. "
                        + "Suara game terekam bila game-nya mengizinkan. "
                        + "Kalau layar HP lebih kecil dari pilihanmu, "
                        + "resolusi mengikuti layar asli (tidak dipaksa upscale).",
                13, MUTED, false);
        note.setPadding(0, dp(16), 0, 0);
        root.addView(note);

        LinearLayout spacer = new LinearLayout(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(spacer);

        statusText = text("Siap merekam.", 14, MUTED, false);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(0, 0, 0, dp(14));
        root.addView(statusText);

        recordButton = new Button(this);
        recordButton.setAllCaps(false);
        recordButton.setTextSize(17);
        recordButton.setTypeface(Typeface.DEFAULT_BOLD);
        recordButton.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(60)));
        recordButton.setOnClickListener(v -> onRecordClicked());
        root.addView(recordButton);
        return root;
    }

    private void onRecordClicked() {
        if (RecorderService.isRecording()) {
            startService(new Intent(this, RecorderService.class)
                    .setAction(RecorderService.ACTION_STOP));
            return;
        }
        // Minta izin yang memang dipakai saja.
        java.util.List<String> needed = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if ((micCheck.isChecked() || internalCheck.isChecked())
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), REQ_PERMISSIONS);
            return;
        }
        checkOverlayThenProject();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_PERMISSIONS) return;
        if ((micCheck.isChecked() || internalCheck.isChecked())
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            statusText.setText("Izin audio ditolak, jadi suara game/mic tidak bisa direkam. "
                    + "Izinkan dulu, atau matikan kedua opsi suara.");
            return;
        }
        checkOverlayThenProject();
    }

    private void checkOverlayThenProject() {
        if (floatingCheck.isChecked() && !Settings.canDrawOverlays(this)) {
            statusText.setText("Izinkan \"tampil di atas aplikasi lain\" dulu ya, "
                    + "lalu kembali dan tekan Mulai lagi.");
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        requestProjection();
    }

    private CheckBox checkBox(String label, String prefKey, boolean defaultValue) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setTextColor(TEXT);
        cb.setTextSize(15);
        cb.setChecked(prefs.getBoolean(prefKey, defaultValue));
        cb.setOnCheckedChangeListener((v, checked) ->
                prefs.edit().putBoolean(prefKey, checked).apply());
        return cb;
    }

    private void refreshOrientationButtons() {
        boolean landscape = prefs.getBoolean("landscape", true);
        for (int i = 0; i < 2; i++) {
            boolean active = (i == 0) == landscape;
            orientationButtons[i].setTextColor(active ? Color.WHITE : MUTED);
            orientationButtons[i].setBackground(rounded(active ? ACCENT : SURFACE, 14));
        }
    }

    private void requestProjection() {
        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PROJECTION) return;
        if (resultCode != RESULT_OK || data == null) {
            statusText.setText("Izin rekam layar dibatalkan.");
            return;
        }
        Intent service = new Intent(this, RecorderService.class)
                .setAction(RecorderService.ACTION_START)
                .putExtra(RecorderService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(RecorderService.EXTRA_DATA, data)
                .putExtra(RecorderService.EXTRA_TARGET, prefs.getInt("target", 720))
                .putExtra(RecorderService.EXTRA_MIC, micCheck.isChecked())
                .putExtra(RecorderService.EXTRA_INTERNAL, internalCheck.isChecked())
                .putExtra(RecorderService.EXTRA_FLOATING, floatingCheck.isChecked())
                .putExtra(RecorderService.EXTRA_LANDSCAPE,
                        prefs.getBoolean("landscape", true));
        startForegroundService(service);
    }

    private void refreshResolutionButtons() {
        int selected = prefs.getInt("target", 720);
        for (int i = 0; i < TARGETS.length; i++) {
            boolean active = TARGETS[i] == selected;
            resolutionButtons[i].setTextColor(active ? Color.WHITE : MUTED);
            resolutionButtons[i].setBackground(rounded(active ? ACCENT : SURFACE, 14));
        }
    }

    private void refreshRecordButton(boolean recording) {
        recordButton.setText(recording ? "■  Berhenti merekam" : "●  Mulai merekam");
        recordButton.setTextColor(Color.WHITE);
        recordButton.setBackground(rounded(recording ? SURFACE : ACCENT, 16));
    }

    private TextView text(String value, int sizeSp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(value);
        tv.setTextSize(sizeSp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
