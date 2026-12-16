package local.djiunchained.voc;

import android.content.Context;
import android.graphics.Bitmap;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Object tracking + AI detection for the N3 video. Works on the NV21 frame the plugin already
 * builds (so no extra decoding). Boxes are painted straight into that frame before JPEG encoding.
 */
final class TrackEngine {
    private static final int TRACK_W = 256;

    final Tracker tracker = new Tracker();
    private interface Backend {
        boolean ready();
        java.util.List<Detector.Det> detect(Bitmap b);
        void close();
    }
    private volatile Backend backend;
    volatile String model = "none";
    private ExecutorService detExec;
    private final AtomicBoolean detBusy = new AtomicBoolean(false);
    private volatile List<Detector.Det> dets = new ArrayList<>();
    private volatile long detSeq = 0, detTimeMs = 0;
    private long detHandled = 0, lastDetMs = 0;
    volatile boolean detOn = true;
    volatile int detRate = 5;
    private volatile String trackLabel = null;
    private volatile float[] pendingInit = null;
    private volatile float[] pendingTap = null;
    private volatile boolean manualBox = false;
    private byte[] gray;
    private byte[] curNv; private int curOw, curOh;
    volatile String error = "";

    private Context appCtx;
    volatile int modelPref = 0;                     // 0 = YOLO11n, 1 = EfficientDet (chosen by the user, never switched automatically)
    private long lostSince = 0;

    // ---- NanoTrack (optional; falls back to the built-in tracker) ----
    private NanoTracker nano;
    private boolean nanoTried = false;
    volatile int trackerPref = 0;                    // 0 = NanoTrack (if available), 1 = built-in ZNCC
    private boolean nanoActive = false;              // nano was initialised on the current target
    private int nanoLow = 0;
    volatile String trackerName = "zncc";
    volatile String nanoError = "";

    private boolean wantNano() {
        if (trackerPref != 0) return false;
        if (!nanoTried && appCtx != null) {
            nanoTried = true;
            nano = new NanoTracker(appCtx);
            if (!nano.ready) nanoError = nano.error;
        }
        return nano != null && nano.ready;
    }
    private void initNano(byte[] nv, int ow, int oh, float x, float y, float w, float h) {
        nanoActive = false; nanoLow = 0;
        if (wantNano() && nano.init(nv, ow, oh, x, y, w, h)) { nanoActive = true; trackerName = "nano"; }
        else { trackerName = "zncc"; if (nano != null && !nano.ready) nanoError = nano.error; }
    }

    void start(Context ctx, int pref) {
        if (detExec != null) return;
        appCtx = ctx.getApplicationContext();
        modelPref = pref;
        detExec = Executors.newSingleThreadExecutor();
        detExec.execute(this::loadBackend);
    }

    /** Switch the detection model (runs on the detector thread, after any detection in progress). */
    void setModel(int pref) {
        if (pref == modelPref || detExec == null) return;
        modelPref = pref;
        final Backend old = backend;
        backend = null;
        model = "loading";
        detExec.execute(() -> {
            try { if (old != null) old.close(); } catch (Throwable ignored) { }
            loadBackend();
        });
    }

    private void loadBackend() {
        error = "";
        Context app = appCtx;
        if (modelPref == 0) {
            if (YoloDetector.present(app)) {
                final YoloDetector y = new YoloDetector(app);
                if (y.ready) {
                    backend = new Backend() {
                        public boolean ready() { return y.ready; }
                        public java.util.List<Detector.Det> detect(Bitmap b) { return y.detect(b); }
                        public void close() { y.close(); }
                    };
                    model = "yolo11n";
                    return;
                }
                error = y.error;
            } else {
                error = "yolo11n.tflite not in app";
            }
            model = "none";                          // YOLO was chosen but is not usable: do NOT silently switch
            return;
        }
        final Detector m = new Detector(app);
        if (!m.ready) { error = m.error; model = "none"; return; }
        backend = new Backend() {
            public boolean ready() { return m.ready; }
            public java.util.List<Detector.Det> detect(Bitmap b) { return m.detect(b); }
            public void close() { m.close(); }
        };
        model = "efficientdet";
    }

