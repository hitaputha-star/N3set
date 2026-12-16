package local.djiunchained.voc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Pure-Java post-processing for Ultralytics YOLO (v8/11) detection outputs. */
final class YoloPost {
    static final String[] NAMES = {"person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
            "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog", "horse", "sheep",
            "cow", "elephant", "bear", "zebra", "giraffe"};   // the rest of COCO is not needed
    static final int WANTED = NAMES.length;                      // indices 0..23, minus street furniture below

    private static boolean wanted(int c) {
        return c < WANTED && !(c >= 9 && c <= 13);
    }

    /**
     * @param out   flat model output
     * @param d1,d2 output dims (without batch): either [4+nc, N] (channels first) or [N, 4+nc]
     * @param S     model input size (square)
     * @param scale letterbox scale (model px per source px)
     * @param padX,padY letterbox offsets in model px
     * @param imgW,imgH source image size
     */
    static List<Detector.Det> decode(float[] out, int d1, int d2, int S, float scale, float padX, float padY,
                                     int imgW, int imgH, float thr) {
        boolean chFirst = d1 < d2;
        int ch = chFirst ? d1 : d2, n = chFirst ? d2 : d1;
        int nc = ch - 4;
        List<Detector.Det> cand = new ArrayList<>();
        // detect whether coordinates are normalised (0..1) or in model pixels
        float maxC = 0;
        for (int i = 0; i < n; i++) maxC = Math.max(maxC, Math.max(get(out, chFirst, ch, n, 0, i), get(out, chFirst, ch, n, 2, i)));
        float mul = maxC <= 2f ? S : 1f;
        for (int i = 0; i < n; i++) {
            int best = -1; float bs = thr;
            for (int c = 0; c < Math.min(nc, 80); c++) {
                if (!wanted(c)) continue;
                float s = get(out, chFirst, ch, n, 4 + c, i);
                if (s > bs) { bs = s; best = c; }
            }
            if (best < 0) continue;
            float cx = get(out, chFirst, ch, n, 0, i) * mul, cy = get(out, chFirst, ch, n, 1, i) * mul;
            float w = get(out, chFirst, ch, n, 2, i) * mul, h = get(out, chFirst, ch, n, 3, i) * mul;
            float x0 = (cx - w / 2 - padX) / scale, y0 = (cy - h / 2 - padY) / scale;
            float x1 = (cx + w / 2 - padX) / scale, y1 = (cy + h / 2 - padY) / scale;
            x0 = Math.max(0, x0); y0 = Math.max(0, y0); x1 = Math.min(imgW, x1); y1 = Math.min(imgH, y1);
            if (x1 - x0 < 2 || y1 - y0 < 2) continue;
            Detector.Det d = new Detector.Det();
            d.label = NAMES[best]; d.score = bs;
            d.x = x0 / imgW; d.y = y0 / imgH; d.w = (x1 - x0) / imgW; d.h = (y1 - y0) / imgH;
            cand.add(d);
        }
        Collections.sort(cand, (a, b) -> Float.compare(b.score, a.score));
        List<Detector.Det> keep = new ArrayList<>();
        for (Detector.Det d : cand) {
            boolean ok = true;
            for (Detector.Det k : keep) {
                if (k.label.equals(d.label) && iou(k, d) > 0.5f) { ok = false; break; }
            }
            if (ok) keep.add(d);
            if (keep.size() >= 12) break;
        }
        return keep;
    }

    private static float get(float[] o, boolean chFirst, int ch, int n, int c, int i) {
        return chFirst ? o[c * n + i] : o[i * ch + c];
    }

    private static float iou(Detector.Det a, Detector.Det b) {
        float x1 = Math.max(a.x, b.x), y1 = Math.max(a.y, b.y), x2 = Math.min(a.x + a.w, b.x + b.w), y2 = Math.min(a.y + a.h, b.y + b.h);
        float inter = Math.max(0, x2 - x1) * Math.max(0, y2 - y1);
        float uni = a.w * a.h + b.w * b.h - inter;
        return uni <= 0 ? 0 : inter / uni;
    }
}
