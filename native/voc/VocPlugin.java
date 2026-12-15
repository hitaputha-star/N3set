package local.djiunchained.voc;

import android.content.Intent;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import local.djiunchained.voc.protocol.H264AnnexBAssembler;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DJI goggles N3 (USB accessory) -> H.264 -> hardware decode -> JPEG -> MJPEG server on
 * http://127.0.0.1:8081 (/stream, /snapshot.jpg, /status). The dashboard simply uses that
 * address as its "camera address".
 */
@CapacitorPlugin(name = "Voc")
public class VocPlugin extends Plugin
        implements UsbAccessoryController.Listener, AvcSurfaceDecoder.Listener {

    static final int PORT = 8081;
    private static final int OUT_WIDTH = 960;        // (unused: 1080p is halved in encode())
    private static final int JPEG_QUALITY = 70;
    private static final long MIN_FRAME_GAP_MS = 40;  // max ~25 fps

    private final H264AnnexBAssembler assembler = new H264AnnexBAssembler();
    private final CopyOnWriteArrayList<Socket> clients = new CopyOnWriteArrayList<>();
    private final AtomicLong framesOut = new AtomicLong();
    private final Object frameLock = new Object();

    private UsbAccessoryController usb;
    private AvcSurfaceDecoder decoder;
    private ImageReader reader;
    private HandlerThread readerThread;
    private ServerSocket server;
    private Thread serverThread;
    private final ByteArrayOutputStream jpegBuf = new ByteArrayOutputStream(200_000);
    private volatile byte[] lastJpeg;
    private volatile long lastJpegAt;
    private long lastEncodeAt;
    private volatile String status = "idle";
    private volatile String connection = "DISCONNECTED";
    private volatile int srcW, srcH;
    private volatile boolean running;
    private volatile long packets, bytes;

    // ---------------------------------------------------------------- crash / step log
    private File traceFile, prevFile, crashFile;
    private volatile String lastTraceMsg = "";
    private int encodedCount;

    private synchronized void trace(String m) {
        if (traceFile == null || m == null || m.equals(lastTraceMsg)) return;
        lastTraceMsg = m;
        try (FileOutputStream f = new FileOutputStream(traceFile, true)) {
            f.write((SystemClock.elapsedRealtime() % 1000000 + " " + m + "\n").getBytes(StandardCharsets.UTF_8));
            f.getFD().sync();
        } catch (Throwable ignored) {
        }
    }

    private static String readTail(File f, int max) {
        try {
            if (f == null || !f.exists()) return "";
            byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
            int from = Math.max(0, b.length - max);
            return new String(b, from, b.length - from, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public void load() {
        File dir = getContext().getFilesDir();
        traceFile = new File(dir, "voc_trace.txt");
        prevFile = new File(dir, "voc_trace_prev.txt");
        crashFile = new File(dir, "voc_crash.txt");
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                try (FileOutputStream f = new FileOutputStream(crashFile)) {
                    f.write(("thread " + t.getName() + "\n" + sw).getBytes(StandardCharsets.UTF_8));
                    f.getFD().sync();
                }
            } catch (Throwable ignored) {
            }
            if (old != null) old.uncaughtException(t, e);
        });
    }

    @PluginMethod
    public void lastReport(PluginCall call) {
        JSObject o = new JSObject();
        o.put("crash", readTail(crashFile, 1500));
        o.put("trace", readTail(prevFile, 1200));
        call.resolve(o);
    }

    @PluginMethod
    public void clearReport(PluginCall call) {
        try { if (crashFile != null) crashFile.delete(); if (prevFile != null) prevFile.delete(); } catch (Throwable ignored) { }
        call.resolve();
    }

    // ---------------------------------------------------------------- plugin API
    @PluginMethod
    public synchronized void start(PluginCall call) {
        if (running) {
            call.resolve(info());
            return;
        }
        try {
            try {
                if (traceFile.exists() && traceFile.length() > 0) {
                    prevFile.delete();
                    traceFile.renameTo(prevFile);
                }
            } catch (Throwable ignored) { }
            encodedCount = 0;
            trace("start(): server");
            startServer();
            trace("start(): reader");
            startReader(1920, 1080);
            trace("start(): decoder");
            decoder = new AvcSurfaceDecoder(this);
            decoder.setSurface(reader.getSurface());
            assembler.reset();
            trace("start(): usb");
            usb = new UsbAccessoryController(getActivity(), this);
            usb.setAutoReconnect(true);
            usb.start(getActivity().getIntent());
            running = true;
            trace("start(): done");
            status = "started; waiting for N3 goggles";
            call.resolve(info());
        } catch (Exception e) {
            stopInternal();
            call.reject("VOC start failed: " + e);
        }
    }

    @PluginMethod
    public synchronized void stop(PluginCall call) {
        stopInternal();
        call.resolve(info());
    }

    @PluginMethod
    public void status(PluginCall call) {
        call.resolve(info());
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        if (usb != null) {
            usb.handleIntent(intent);
        }
    }

    @Override
    protected void handleOnDestroy() {
        stopInternal();
        super.handleOnDestroy();
    }

    private JSObject info() {
        JSObject o = new JSObject();
        o.put("running", running);
        o.put("connection", connection);
        o.put("status", status);
        o.put("url", "http://127.0.0.1:" + PORT);
        o.put("width", srcW);
        o.put("height", srcH);
        o.put("frames", framesOut.get());
        return o;
    }

    private void emit(String msg) {
        status = msg;
        trace(msg);
        try {
            notifyListeners("voc", info());
        } catch (Throwable ignored) {
        }
    }

    private synchronized void stopInternal() {
        running = false;
        try { if (usb != null) usb.close(); } catch (Throwable ignored) { }
        usb = null;
        try { if (decoder != null) decoder.close(); } catch (Throwable ignored) { }
        decoder = null;
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        reader = null;
        if (readerThread != null) { readerThread.quitSafely(); readerThread = null; }
        stopServer();
        assembler.reset();
        lastJpeg = null;
        status = "stopped";
        connection = "DISCONNECTED";
    }

    // ---------------------------------------------------------------- video path
    private void startReader(int w, int h) {
        readerThread = new HandlerThread("voc-frames");
        readerThread.start();
        Handler handler = new Handler(readerThread.getLooper());
        reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 3);
        reader.setOnImageAvailableListener(r -> {
            Image img = null;
            try {
                if (encodedCount < 3) trace("acquire");
                img = r.acquireLatestImage();
                if (img == null) return;
                long now = SystemClock.elapsedRealtime();
                if (now - lastEncodeAt < MIN_FRAME_GAP_MS) return;
                lastEncodeAt = now;
                encode(img);
            } catch (Throwable t) {
                emit("frame error: " + t);
            } finally {
                if (img != null) img.close();
            }
        }, handler);
    }

    private byte[] nv21;

    /** YUV_420_888 -> NV21 (down-sampled by 2 when large) -> JPEG. Handles any row/pixel stride. */
    private void encode(Image img) {
        if (encodedCount < 3) trace("encode begin #" + encodedCount + " " + img.getWidth() + "x" + img.getHeight() + " planes=" + img.getPlanes().length);
        if (img.getPlanes().length < 3) throw new IllegalStateException("image has " + img.getPlanes().length + " planes");
        Image.Plane[] p = img.getPlanes();
        int w = img.getWidth(), h = img.getHeight();
        int step = w >= 1600 ? 2 : 1;
        int ow = (w / step) & ~1, oh = (h / step) & ~1;
        int need = ow * oh * 3 / 2;
        if (nv21 == null || nv21.length != need) nv21 = new byte[need];
        ByteBuffer yb = p[0].getBuffer(), ub = p[1].getBuffer(), vb = p[2].getBuffer();
        int ys = p[0].getRowStride(), yp = p[0].getPixelStride();
        int us = p[1].getRowStride(), up = p[1].getPixelStride();
        int vs = p[2].getRowStride(), vp = p[2].getPixelStride();
        int yLim = yb.limit(), uLim = ub.limit(), vLim = vb.limit();
        for (int y = 0; y < oh; y++) {
            int row = y * step * ys, o = y * ow;
            for (int x = 0; x < ow; x++) {
                int idx = row + x * step * yp;
                nv21[o + x] = idx < yLim ? yb.get(idx) : 0;
            }
        }
        int base = ow * oh;
        for (int cy = 0; cy < oh / 2; cy++) {
            for (int cx = 0; cx < ow / 2; cx++) {
                int ui = cy * step * us + cx * step * up;
                int vi = cy * step * vs + cx * step * vp;
                int o = base + cy * ow + cx * 2;
                nv21[o] = vi < vLim ? vb.get(vi) : (byte) 128;
                nv21[o + 1] = ui < uLim ? ub.get(ui) : (byte) 128;
            }
        }
        jpegBuf.reset();
        new YuvImage(nv21, ImageFormat.NV21, ow, oh, null)
                .compressToJpeg(new Rect(0, 0, ow, oh), JPEG_QUALITY, jpegBuf);
        byte[] jpg = jpegBuf.toByteArray();
        srcW = w; srcH = h;
        synchronized (frameLock) {
            lastJpeg = jpg;
            lastJpegAt = SystemClock.elapsedRealtime();
            frameLock.notifyAll();
        }
        framesOut.incrementAndGet();
        if (encodedCount < 3) trace("encode ok #" + encodedCount + " jpeg=" + jpg.length);
        encodedCount++;
    }

    // ---------------------------------------------------------------- MJPEG server
    private void startServer() throws IOException {
        stopServer();
        server = new ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"));
        server.setReuseAddress(true);
        serverThread = new Thread(() -> {
            while (server != null && !server.isClosed()) {
                try {
                    Socket s = server.accept();
                    new Thread(() -> serve(s), "voc-http").start();
                } catch (IOException e) {
                    return;
                }
            }
        }, "voc-accept");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private void stopServer() {
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        server = null;
        for (Socket s : clients) {
            try { s.close(); } catch (IOException ignored) { }
        }
        clients.clear();
    }

    private void serve(Socket s) {
        try {
            s.setTcpNoDelay(true);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            byte[] req = new byte[2048];
            int n = in.read(req);
            String line = n > 0 ? new String(req, 0, n, StandardCharsets.ISO_8859_1) : "";
            String path = line.startsWith("GET ") ? line.substring(4, line.indexOf(' ', 4) > 0 ? line.indexOf(' ', 4) : line.length()) : "/";
            String cors = "Access-Control-Allow-Origin: *\r\nCache-Control: no-store\r\n";
            if (path.startsWith("/stream")) {
                clients.add(s);
                out.write(("HTTP/1.1 200 OK\r\n" + cors
                        + "Content-Type: multipart/x-mixed-replace; boundary=frame\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                long lastSent = 0;
                while (running && !s.isClosed()) {
                    byte[] jpg;
                    synchronized (frameLock) {
                        if (lastJpegAt == lastSent) frameLock.wait(1000);
                        if (lastJpegAt == lastSent) continue;
                        jpg = lastJpeg;
                        lastSent = lastJpegAt;
                    }
                    if (jpg == null) continue;
                    out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpg.length + "\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    out.write(jpg);
                    out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                }
            } else if (path.startsWith("/snapshot")) {
                byte[] jpg = lastJpeg;
                if (jpg == null) {
                    out.write(("HTTP/1.1 503 No Frame\r\n" + cors + "Content-Length: 0\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                } else {
                    out.write(("HTTP/1.1 200 OK\r\n" + cors + "Content-Type: image/jpeg\r\nContent-Length: "
                            + jpg.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    out.write(jpg);
                }
            } else {
                // any other path (incl. /status, /cfg ...) -> small status JSON the dashboard understands
                long age = lastJpegAt == 0 ? -1 : SystemClock.elapsedRealtime() - lastJpegAt;
                String j = "{\"ok\":true,\"voc\":true,\"rec\":false,\"torch\":false,\"zoom\":1,\"zoomMax\":1,"
                        + "\"rq\":0,\"sq\":0,\"sqActive\":0,\"auto\":false,\"recSec\":0,\"segments\":0,"
                        + "\"freeMB\":0,\"photos\":0,\"rqName\":\"N3\",\"track\":{\"state\":0},"
                        + "\"err\":\"" + status.replace("\"", "'") + "\",\"conn\":\"" + connection + "\","
                        + "\"w\":" + srcW + ",\"h\":" + srcH + ",\"frameAgeMs\":" + age + "}";
                byte[] b = j.getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 200 OK\r\n" + cors + "Content-Type: application/json\r\nContent-Length: "
                        + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(b);
            }
            out.flush();
        } catch (Exception ignored) {
        } finally {
            clients.remove(s);
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    // ---------------------------------------------------------------- listener callbacks
    @Override
    public void onVideo(byte[] data) {
        AvcSurfaceDecoder d = decoder;
        if (d == null) return;
        assembler.accept(data, unit -> d.queue(unit));
    }

    @Override
    public void onStatus(String message) {
        emit(message);
    }

    @Override
    public void onStats(long videoBytes, long videoPackets, long discardedBytes) {
        bytes = videoBytes;
        packets = videoPackets;
    }

    @Override
    public void onFailure(String message, Throwable error) {
        emit(message + ": " + error);
    }

    @Override
    public void onAccessoryIdentity(String identity) {
        emit(identity);
    }

    @Override
    public void onTransportReset() {
        assembler.reset();
        AvcSurfaceDecoder d = decoder;
        if (d != null) d.resetStream();
    }

    @Override
    public void onConnectionState(UsbAccessoryController.State state, int retryAttempt, long retryDelayMillis) {
        connection = state.name();
        emit("N3: " + state.name().toLowerCase().replace('_', ' '));
    }

    @Override
    public void onDecoderStatus(String message) {
        emit(message);
    }

    @Override
    public void onDecoderFailure(String message, Throwable error) {
        emit(message + ": " + error);
    }

    @Override
    public void onVideoFormat(int width, int height) {
        srcW = width;
        srcH = height;
    }

    @Override
    public void onFrameRendered(long renderedFrames) {
    }
}
