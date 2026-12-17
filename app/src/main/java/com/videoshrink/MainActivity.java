package com.videoshrink;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaCodecInfo;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.effect.Presentation;
import androidx.media3.transformer.AudioEncoderSettings;
import androidx.media3.transformer.Codec;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;

import com.google.common.collect.ImmutableList;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {

    private static final int REQ_PICK = 1;
    private static final int MAX_PASSES = 4;

    private static final int COLOR_PRIMARY = Color.parseColor("#4F46E5");
    private static final int COLOR_TEXT = Color.parseColor("#1F2937");
    private static final int COLOR_MUTED = Color.parseColor("#6B7280");
    private static final int COLOR_CARD = Color.parseColor("#F3F4F6");

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    // ---- widgets
    private TextView infoView, statusView, resultView;
    private EditText targetInput;
    private Switch trimSwitch, hevcSwitch;
    private Button pickBtn, startBtn, cancelBtn, openBtn, shareBtn;
    private ProgressBar progressBar;

    // ---- source video
    private Uri srcUri;
    private String srcName = "video";
    private long srcBytes, durMs, srcBitrate;
    private int dispW, dispH;
    private double srcFps = 30;
    private boolean hasAudio;

    // ---- current job
    private List<long[]> keep = new ArrayList<>();
    private long keptMs;
    private long targetBytes;
    private int audioBps;
    private boolean useHevc;
    private boolean capped;
    private long curVideoBps;
    private int curShort;
    private int passNumber;
    private Transformer transformer;
    private File passFile;
    private final List<File> passFiles = new ArrayList<>();
    private File bestFile;
    private long bestBytes;
    private int bestShort;
    private long bestVideoBps;
    private Uri resultUri;

    private final Runnable pollProgress = new Runnable() {
        @Override
        public void run() {
            Transformer t = transformer;
            if (t == null) return;
            ProgressHolder holder = new ProgressHolder();
            int state = t.getProgress(holder);
            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                int pct = 30 + (int) (holder.progress * 0.7);
                progressBar.setProgress(Math.min(100, pct));
            }
            ui.postDelayed(this, 500);
        }
    };

    // =====================================================================================
    // UI
    // =====================================================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView label(String text, int sp, boolean bold, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTextColor(primary ? Color.WHITE : COLOR_PRIMARY);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(12));
        shape.setColor(primary ? COLOR_PRIMARY : Color.parseColor("#E0E7FF"));
        b.setBackground(shape);
        b.setPadding(dp(16), dp(12), dp(16), dp(12));
        return b;
    }

    private LinearLayout.LayoutParams lp(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        return p;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(36), dp(20), dp(28));
        scroll.addView(root);

        root.addView(label("Video Shrink", 28, true, COLOR_TEXT));
        root.addView(label("Pick a video, type the size you need. It cuts the dead moments "
                + "and compresses until the file fits.", 14, false, COLOR_MUTED), lp(4));

        pickBtn = button("1. Choose video", false);
        pickBtn.setOnClickListener(v -> pickVideo());
        root.addView(pickBtn, lp(20));

        infoView = label("No video selected yet.", 14, false, COLOR_TEXT);
        infoView.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable card = new GradientDrawable();
        card.setCornerRadius(dp(12));
        card.setColor(COLOR_CARD);
        infoView.setBackground(card);
        root.addView(infoView, lp(10));

        root.addView(label("2. Target size (MB)", 14, true, COLOR_TEXT), lp(20));
        targetInput = new EditText(this);
        targetInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        targetInput.setHint("e.g. 25");
        targetInput.setTextSize(20);
        root.addView(targetInput, lp(2));

        LinearLayout presets = new LinearLayout(this);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        int[] sizes = {8, 10, 25, 50, 100};
        for (int s : sizes) {
            Button b = button(String.valueOf(s), false);
            b.setTextSize(14);
            final int val = s;
            b.setOnClickListener(v -> targetInput.setText(String.valueOf(val)));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            p.rightMargin = dp(6);
            presets.addView(b, p);
        }
        root.addView(presets, lp(6));

        trimSwitch = new Switch(this);
        trimSwitch.setText("Trim dead moments (silent AND still)");
        trimSwitch.setChecked(true);
        trimSwitch.setTextSize(15);
        root.addView(trimSwitch, lp(18));

        hevcSwitch = new Switch(this);
        hevcSwitch.setText("Use HEVC (sharper at small sizes, may not play everywhere)");
        hevcSwitch.setTextSize(15);
        root.addView(hevcSwitch, lp(10));

        startBtn = button("3. Start", true);
        startBtn.setOnClickListener(v -> startJob());
        root.addView(startBtn, lp(22));

        cancelBtn = button("Cancel", false);
        cancelBtn.setVisibility(View.GONE);
        cancelBtn.setOnClickListener(v -> cancelJob());
        root.addView(cancelBtn, lp(8));

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setVisibility(View.GONE);
        root.addView(progressBar, lp(14));

        statusView = label("", 14, false, COLOR_MUTED);
        root.addView(statusView, lp(6));

        resultView = label("", 15, false, COLOR_TEXT);
        resultView.setVisibility(View.GONE);
        resultView.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable card2 = new GradientDrawable();
        card2.setCornerRadius(dp(12));
        card2.setColor(Color.parseColor("#ECFDF5"));
        resultView.setBackground(card2);
        root.addView(resultView, lp(14));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        openBtn = button("Play", false);
        shareBtn = button("Share", false);
        openBtn.setVisibility(View.GONE);
        shareBtn.setVisibility(View.GONE);
        openBtn.setOnClickListener(v -> openResult());
        shareBtn.setOnClickListener(v -> shareResult());
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        p1.rightMargin = dp(8);
        actions.addView(openBtn, p1);
        actions.addView(shareBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(actions, lp(10));

        setContentView(scroll);
    }

    private void setBusy(boolean busy) {
        pickBtn.setEnabled(!busy);
        startBtn.setEnabled(!busy);
        targetInput.setEnabled(!busy);
        trimSwitch.setEnabled(!busy);
        hevcSwitch.setEnabled(!busy);
        cancelBtn.setVisibility(busy ? View.VISIBLE : View.GONE);
        progressBar.setVisibility(busy ? View.VISIBLE : View.GONE);
        if (busy) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            resultView.setVisibility(View.GONE);
            openBtn.setVisibility(View.GONE);
            shareBtn.setVisibility(View.GONE);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void status(String s) {
        statusView.setText(s);
    }

    // =====================================================================================
    // Picking and probing the video
    // =====================================================================================

    private void pickVideo() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("video/*");
        startActivityForResult(i, REQ_PICK);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK && resultCode == RESULT_OK && data != null && data.getData() != null) {
            loadVideo(data.getData());
        }
    }

    private void loadVideo(Uri uri) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(this, uri);
            durMs = parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            int w = (int) parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int h = (int) parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            int rot = (int) parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            if (rot == 90 || rot == 270) {
                int t = w;
                w = h;
                h = t;
            }
            dispW = w;
            dispH = h;
            srcBitrate = parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE));
            hasAudio = "yes".equals(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO));
            long frames = parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT));
            srcFps = (frames > 0 && durMs > 0) ? frames * 1000.0 / durMs : 30;
            if (srcFps < 10 || srcFps > 120) srcFps = 30;
        } catch (Exception e) {
            Toast.makeText(this, "Could not read that video.", Toast.LENGTH_LONG).show();
            return;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
        if (durMs <= 0 || dispW <= 0 || dispH <= 0) {
            Toast.makeText(this, "That file does not look like a video.", Toast.LENGTH_LONG).show();
            return;
        }

        srcName = "video";
        srcBytes = -1;
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && !c.isNull(ni)) srcName = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) srcBytes = c.getLong(si);
            }
        } catch (Exception ignored) {
        }
        if (srcBytes <= 0) {
            try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
                if (pfd != null) srcBytes = pfd.getStatSize();
            } catch (Exception ignored) {
            }
        }
        if (srcBitrate <= 0 && srcBytes > 0) srcBitrate = (long) (srcBytes * 8000.0 / durMs);

        srcUri = uri;
        infoView.setText(srcName + "\n"
                + formatBytes(srcBytes) + "  |  " + formatDuration(durMs) + "  |  "
                + dispW + "x" + dispH);
        resultView.setVisibility(View.GONE);
        openBtn.setVisibility(View.GONE);
        shareBtn.setVisibility(View.GONE);
        status("");
        if (srcBytes > 0 && targetInput.getText().length() == 0) {
            targetInput.setText(String.valueOf(Math.max(1, (int) (srcBytes / 1048576L / 2))));
        }
    }

    // =====================================================================================
    // Job: analyse -> compress (repeat until the size fits)
    // =====================================================================================

    private void startJob() {
        if (srcUri == null) {
            Toast.makeText(this, "Choose a video first.", Toast.LENGTH_SHORT).show();
            return;
        }
        double mb;
        try {
            mb = Double.parseDouble(targetInput.getText().toString().trim().replace(',', '.'));
        } catch (Exception e) {
            mb = 0;
        }
        if (mb < 0.3) {
            Toast.makeText(this, "Type a target size in MB (at least 0.3).", Toast.LENGTH_SHORT).show();
            return;
        }
        targetBytes = (long) (mb * 1024 * 1024);
        useHevc = hevcSwitch.isChecked();
        final boolean doTrim = trimSwitch.isChecked();

        cancelled.set(false);
        passNumber = 0;
        bestFile = null;
        bestBytes = 0;
        capped = false;
        cleanupPassFiles();
        setBusy(true);
        progressBar.setProgress(0);
        status(doTrim ? "Analysing video..." : "Preparing...");

        final Uri uri = srcUri;
        bg.execute(() -> {
            List<long[]> ranges = new ArrayList<>();
            ranges.add(new long[]{0, durMs});
            String note = "";
            if (doTrim) {
                try {
                    ranges = Analyzer.find(this, uri, durMs, hasAudio, (msg, pct) -> ui.post(() -> {
                        status(msg);
                        progressBar.setProgress((int) (pct * 0.3));
                    }), cancelled);
                } catch (Exception e) {
                    note = "Could not analyse this video, so nothing was trimmed.";
                }
            }
            if (cancelled.get()) return;
            final List<long[]> finalRanges = ranges;
            final String finalNote = note;
            ui.post(() -> {
                keep = finalRanges;
                keptMs = 0;
                for (long[] r : keep) keptMs += r[1] - r[0];
                long removed = durMs - keptMs;
                String msg = removed > 1000
                        ? "Removed " + formatDuration(removed) + " of dead footage. "
                        : "No dead moments found. ";
                planAndStart(msg + finalNote);
            });
        });
    }

    private void planAndStart(String prefix) {
        double keptSec = keptMs / 1000.0;
        double budgetBits = targetBytes * 8.0 * 0.97; // keep 3% back for the MP4 container
        audioBps = !hasAudio ? 0 : (budgetBits / keptSec < 400_000 ? 48_000 : 96_000);
        long videoBps = (long) (budgetBits / keptSec - audioBps);
        if (videoBps < 50_000) videoBps = 50_000;

        // Never re-encode at a higher bitrate than the original already had.
        if (srcBitrate > 0 && videoBps > srcBitrate * 0.9) {
            videoBps = (long) (srcBitrate * 0.9);
            capped = true;
        }
        curVideoBps = videoBps;
        beginPass(1, prefix);
    }

    private int pickShortSide(long videoBps) {
        int srcShort = Math.min(dispW, dispH);
        int srcLong = Math.max(dispW, dispH);
        double bitsPerPixel = useHevc ? 0.05 : 0.07;
        int[] ladder = {2160, 1440, 1080, 720, 540, 480, 360, 288, 240, 180, 144};
        List<Integer> options = new ArrayList<>();
        options.add(srcShort);
        for (int s : ladder) if (s < srcShort) options.add(s);
        for (int s : options) {
            double longSide = s * (double) srcLong / srcShort;
            if (videoBps >= bitsPerPixel * s * longSide * srcFps) return s;
        }
        return options.get(options.size() - 1);
    }

    private void beginPass(int n, String prefix) {
        if (cancelled.get()) return;
        passNumber = n;
        curShort = pickShortSide(curVideoBps);
        int srcShort = Math.min(dispW, dispH);

        passFile = new File(getCacheDir(), "pass" + n + ".mp4");
        passFile.delete();
        passFiles.add(passFile);

        List<Effect> videoEffects = new ArrayList<>();
        if (curShort < srcShort) {
            videoEffects.add(dispW <= dispH
                    ? Presentation.createForWidth(curShort)
                    : Presentation.createForHeight(curShort));
        }
        Effects effects = new Effects(new ArrayList<>(), videoEffects);

        List<EditedMediaItem> items = new ArrayList<>();
        for (long[] r : keep) {
            MediaItem.Builder mb = new MediaItem.Builder().setUri(srcUri);
            boolean whole = r[0] <= 0 && r[1] >= durMs;
            if (!whole) {
                mb.setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(r[0])
                        .setEndPositionMs(r[1])
                        .build());
            }
            items.add(new EditedMediaItem.Builder(mb.build()).setEffects(effects).build());
        }
        Composition composition = new Composition.Builder(
                ImmutableList.of(new EditedMediaItemSequence(ImmutableList.copyOf(items)))).build();

        VideoEncoderSettings videoSettings = new VideoEncoderSettings.Builder()
                .setBitrate((int) Math.min(curVideoBps, Integer.MAX_VALUE))
                .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                .build();
        DefaultEncoderFactory.Builder ef = new DefaultEncoderFactory.Builder(this)
                .setRequestedVideoEncoderSettings(videoSettings);
        if (audioBps > 0) {
            ef.setRequestedAudioEncoderSettings(
                    new AudioEncoderSettings.Builder().setBitrate(audioBps).build());
        }
        Codec.EncoderFactory encoderFactory = ef.build();

        transformer = new Transformer.Builder(this)
                .setVideoMimeType(useHevc ? MimeTypes.VIDEO_H265 : MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoderFactory)
                .addListener(new Transformer.Listener() {
                    @Override
                    public void onCompleted(Composition c, ExportResult result) {
                        onPassDone();
                    }

                    @Override
                    public void onError(Composition c, ExportResult result, ExportException e) {
                        onPassFailed(e);
                    }
                })
                .build();

        status(prefix + "\nCompressing (pass " + n + " of up to " + MAX_PASSES + "): "
                + curShort + "p, " + (curVideoBps / 1000) + " kbps...");
        transformer.start(composition, passFile.getAbsolutePath());
        ui.removeCallbacks(pollProgress);
        ui.postDelayed(pollProgress, 500);
    }

    private String lastPrefix() {
        return keptMs < durMs - 1000
                ? "Removed " + formatDuration(durMs - keptMs) + " of dead footage. "
                : "No dead moments found. ";
    }

    private void onPassDone() {
        ui.removeCallbacks(pollProgress);
        transformer = null;
        if (cancelled.get()) return;

        long len = passFile.length();
        boolean newOk = len <= targetBytes;
        boolean bestOk = bestFile != null && bestBytes <= targetBytes;
        boolean take = bestFile == null
                || (newOk && !bestOk)
                || (newOk && bestOk && len > bestBytes)
                || (!newOk && !bestOk && len < bestBytes);
        if (take) {
            bestFile = passFile;
            bestBytes = len;
            bestShort = curShort;
            bestVideoBps = curVideoBps;
        }

        boolean tooBig = len > targetBytes;
        boolean tooSmall = len < targetBytes * 0.90 && !capped;
        if ((tooBig || tooSmall) && passNumber < MAX_PASSES) {
            double keptSec = keptMs / 1000.0;
            double audioBytes = audioBps / 8.0 * keptSec;
            double want = targetBytes * 0.985 - audioBytes;
            double have = len - audioBytes;
            double ratio = (have > 1000 && want > 0) ? want / have : (targetBytes * 0.985) / len;
            long next = (long) (curVideoBps * ratio);
            if (next < 50_000) next = 50_000;
            if (srcBitrate > 0 && next > srcBitrate * 0.9) next = (long) (srcBitrate * 0.9);
            if (Math.abs(next - curVideoBps) > curVideoBps * 0.01) {
                curVideoBps = next;
                progressBar.setProgress(30);
                beginPass(passNumber + 1, lastPrefix() + "Result was " + formatBytes(len)
                        + ", adjusting.");
                return;
            }
        }
        finish();
    }

    private void onPassFailed(ExportException e) {
        ui.removeCallbacks(pollProgress);
        transformer = null;
        if (cancelled.get()) return;
        if (bestFile != null) {
            finish(); // an earlier pass worked, use it
            return;
        }
        setBusy(false);
        status("Compression failed: " + e.getMessage()
                + "\nTry again, or switch HEVC off, or turn trimming off.");
        cleanupPassFiles();
    }

    private void finish() {
        status("Saving to your gallery...");
        progressBar.setProgress(98);
        final File src = bestFile;
        final long bytes = bestBytes;
        final int shortSide = bestShort;
        final long vbps = bestVideoBps;
        final double mb = targetBytes / 1048576.0;
        bg.execute(() -> {
            try {
                String base = srcName;
                int dot = base.lastIndexOf('.');
                if (dot > 0) base = base.substring(0, dot);
                String name = base + "_shrunk_" + String.format(Locale.US, "%.0f", mb) + "MB.mp4";

                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/VideoShrink");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri out = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
                if (out == null) throw new Exception("Could not create the output file.");
                try (InputStream in = new FileInputStream(src);
                     OutputStream os = getContentResolver().openOutputStream(out)) {
                    byte[] buf = new byte[1 << 16];
                    int r;
                    while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(out, done, null, null);
                resultUri = out;

                ui.post(() -> showResult(name, bytes, shortSide, vbps));
            } catch (Exception e) {
                ui.post(() -> {
                    setBusy(false);
                    status("Could not save the video: " + e.getMessage());
                });
            } finally {
                ui.post(this::cleanupPassFiles);
            }
        });
    }

    private void showResult(String name, long bytes, int shortSide, long vbps) {
        setBusy(false);
        progressBar.setVisibility(View.GONE);
        status("");
        boolean fits = bytes <= targetBytes;
        StringBuilder sb = new StringBuilder();
        sb.append(fits ? "Done!\n\n" : "Done, but slightly over the target.\n\n");
        sb.append("Original: ").append(formatBytes(srcBytes)).append(", ")
                .append(formatDuration(durMs)).append('\n');
        sb.append("Result: ").append(formatBytes(bytes)).append(", ")
                .append(formatDuration(keptMs)).append('\n');
        sb.append("Target: ").append(formatBytes(targetBytes)).append('\n');
        sb.append("Quality: ").append(shortSide).append("p at about ")
                .append(vbps / 1000).append(" kbps\n");
        if (capped && bytes < targetBytes * 0.9) {
            sb.append("\nThe video is already smaller than your target after trimming, "
                    + "so it was not squeezed further.\n");
        }
        if (!fits) {
            sb.append("\nThe target is very small for this length. Try a larger target, "
                    + "or turn on HEVC.\n");
        } else if (vbps < 250_000) {
            sb.append("\nThe target is small for this length, so quality will be low.\n");
        }
        sb.append("\nSaved in Movies/VideoShrink as ").append(name);
        resultView.setText(sb.toString());
        resultView.setVisibility(View.VISIBLE);
        openBtn.setVisibility(View.VISIBLE);
        shareBtn.setVisibility(View.VISIBLE);
    }

    private void cancelJob() {
        cancelled.set(true);
        ui.removeCallbacks(pollProgress);
        if (transformer != null) {
            try {
                transformer.cancel();
            } catch (Exception ignored) {
            }
            transformer = null;
        }
        cleanupPassFiles();
        setBusy(false);
        status("Cancelled.");
    }

    private void cleanupPassFiles() {
        for (File f : passFiles) {
            if (f != null) f.delete();
        }
        passFiles.clear();
    }

    private void openResult() {
        if (resultUri == null) return;
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(resultUri, "video/mp4");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "No video player found.", Toast.LENGTH_SHORT).show();
        }
    }

    private void shareResult() {
        if (resultUri == null) return;
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("video/mp4");
        i.putExtra(Intent.EXTRA_STREAM, resultUri);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, "Share video"));
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        cancelled.set(true);
        ui.removeCallbacks(pollProgress);
        if (transformer != null) {
            try {
                transformer.cancel();
            } catch (Exception ignored) {
            }
        }
        bg.shutdownNow();
    }

    // =====================================================================================
    // Helpers
    // =====================================================================================

    private static long parseLong(String s) {
        try {
            return s == null ? 0 : Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static String formatBytes(long b) {
        if (b <= 0) return "unknown size";
        if (b >= 1024L * 1024 * 1024) return String.format(Locale.US, "%.2f GB", b / 1073741824.0);
        return String.format(Locale.US, "%.1f MB", b / 1048576.0);
    }

    private static String formatDuration(long ms) {
        long s = Math.max(0, ms / 1000);
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0
                ? String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
                : String.format(Locale.US, "%d:%02d", m, sec);
    }
}