    void close() {
        tracker.stop();
        if (detExec != null) detExec.shutdownNow();
        detExec = null;
        try { if (backend != null) backend.close(); } catch (Throwable ignored) { }
        backend = null;
    }

    // ------------------------------------------------------------ commands (from the HTTP server)
    void startBox(float x, float y, float w, float h) {
        manualBox = true; trackLabel = null;
        pendingInit = new float[]{x, y, w, h};
    }

    void tap(float x, float y) {
        pendingTap = new float[]{x, y};
    }

    void setTracker(int pref) { trackerPref = pref == 1 ? 1 : 0; if (trackerPref == 1) { nanoActive = false; trackerName = "zncc"; } }

    void stopTrack() {
        nanoActive = false;
        pendingInit = null; pendingTap = null; trackLabel = null; tracker.stop();
    }

    void setDet(Boolean on, Integer rate) {
        if (on != null) detOn = on;
        if (rate != null) detRate = Math.max(1, Math.min(15, rate));
    }

    // ------------------------------------------------------------ per frame
    /** nv21 is ow x oh (NV21). Runs tracker, feeds the detector, then paints boxes into nv21. */
    void process(byte[] nv21, int ow, int oh, long nowMs) {
        curNv = nv21; curOw = ow; curOh = oh;
        boolean tracking = tracker.state != Tracker.OFF || pendingInit != null || pendingTap != null;
        if (detOn || tracking) maybeDetect(nv21, ow, oh, nowMs);
        if (tracking) runTracker(nv21, ow, oh);
        drawOverlay(nv21, ow, oh);
    }

    private void runTracker(byte[] nv, int ow, int oh) {
        int gw = TRACK_W, gh = Math.max(8, Math.round(TRACK_W * (float) oh / ow));
        if (gray == null || gray.length != gw * gh) gray = new byte[gw * gh];
        float fx = ow / (float) gw, fy = oh / (float) gh;
        for (int y = 0; y < gh; y++) {
            int sy = Math.min(oh - 2, (int) (y * fy)) * ow;
            for (int x = 0; x < gw; x++) {
                int sx = Math.min(ow - 2, (int) (x * fx));
                int a = nv[sy + sx] & 0xFF, b = nv[sy + sx + 1] & 0xFF,
                    c = nv[sy + ow + sx] & 0xFF, d = nv[sy + ow + sx + 1] & 0xFF;
                gray[y * gw + x] = (byte) ((a + b + c + d) >> 2);
            }
        }
        float[] tp = pendingTap;
        if (tp != null) { pendingTap = null; handleTap(tp[0], tp[1]); }
        float[] p = pendingInit;
        if (p != null) {
            pendingInit = null;
            tracker.init(gray, gw, gh, p[0], p[1], p[2], p[3]);
            initNano(nv, ow, oh, p[0], p[1], p[2], p[3]);
            if (trackLabel == null || manualBox) {
                manualBox = false; trackLabel = null; float bi = 0.5f;
                for (Detector.Det d : dets) {
                    float i = iou(p[0], p[1], p[2], p[3], d.x, d.y, d.w, d.h);
                    if (i > bi) { bi = i; trackLabel = d.label; }
                }
            }
        } else {
            if (nanoActive && nano != null && nano.ready) {
                float[] r = nano.update(nv, ow, oh);
                if (r != null && nano.score >= 0.30f) {
                    nanoLow = 0;
                    tracker.force(Tracker.TRACKING, nano.score, r[0], r[1], r[2], r[3]);
                } else {
                    if (r != null) tracker.force(tracker.state, nano.score, r[0], r[1], r[2], r[3]);
                    if (++nanoLow > 12) tracker.force(Tracker.LOST, nano.score, tracker.nx, tracker.ny, tracker.nw, tracker.nh);
                }
                if (!nano.ready) { nanoActive = false; trackerName = "zncc"; nanoError = nano.error; }
            } else {
                tracker.update(gray, gw, gh);
            }
            reconcile(gray, gw, gh);
        }
    }

