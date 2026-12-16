package local.djiunchained.voc;

/**
 * Small pure-Java template tracker (zero-mean normalised cross-correlation + scale search).
 * Works on a small grayscale frame (e.g. 256 px wide). Not thread safe: call only from one thread.
 */
public class Tracker {
    public static final int OFF = 0, TRACKING = 1, LOST = 2;

    private static final float[] SCALES = {0.95f, 1f, 1.05f};
    private static final int MAX_SAMPLES = 300;

    public volatile int state = OFF;
    public volatile float score = 0f;
    // box in normalised coordinates (0..1) of the frame, valid while state != OFF
    public volatile float nx, ny, nw, nh;

    private int fw, fh;
    private int tw, th;            // template size (px) at scale 1
    private int sx, sy;            // sample grid size
    private int stride;
    private int n;                 // sample count
    private float[] tRaw;          // raw template samples (0..255)
    private float[] tZ;            // mean-removed samples
    private float tNorm;
    private float cx, cy, scale = 1f;
    private float vx, vy;
    private float sv = 1f;            // predicted per-frame scale ratio (object coming closer / going away)
    private int lostFrames;
    private int frameNo;

    public void stop() { state = OFF; }

    /** Set the published box/state from another tracker (NanoTrack). Normalised, top-left based. */
    public void force(int st, float sc, float x, float y, float w, float h) {
        nx = x; ny = y; nw = w; nh = h; score = sc; state = st;
    }

    /** Start tracking the given normalised box. */
    public void init(byte[] g, int w, int h, float bx, float by, float bw, float bh) {
        fw = w; fh = h;
        int x0 = Math.round(bx * w), y0 = Math.round(by * h);
        tw = Math.max(10, Math.round(bw * w));
        th = Math.max(10, Math.round(bh * h));
        tw = Math.min(tw, w - 2); th = Math.min(th, h - 2);
        x0 = Math.max(0, Math.min(w - tw, x0));
        y0 = Math.max(0, Math.min(h - th, y0));
        stride = Math.max(1, (int) Math.ceil(Math.sqrt((double) tw * th / MAX_SAMPLES)));
        sx = (tw + stride - 1) / stride;
        sy = (th + stride - 1) / stride;
        n = sx * sy;
        tRaw = new float[n];
        tZ = new float[n];
        int k = 0;
        for (int j = 0; j < sy; j++)
            for (int i = 0; i < sx; i++)
                tRaw[k++] = (g[(y0 + Math.min(th - 1, j * stride)) * w + x0 + Math.min(tw - 1, i * stride)] & 0xFF);
        prepare();
        cx = x0 + tw / 2f; cy = y0 + th / 2f; scale = 1f; vx = vy = 0; sv = 1f;
        lostFrames = 0; frameNo = 0; score = 1f;
        state = TRACKING;
        publish();
    }

    private void prepare() {
        float m = 0;
        for (int k = 0; k < n; k++) m += tRaw[k];
        m /= n;
        float s = 0;
        for (int k = 0; k < n; k++) { tZ[k] = tRaw[k] - m; s += tZ[k] * tZ[k]; }
        tNorm = (float) Math.sqrt(Math.max(s, 1e-3f));
    }

    private void publish() {
        float bw = tw * scale, bh = th * scale;
        nw = bw / fw; nh = bh / fh;
        nx = (cx - bw / 2f) / fw; ny = (cy - bh / 2f) / fh;
    }

    // result holder
    private float bestScore, bestX, bestY, bestS;

    private void scan(byte[] g, float centerX, float centerY, int radius, int step) {
        for (float sc : SCALES) {
            float s = scale * sv * sc;
            if (s < 0.25f || s > 8f) continue;
            float halfW = tw * s / 2f, halfH = th * s / 2f;
            int xa = (int) Math.max(Math.ceil(halfW), centerX - radius);
            int xb = (int) Math.min(fw - 1 - Math.ceil(halfW) , centerX + radius);
            int ya = (int) Math.max(Math.ceil(halfH), centerY - radius);
            int yb = (int) Math.min(fh - 1 - Math.ceil(halfH), centerY + radius);
            float st = stride * s;
            for (int y = ya; y <= yb; y += step) {
                for (int x = xa; x <= xb; x += step) {
                    float ox = x - halfW, oy = y - halfH;
                    float sg = 0, sgg = 0, stg = 0;
                    int k = 0;
                    for (int j = 0; j < sy; j++) {
                        int row = (int) (oy + j * st + 0.5f) * fw;
                        for (int i = 0; i < sx; i++) {
                            float v = g[row + (int) (ox + i * st + 0.5f)] & 0xFF;
                            sg += v; sgg += v * v; stg += tZ[k] * v;
                            k++;
                        }
                    }
                    float var = sgg - sg * sg / n;
                    if (var < 1f) continue;
                    float sc2 = stg / (tNorm * (float) Math.sqrt(var));
                    if (sc2 > bestScore) { bestScore = sc2; bestX = x; bestY = y; bestS = s; }
                }
            }
        }
    }

