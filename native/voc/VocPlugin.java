package local.djiunchained.voc;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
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
    private static final int OUT_WIDTH = 960;        // streamed width (keeps CPU / JPEG size low)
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
    private Bitmap bitmap;
    private final ByteArrayOutputStream jpegBuf = new ByteArrayOutputStream(200_000);
    private volatile byte[] lastJpeg;
    private volatile long lastJpegAt;
    private long lastEncodeAt;
    private volatile String status = "idle";
    private volatile String connection = "DISCONNECTED";
    private volatile int srcW, srcH;
    private volatile boolean running;
    private volatile long packets, bytes;

    // ---------------------------------------------------------------- plugin API
    @PluginMethod
    public synchronized void start(PluginCall call) {
        if (running) {
            call.resolve(info());
            return;
        }
        try {
            startServer();
            startReader(1920, 1080);
            decoder = new AvcSurfaceDecoder(this);
            decoder.setSurface(reader.getSurface());
            assembler.reset();
            usb = new UsbAccessoryController(getActivity(), this);
            usb.setAutoReconnect(true);
            usb.start(getActivity().getIntent());
            running = true;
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
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(r -> {
            Image img = null;
            try {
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

    private void encode(Image img) {
        Image.Plane plane = img.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int w = img.getWidth(), h = img.getHeight();
        int pixelStride = plane.getPixelStride(), rowStride = plane.getRowStride();
        int paddedW = rowStride / pixelStride;
        if (bitmap == null || bitmap.getWidth() != paddedW || bitmap.getHeight() != h) {
            bitmap = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888);
        }
        buf.rewind();
        bitmap.copyPixelsFromBuffer(buf);
        Bitmap src = (paddedW == w) ? bitmap : Bitmap.createBitmap(bitmap, 0, 0, w, h);
        int ow = Math.min(OUT_WIDTH, w), oh = Math.max(2, Math.round(h * (ow / (float) w)));
        Bitmap out = (ow == w) ? src : Bitmap.createScaledBitmap(src, ow, oh, true);
        jpegBuf.reset();
        out.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpegBuf);
        if (out != src && out != bitmap) out.recycle();
        if (src != bitmap) src.recycle();
        byte[] jpg = jpegBuf.toByteArray();
        srcW = w; srcH = h;
        synchronized (frameLock) {
            lastJpeg = jpg;
            lastJpegAt = SystemClock.elapsedRealtime();
            frameLock.notifyAll();
        }
        framesOut.incrementAndGet();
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