    private void maybeDetect(byte[] nv, int ow, int oh, long now) {
        Backend d = backend;
        if (!detOn || d == null || !d.ready() || detBusy.get() || detExec == null) return;
        if (now - lastDetMs < 1000L / Math.max(1, detRate)) return;
        lastDetMs = now;
        int w = Math.min(ow, 640), h = Math.max(2, Math.round(oh * (w / (float) ow)));
        int[] px = new int[w * h];
        int base = ow * oh;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int sx = Math.min(ow - 1, x * ow / w), sy = Math.min(oh - 1, y * oh / h);
                int Y = nv[sy * ow + sx] & 0xFF;
                int ci = base + (sy >> 1) * ow + (sx & ~1);
                int V = (nv[ci] & 0xFF) - 128, U = (nv[ci + 1] & 0xFF) - 128;
                int r = clamp(Y + (int) (1.402f * V)), g = clamp(Y - (int) (0.344f * U + 0.714f * V)), b = clamp(Y + (int) (1.772f * U));
                px[y * w + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        final Bitmap in = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
        detBusy.set(true);
        detExec.execute(() -> {
            try {
                dets = d.detect(in);
                detTimeMs = System.currentTimeMillis();
                detSeq++;
            } finally {
                detBusy.set(false);
            }
        });
    }

    private static int clamp(int v) { return v < 0 ? 0 : Math.min(255, v); }

    private static float iou(float ax, float ay, float aw, float ah, float bx, float by, float bw, float bh) {
        float x1 = Math.max(ax, bx), y1 = Math.max(ay, by), x2 = Math.min(ax + aw, bx + bw), y2 = Math.min(ay + ah, by + bh);
        float inter = Math.max(0, x2 - x1) * Math.max(0, y2 - y1);
        float uni = aw * ah + bw * bh - inter;
        return uni <= 0 ? 0 : inter / uni;
    }

    private void handleTap(float tx, float ty) {
        List<Detector.Det> L = dets;
        Detector.Det best = null; float bestA = 9f;
        for (Detector.Det d : L)
            if (tx >= d.x && tx <= d.x + d.w && ty >= d.y && ty <= d.y + d.h && d.w * d.h < bestA) { best = d; bestA = d.w * d.h; }
        if (best == null) {
            float bd = 0.15f;
            for (Detector.Det d : L) {
                float dd = (float) Math.hypot(d.x + d.w / 2 - tx, d.y + d.h / 2 - ty);
                if (dd < bd) { bd = dd; best = d; }
            }
        }
        if (best == null) { error = "no detected object there (draw a box instead)"; return; }
        trackLabel = best.label;
        pendingInit = new float[]{best.x, best.y, best.w, best.h};
    }

    /** Detection-driven tracking: every new detection of the same class re-anchors the tracker. */
    private void reconcile(byte[] g, int gw, int gh) {
        if (detSeq == detHandled) return;
        detHandled = detSeq;
        long now = System.currentTimeMillis();
        if (now - detTimeMs > 1500) return;
        String lab = trackLabel;
        if (lab == null || tracker.state == Tracker.OFF) return;
        List<Detector.Det> L = dets;
        float tx = tracker.nx + tracker.nw / 2f, ty = tracker.ny + tracker.nh / 2f;
        Detector.Det pick = null;
        if (tracker.state == Tracker.TRACKING) {
            lostSince = 0;
            float bi = 0.2f;
            for (Detector.Det d : L) {
                if (!lab.equals(d.label)) continue;
                float i = iou(tracker.nx, tracker.ny, tracker.nw, tracker.nh, d.x, d.y, d.w, d.h);
                if (i > bi) { bi = i; pick = d; }
            }
        } else {                                                  // LOST: look for the same kind of object again
            if (lostSince == 0) lostSince = now;
            float bi = 0.05f, bd = 0.20f;
            int same = 0; Detector.Det only = null;
            for (Detector.Det d : L) {
                if (!lab.equals(d.label)) continue;
                same++; only = d;
                float i = iou(tracker.nx, tracker.ny, tracker.nw, tracker.nh, d.x, d.y, d.w, d.h);
                if (i > bi) { bi = i; pick = d; }
            }
            if (pick == null) {
                for (Detector.Det d : L) {
                    if (!lab.equals(d.label)) continue;
                    float dd = (float) Math.hypot(d.x + d.w / 2 - tx, d.y + d.h / 2 - ty);
                    if (dd < bd) { bd = dd; pick = d; }
                }
            }
            if (pick == null && same == 1 && now - lostSince < 5000) pick = only;   // the only one of its kind
        }
        if (pick != null) {
            tracker.init(g, gw, gh, pick.x, pick.y, pick.w, pick.h); lostSince = 0;
            if (curNv != null) initNano(curNv, curOw, curOh, pick.x, pick.y, pick.w, pick.h);
        }
    }

    // ------------------------------------------------------------ status
    String json() {
        int st = tracker.state;
        StringBuilder sb = new StringBuilder();
        sb.append("\"track\":{\"state\":").append(pendingInit != null && st == Tracker.OFF ? 3 : st)
          .append(",\"score\":").append(String.format(java.util.Locale.ROOT, "%.2f", tracker.score))
          .append(",\"x\":").append(String.format(java.util.Locale.ROOT, "%.4f", tracker.nx))
          .append(",\"y\":").append(String.format(java.util.Locale.ROOT, "%.4f", tracker.ny))
          .append(",\"w\":").append(String.format(java.util.Locale.ROOT, "%.4f", tracker.nw))
          .append(",\"h\":").append(String.format(java.util.Locale.ROOT, "%.4f", tracker.nh)).append("}");
        sb.append(",\"det\":{\"on\":").append(detOn).append(",\"rate\":").append(detRate)
          .append(",\"ready\":").append(backend != null && backend.ready())
          .append(",\"model\":\"").append(model).append("\"")
          .append(",\"dm\":").append(modelPref)
          .append(",\"tm\":").append(trackerPref)
          .append(",\"tk\":\"").append(trackerName).append("\"")
          .append(",\"n\":").append(dets.size())
          .append(",\"label\":\"").append(trackLabel == null ? "" : trackLabel).append("\"}");
        return sb.toString();
    }

    // ------------------------------------------------------------ painting boxes into NV21
    private void drawOverlay(byte[] nv, int ow, int oh) {
        if (detOn && System.currentTimeMillis() - detTimeMs < 1000) {
            for (Detector.Det d : dets) {
                if (tracker.state != Tracker.OFF && iou(tracker.nx, tracker.ny, tracker.nw, tracker.nh, d.x, d.y, d.w, d.h) > 0.5f) continue;
                int[] c = "person".equals(d.label) ? new int[]{157, 183, 45}
                        : isVehicle(d.label) ? new int[]{210, 51, 160} : new int[]{177, 66, 184};
                rect(nv, ow, oh, d.x, d.y, d.w, d.h, c, 2);
            }
        }
        int st = tracker.state;
        if (st != Tracker.OFF) {
            rect(nv, ow, oh, tracker.nx, tracker.ny, tracker.nw, tracker.nh,
                    st == Tracker.TRACKING ? new int[]{182, 94, 42} : new int[]{118, 95, 226}, 3);
        }
    }

    private static boolean isVehicle(String l) {
        return l.equals("car") || l.equals("bus") || l.equals("truck") || l.equals("motorcycle")
                || l.equals("bicycle") || l.equals("train") || l.equals("boat") || l.equals("airplane");
    }

    private static void rect(byte[] nv, int ow, int oh, float nx, float ny, float nw, float nh, int[] yuv, int t) {
        int x0 = Math.max(0, Math.round(nx * ow)), y0 = Math.max(0, Math.round(ny * oh));
        int x1 = Math.min(ow - 1, Math.round((nx + nw) * ow)), y1 = Math.min(oh - 1, Math.round((ny + nh) * oh));
        if (x1 - x0 < 4 || y1 - y0 < 4) return;
        for (int k = 0; k < t; k++) {
            for (int x = x0; x <= x1; x++) { px(nv, ow, oh, x, y0 + k, yuv); px(nv, ow, oh, x, y1 - k, yuv); }
            for (int y = y0; y <= y1; y++) { px(nv, ow, oh, x0 + k, y, yuv); px(nv, ow, oh, x1 - k, y, yuv); }
        }
    }

    private static void px(byte[] nv, int ow, int oh, int x, int y, int[] yuv) {
        if (x < 0 || y < 0 || x >= ow || y >= oh) return;
        nv[y * ow + x] = (byte) yuv[0];
        int ci = ow * oh + (y >> 1) * ow + (x & ~1);
        nv[ci] = (byte) yuv[2];
        nv[ci + 1] = (byte) yuv[1];
    }
}