    /** Process one frame. Returns the new state. */
    public int update(byte[] g, int w, int h) {
        if (state == OFF) return OFF;
        if (w != fw || h != fh) { state = OFF; return OFF; }
        frameNo++;
        bestScore = -1f;
        if (state == TRACKING) {
            float px = cx + vx, py = cy + vy;
            int r = (int) Math.max(12, Math.min(60, 0.5f * Math.max(tw, th) * scale + 10 + 2 * Math.hypot(vx, vy)));
            scan(g, px, py, r, 1);
        } else {                       // LOST: look again, wide area, every 4th frame
            if (frameNo % 4 != 0) return state;
            scan(g, cx, cy, 40, 2);
            scan(g, fw / 2f, fh / 2f, Math.max(fw, fh), 4);
            if (bestScore > 0.6f) {      // refine around the candidate
                float bx = bestX, by = bestY, bs = bestS; bestScore = -1f;
                float keep = scale; scale = bs;
                scan(g, bx, by, 4, 1);
                scale = keep;
            }
        }
        score = Math.max(0f, bestScore);
        if (state == TRACKING) {
            if (bestScore >= 0.45f) {
                vx = 0.6f * vx + 0.4f * (bestX - cx);
                vy = 0.6f * vy + 0.4f * (bestY - cy);
                cx = bestX; cy = bestY;
                float ratio = bestS / scale;
                sv = Math.max(0.9f, Math.min(1.1f, 0.6f * sv + 0.4f * ratio));
                scale = Math.max(0.3f, Math.min(8f, bestS));
                lostFrames = 0;
                if (bestScore > 0.7f) {
                    // object size changed a lot compared with the template -> take a fresh template
                    if (scale > 1.3f || scale < 0.75f) rebase(g);
                    else if (bestScore > 0.8f) adapt(g);
                }
            } else {
                vx *= 0.8f; vy *= 0.8f; sv = 1f + (sv - 1f) * 0.8f;
                if (++lostFrames > 12) state = LOST;
            }
        } else if (bestScore > 0.7f) {
            cx = bestX; cy = bestY; scale = Math.max(0.3f, Math.min(8f, bestS));
            vx = vy = 0; sv = 1f; lostFrames = 0; state = TRACKING;
        }
        publish();
        return state;
    }

    /** Compare the template with a detection box. If it matches well, lock onto it. Returns the match score. */
    public float matchAt(byte[] g, int w, int h, float bx, float by, float bw, float bh) {
        if (state == OFF || w != fw || h != fh) return -1f;
        float keepScale = scale, keepSv = sv;
        float tcx = (bx + bw / 2f) * w, tcy = (by + bh / 2f) * h;
        scale = Math.max(0.25f, Math.min(8f, bw * w / tw));
        sv = 1f;
        bestScore = -1f;
        scan(g, tcx, tcy, 6, 1);
        float sc = bestScore, x2 = bestX, y2 = bestY, s2 = bestS;
        scale = keepScale; sv = keepSv;
        if (sc >= 0.5f) {
            cx = x2; cy = y2; scale = Math.max(0.25f, Math.min(8f, s2));
            vx = vy = 0; sv = 1f; lostFrames = 0; score = sc; state = TRACKING;
            publish();
        }
        return sc;
    }

    /** replace the template by the current appearance (used when the object became much bigger / smaller) */
    private void rebase(byte[] g) {
        int nw2 = Math.round(tw * scale), nh2 = Math.round(th * scale);
        nw2 = Math.max(10, Math.min(fw - 2, nw2)); nh2 = Math.max(10, Math.min(fh - 2, nh2));
        int x0 = Math.max(0, Math.min(fw - nw2, Math.round(cx - nw2 / 2f)));
        int y0 = Math.max(0, Math.min(fh - nh2, Math.round(cy - nh2 / 2f)));
        tw = nw2; th = nh2;
        stride = Math.max(1, (int) Math.ceil(Math.sqrt((double) tw * th / MAX_SAMPLES)));
        sx = (tw + stride - 1) / stride; sy = (th + stride - 1) / stride; n = sx * sy;
        tRaw = new float[n]; tZ = new float[n];
        int k = 0;
        for (int j = 0; j < sy; j++)
            for (int i = 0; i < sx; i++)
                tRaw[k++] = (g[(y0 + Math.min(th - 1, j * stride)) * fw + x0 + Math.min(tw - 1, i * stride)] & 0xFF);
        prepare();
        cx = x0 + tw / 2f; cy = y0 + th / 2f; scale = 1f;
    }

    /** blend the current appearance into the template (slow update) */
    private void adapt(byte[] g) {
        float halfW = tw * scale / 2f, halfH = th * scale / 2f;
        float ox = cx - halfW, oy = cy - halfH, st = stride * scale;
        int k = 0;
        for (int j = 0; j < sy; j++) {
            int yy = (int) (oy + j * st + 0.5f);
            if (yy < 0 || yy >= fh) return;
            for (int i = 0; i < sx; i++) {
                int xx = (int) (ox + i * st + 0.5f);
                if (xx < 0 || xx >= fw) return;
                tRaw[k] = 0.93f * tRaw[k] + 0.07f * (g[yy * fw + xx] & 0xFF);
                k++;
            }
        }
        prepare();
    }
}
