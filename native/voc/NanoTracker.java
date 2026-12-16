package local.djiunchained.voc;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * NanoTrack (Siamese tracker) through OpenCV's TrackerNano. Everything OpenCV is reached by reflection,
 * so the app still compiles and runs (falls back to the built-in tracker) if OpenCV or the two ONNX
 * model files are missing. Only call from the one tracking thread.
 */
final class NanoTracker {
    static final String BACKBONE = "nanotrack_backbone_sim.onnx", HEAD = "nanotrack_head_sim.onnx";

    volatile boolean ready = false;
    volatile String error = "";
    float score = 0f;

    private Object trk;                       // org.opencv.video.TrackerNano
    private Object yuv, bgr;                  // org.opencv.core.Mat
    private int mw, mh;
    private Class<?> cMat, cRect, cImgproc;
    private Constructor<?> kMat, kRect;
    private Method mPut, mCvt, mInit, mUpdate, mScore;
    private int codeNV21;
    private Object rectOut;

    static boolean filesPresent(Context c) {
        try { for (String n : new String[]{BACKBONE, HEAD}) { c.getAssets().open(n).close(); } return true; }
        catch (Throwable t) { return false; }
    }

    private static File copyAsset(Context c, String name) throws Exception {
        File f = new File(c.getFilesDir(), name);
        if (f.exists() && f.length() > 1000) return f;
        try (InputStream in = c.getAssets().open(name); FileOutputStream out = new FileOutputStream(f)) {
            byte[] b = new byte[65536]; int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        }
        return f;
    }

    NanoTracker(Context ctx) {
        try {
            if (!filesPresent(ctx)) { error = "NanoTrack model files not in app"; return; }
            Class<?> loader = Class.forName("org.opencv.android.OpenCVLoader");
            boolean ok = false;
            try { ok = (Boolean) loader.getMethod("initLocal").invoke(null); } catch (Throwable t) { }
            if (!ok) { try { ok = (Boolean) loader.getMethod("initDebug").invoke(null); } catch (Throwable t) { } }
            if (!ok) { try { System.loadLibrary("opencv_java4"); ok = true; } catch (Throwable t) { } }
            if (!ok) { error = "OpenCV native library not loaded"; return; }

            cMat = Class.forName("org.opencv.core.Mat");
            cRect = Class.forName("org.opencv.core.Rect");
            cImgproc = Class.forName("org.opencv.imgproc.Imgproc");
            kMat = cMat.getConstructor(int.class, int.class, int.class);
            kRect = cRect.getConstructor(int.class, int.class, int.class, int.class);
            mPut = cMat.getMethod("put", int.class, int.class, byte[].class);
            mCvt = cImgproc.getMethod("cvtColor", cMat, cMat, int.class);
            try { codeNV21 = cImgproc.getField("COLOR_YUV2BGR_NV21").getInt(null); } catch (Throwable t) { codeNV21 = 93; }

            Class<?> cDnn = Class.forName("org.opencv.dnn.Dnn"), cNet = Class.forName("org.opencv.dnn.Net");
            Method read = cDnn.getMethod("readNetFromONNX", String.class);
            File fbb = copyAsset(ctx, BACKBONE), fhd = copyAsset(ctx, HEAD);
            Class<?> cTn = Class.forName("org.opencv.video.TrackerNano");
            try {                                                  // newer OpenCV: create(Net, Net)
                Object bb = read.invoke(null, fbb.getAbsolutePath());
                Object hd = read.invoke(null, fhd.getAbsolutePath());
                trk = cTn.getMethod("create", cNet, cNet).invoke(null, bb, hd);
            } catch (Throwable t) { /* try the Params way below */ }
            if (trk == null) {                                     // OpenCV 4.9: create(TrackerNano_Params)
                Class<?> cPar = Class.forName("org.opencv.video.TrackerNano_Params");
                Object par = cPar.getConstructor().newInstance();
                setStr(cPar, par, "backbone", fbb.getAbsolutePath());
                setStr(cPar, par, "neckhead", fhd.getAbsolutePath());
                trk = cTn.getMethod("create", cPar).invoke(null, par);
            }
            mInit = cTn.getMethod("init", cMat, cRect);
            mUpdate = cTn.getMethod("update", cMat, cRect);
            mScore = cTn.getMethod("getTrackingScore");
            rectOut = kRect.newInstance(0, 0, 0, 0);
            ready = true;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            error = "NanoTrack unavailable: " + c.getClass().getSimpleName() + " " + c.getMessage();
            if (c instanceof java.lang.reflect.InvocationTargetException || c.getMessage() == null) error += " " + t;
            ready = false;
        }
    }

    private static void setStr(Class<?> c, Object o, String field, String v) throws Exception {
        for (String n : new String[]{"set_" + field, "set" + Character.toUpperCase(field.charAt(0)) + field.substring(1)}) {
            try { c.getMethod(n, String.class).invoke(o, v); return; } catch (NoSuchMethodException ignored) { }
        }
        c.getField("_" + field).set(o, v);
    }

    private void toBgr(byte[] nv21, int w, int h) throws Exception {
        if (yuv == null || mw != w || mh != h) {
            yuv = kMat.newInstance(h * 3 / 2, w, 0);            // CV_8UC1
            bgr = kMat.newInstance(h, w, 16);                   // CV_8UC3
            mw = w; mh = h;
        }
        mPut.invoke(yuv, 0, 0, nv21);
        mCvt.invoke(null, yuv, bgr, codeNV21);
    }

    /** Start on a normalised box (x, y = top-left). Returns false if it failed. */
    boolean init(byte[] nv21, int w, int h, float nx, float ny, float nw, float nh) {
        if (!ready) return false;
        try {
            toBgr(nv21, w, h);
            int x = Math.max(0, Math.round(nx * w)), y = Math.max(0, Math.round(ny * h));
            int bw = Math.max(16, Math.min(w - x, Math.round(nw * w))), bh = Math.max(16, Math.min(h - y, Math.round(nh * h)));
            mInit.invoke(trk, bgr, kRect.newInstance(x, y, bw, bh));
            score = 1f;
            return true;
        } catch (Throwable t) {
            error = "NanoTrack init failed: " + (t.getCause() != null ? t.getCause() : t);
            ready = false;
            return false;
        }
    }

    /** Returns {x, y, w, h} normalised (top-left) or null if the call failed. score is updated. */
    float[] update(byte[] nv21, int w, int h) {
        if (!ready) return null;
        try {
            toBgr(nv21, w, h);
            boolean ok = (Boolean) mUpdate.invoke(trk, bgr, rectOut);
            score = ok ? ((Float) mScore.invoke(trk)) : 0f;
            int rx = cRect.getField("x").getInt(rectOut), ry = cRect.getField("y").getInt(rectOut);
            int rw = cRect.getField("width").getInt(rectOut), rh = cRect.getField("height").getInt(rectOut);
            if (rw < 2 || rh < 2) return null;
            return new float[]{rx / (float) w, ry / (float) h, rw / (float) w, rh / (float) h};
        } catch (Throwable t) {
            error = "NanoTrack update failed: " + (t.getCause() != null ? t.getCause() : t);
            ready = false;
            return null;
        }
    }
}
