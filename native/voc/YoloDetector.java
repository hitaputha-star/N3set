package local.djiunchained.voc;

import android.content.Context;
import android.graphics.Bitmap;

import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Interpreter;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/** YOLO11n (Ultralytics, exported to TFLite float32/float16) running on TensorFlow Lite. */
final class YoloDetector {
    static final String ASSET = "yolo11n.tflite";
    volatile boolean ready = false;
    volatile String error = "";
    private Interpreter interp;
    private int S = 640;
    private boolean nchw;
    private int d1, d2;
    private ByteBuffer in, outBuf;
    private float[] outArr;
    private int[] px;

    YoloDetector(Context ctx) {
        try (InputStream is = ctx.getAssets().open(ASSET)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 22);
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = is.read(b)) > 0) bos.write(b, 0, n);
            byte[] model = bos.toByteArray();
            ByteBuffer mb = ByteBuffer.allocateDirect(model.length).order(ByteOrder.nativeOrder());
            mb.put(model); mb.rewind();
            Interpreter.Options o = new Interpreter.Options();
            o.setNumThreads(4);
            interp = new Interpreter(mb, o);
            int[] ish = interp.getInputTensor(0).shape();            // [1,H,W,3] (NHWC) or [1,3,H,W] (NCHW)
            DataType dt = interp.getInputTensor(0).dataType();
            if (dt != DataType.FLOAT32 || ish.length != 4 || !(ish[3] == 3 || ish[1] == 3))
                throw new IllegalStateException("unsupported model input " + dt + " " + java.util.Arrays.toString(ish)
                        + " (need float32; export float32/float16)");
            nchw = ish[1] == 3 && ish[3] != 3;
            S = nchw ? ish[2] : ish[1];
            int[] osh = interp.getOutputTensor(0).shape();           // [1, 84, N] or [1, N, 84]
            if (osh.length != 3) throw new IllegalStateException("unexpected output shape");
            d1 = osh[1]; d2 = osh[2];
            in = ByteBuffer.allocateDirect(S * S * 3 * 4).order(ByteOrder.nativeOrder());
            outBuf = ByteBuffer.allocateDirect(d1 * d2 * 4).order(ByteOrder.nativeOrder());
            outArr = new float[d1 * d2];
            px = new int[S * S];
            ready = true;
        } catch (java.io.FileNotFoundException e) {
            error = "";                                                // asset simply not present
        } catch (Throwable t) {
            error = "YOLO unavailable: " + t.getMessage();
        }
    }

    static boolean present(Context ctx) {
        try (InputStream is = ctx.getAssets().open(ASSET)) {
            return is.available() > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    List<Detector.Det> detect(Bitmap bmp) {
        if (!ready) return new ArrayList<>();
        try {
            int w = bmp.getWidth(), h = bmp.getHeight();
            float scale = Math.min(S / (float) w, S / (float) h);
            int nw = Math.round(w * scale), nh = Math.round(h * scale);
            float padX = (S - nw) / 2f, padY = (S - nh) / 2f;
            Bitmap sm = Bitmap.createScaledBitmap(bmp, nw, nh, true);
            java.util.Arrays.fill(px, 0xFF727272);                  // grey 114 padding
            int[] tmp = new int[nw * nh];
            sm.getPixels(tmp, 0, nw, 0, 0, nw, nh);
            if (sm != bmp) sm.recycle();
            int ox = (int) padX, oy = (int) padY;
            for (int y = 0; y < nh; y++) System.arraycopy(tmp, y * nw, px, (y + oy) * S + ox, nw);
            in.rewind();
            if (nchw) {
                java.nio.FloatBuffer fb = in.asFloatBuffer();
                int n = px.length;
                for (int i = 0; i < n; i++) fb.put(i, ((px[i] >> 16) & 255) / 255f);
                for (int i = 0; i < n; i++) fb.put(n + i, ((px[i] >> 8) & 255) / 255f);
                for (int i = 0; i < n; i++) fb.put(2 * n + i, (px[i] & 255) / 255f);
            } else {
                for (int i = 0; i < px.length; i++) {
                    int c = px[i];
                    in.putFloat(((c >> 16) & 255) / 255f);
                    in.putFloat(((c >> 8) & 255) / 255f);
                    in.putFloat((c & 255) / 255f);
                }
            }
            in.rewind(); outBuf.rewind();
            interp.run(in, outBuf);
            outBuf.rewind();
            outBuf.asFloatBuffer().get(outArr);
            return YoloPost.decode(outArr, d1, d2, S, scale, ox, oy, w, h, 0.35f);
        } catch (Throwable t) {
            error = "yolo detect: " + t.getMessage();
            return new ArrayList<>();
        }
    }

    void close() {
        try { if (interp != null) interp.close(); } catch (Throwable ignored) { }
    }
}
