package com.videoshrink;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Finds "dead" moments: stretches of at least 3 seconds where the audio is quiet AND the picture
 * does not change. Returns the ranges (in milliseconds) that should be KEPT.
 */
final class Analyzer {

    interface Callback {
        void progress(String message, int percent);
    }

    private static final int SIZE = 48; // frames are shrunk to 48x48 for comparison

    static List<long[]> find(Context c, Uri uri, long durMs, boolean hasAudio,
                             Callback cb, AtomicBoolean cancel) throws Exception {
        List<long[]> all = new ArrayList<>();
        all.add(new long[]{0, durMs});

        int n = (int) Math.ceil(durMs / 1000.0);
        if (n < 6) return all; // too short to bother

        cb.progress("Listening for silence...", 0);
        double[] rms = hasAudio ? audioLevels(c, uri, n, cancel) : new double[n];
        if (cancel.get()) return all;

        boolean[] still = stillFrames(c, uri, n, cb, cancel);
        if (cancel.get()) return all;

        // Adaptive silence threshold: a bit above the quietest 10% of the video.
        double[] sorted = rms.clone();
        Arrays.sort(sorted);
        double floor = sorted[(int) (n * 0.10)];
        double threshold = Math.min(1200, Math.max(250, floor * 2.0));

        boolean[] dead = new boolean[n];
        for (int i = 0; i < n; i++) {
            dead[i] = rms[i] < threshold && still[i];
        }

        // Runs of dead seconds that last at least 3 s become cuts (keeping 0.5 s of padding).
        List<long[]> cuts = new ArrayList<>();
        int i = 0;
        while (i < n) {
            if (!dead[i]) {
                i++;
                continue;
            }
            int j = i;
            while (j < n && dead[j]) j++;
            if (j - i >= 3) {
                long s = (i == 0) ? 0 : i * 1000L + 500;
                long e = (j == n) ? durMs : j * 1000L - 500;
                if (e - s >= 1500) cuts.add(new long[]{s, e});
            }
            i = j;
        }
        if (cuts.isEmpty()) return all;

        List<long[]> keep = new ArrayList<>();
        long pos = 0;
        for (long[] cut : cuts) {
            if (cut[0] - pos >= 400) keep.add(new long[]{pos, cut[0]});
            pos = cut[1];
        }
        if (durMs - pos >= 400) keep.add(new long[]{pos, durMs});

        long kept = 0;
        for (long[] k : keep) kept += k[1] - k[0];
        // Safety net: if almost everything would be removed, the detection is probably wrong.
        if (keep.isEmpty() || kept < durMs * 0.05) return all;
        return keep;
    }

    /** Root-mean-square loudness of each second of audio (0 .. 32768). */
    private static double[] audioLevels(Context c, Uri uri, int buckets, AtomicBoolean cancel)
            throws Exception {
        double[] sumSq = new double[buckets];
        long[] count = new long[buckets];

        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            ex.setDataSource(c, uri, null);
            int track = -1;
            MediaFormat fmt = null;
            String mime = null;
            for (int t = 0; t < ex.getTrackCount(); t++) {
                MediaFormat f = ex.getTrackFormat(t);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) {
                    track = t;
                    fmt = f;
                    mime = m;
                    break;
                }
            }
            if (track < 0) return new double[buckets]; // no audio: everything counts as quiet

            ex.selectTrack(track);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(fmt, null, null, 0);
            codec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false, outDone = false;
            while (!outDone && !cancel.get()) {
                if (!inDone) {
                    int ib = codec.dequeueInputBuffer(10000);
                    if (ib >= 0) {
                        ByteBuffer buf = codec.getInputBuffer(ib);
                        int size = ex.readSampleData(buf, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(ib, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            codec.queueInputBuffer(ib, 0, size, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int ob = codec.dequeueOutputBuffer(info, 10000);
                if (ob >= 0) {
                    if (info.size > 0) {
                        ByteBuffer out = codec.getOutputBuffer(ob);
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        ShortBuffer sb = out.order(ByteOrder.nativeOrder()).asShortBuffer();
                        int bucket = (int) (info.presentationTimeUs / 1_000_000L);
                        if (bucket >= 0 && bucket < buckets) {
                            while (sb.hasRemaining()) {
                                short s = sb.get();
                                sumSq[bucket] += (double) s * s;
                                count[bucket]++;
                            }
                        }
                    }
                    codec.releaseOutputBuffer(ob, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                }
            }
        } finally {
            try {
                if (codec != null) {
                    codec.stop();
                    codec.release();
                }
            } catch (Exception ignored) {
            }
            ex.release();
        }

        double[] rms = new double[buckets];
        for (int i = 0; i < buckets; i++) {
            rms[i] = count[i] > 0 ? Math.sqrt(sumSq[i] / count[i]) : 0;
        }
        return rms;
    }

    /** still[i] is true when the picture in second i is (almost) identical to second i-1. */
    private static boolean[] stillFrames(Context c, Uri uri, int n, Callback cb,
                                         AtomicBoolean cancel) throws Exception {
        boolean[] still = new boolean[n];
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(c, uri);
            int[] prev = null;
            int[] pixels = new int[SIZE * SIZE];
            for (int i = 0; i < n; i++) {
                if (cancel.get()) break;
                Bitmap b = r.getScaledFrameAtTime((i * 1000L + 500L) * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST, SIZE, SIZE);
                if (b == null) {
                    prev = null;
                    continue;
                }
                if (b.getWidth() != SIZE || b.getHeight() != SIZE) {
                    Bitmap scaled = Bitmap.createScaledBitmap(b, SIZE, SIZE, true);
                    if (scaled != b) b.recycle();
                    b = scaled;
                }
                b.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE);
                b.recycle();

                int[] luma = new int[SIZE * SIZE];
                for (int k = 0; k < luma.length; k++) {
                    int p = pixels[k];
                    int red = (p >> 16) & 0xFF, green = (p >> 8) & 0xFF, blue = p & 0xFF;
                    luma[k] = (red * 299 + green * 587 + blue * 114) / 1000;
                }
                if (prev != null) {
                    long diff = 0;
                    for (int k = 0; k < luma.length; k++) diff += Math.abs(luma[k] - prev[k]);
                    still[i] = diff / (double) luma.length < 1.5;
                }
                prev = luma;

                if (i % 4 == 0) {
                    cb.progress("Scanning picture: " + i + " of " + n + " s", 10 + (int) (90.0 * i / n));
                }
            }
        } finally {
            r.release();
        }
        return still;
    }
}
