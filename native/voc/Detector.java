package local.djiunchained.voc;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.RectF;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.Detection;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** On-device object detection (EfficientDet-Lite0, MediaPipe). Finds people, vehicles and animals. */
public class Detector {
    public static class Det {
        public String label;
        public float score, x, y, w, h;      // normalised box
    }

    private static final Set<String> WANTED = new HashSet<>(Arrays.asList(
            "person", "bicycle", "car", "motorcycle", "bus", "truck", "train", "boat", "airplane",
            "bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe"));

    private ObjectDetector detector;
    public volatile boolean ready = false;
    public volatile String error = "";

    public Detector(Context ctx) {
        try {
            ObjectDetector.ObjectDetectorOptions options = ObjectDetector.ObjectDetectorOptions.builder()
                    .setBaseOptions(BaseOptions.builder().setModelAssetPath("detector.tflite").build())
                    .setRunningMode(RunningMode.IMAGE)
                    .setMaxResults(12)
                    .setScoreThreshold(0.35f)
                    .build();
            detector = ObjectDetector.createFromOptions(ctx, options);
            ready = true;
        } catch (Throwable t) {
            error = "AI detector unavailable: " + t.getMessage();
        }
    }

    /** bmp must be ARGB_8888. Returns normalised boxes. */
    public List<Det> detect(Bitmap bmp) {
        List<Det> out = new ArrayList<>();
        if (!ready) return out;
        try {
            MPImage img = new BitmapImageBuilder(bmp).build();
            ObjectDetectorResult res = detector.detect(img);
            float W = bmp.getWidth(), H = bmp.getHeight();
            for (Detection d : res.detections()) {
                if (d.categories().isEmpty()) continue;
                Category c = d.categories().get(0);
                String name = c.categoryName();
                if (name == null || !WANTED.contains(name)) continue;
                RectF b = d.boundingBox();
                Det o = new Det();
                o.label = name;
                o.score = c.score();
                o.x = Math.max(0f, b.left / W);
                o.y = Math.max(0f, b.top / H);
                o.w = Math.min(1f - o.x, b.width() / W);
                o.h = Math.min(1f - o.y, b.height() / H);
                if (o.w > 0.01f && o.h > 0.01f) out.add(o);
            }
        } catch (Throwable t) {
            error = "detect: " + t.getMessage();
        }
        return out;
    }

    public void close() {
        try { if (detector != null) detector.close(); } catch (Throwable ignored) {}
    }
}
