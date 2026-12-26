package vn.tingting.photobooth;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.os.SystemClock;
import android.view.TextureView;
import android.util.Log;
import java.io.BufferedReader;
import java.io.InputStreamReader;

import com.serenegiant.usb.IFrameCallback;
import com.serenegiant.usb.Size;
import com.serenegiant.usb.USBMonitor;
import com.serenegiant.usb.UVCCamera;
import com.serenegiant.usb.UVCParam;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Đọc camera USB (UVC) trực tiếp qua cổng USB — dùng cho máy không hỗ trợ camera ngoài (vd Samsung). */
public class UsbCam {
    interface Listener { void onUsbEvent(String event); }

    private final Activity act;
    private final TextureView tex;
    private final Listener listener;
    private final USBMonitor monitor;
    private final Handler bg;
    private UVCCamera cam;
    private UsbDevice wanted;
    private volatile String state = "idle", msg = "", name = "";
    private volatile int w, h;
    private final Object lock = new Object();
    private byte[] frame;
    private long seq;
    private boolean wantMax;
    private final UsbManager um;
    private static final String ACT_PERM = "vn.tingting.photobooth.USB_PERMISSION";
    private int permGen;

    UsbCam(Activity a, TextureView t, Listener l) {
        act = a; tex = t; listener = l;
        HandlerThread ht = new HandlerThread("usbcam"); ht.start();
        bg = new Handler(ht.getLooper());
        um = (UsbManager) a.getSystemService(Context.USB_SERVICE);
        IntentFilter f = new IntentFilter(ACT_PERM);
        if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(permRx, f, Context.RECEIVER_NOT_EXPORTED); else a.registerReceiver(permRx, f);
        monitor = new USBMonitor(a, new USBMonitor.OnDeviceConnectListener() {
            @Override public void onAttach(UsbDevice d) { if (isVideo(d)) listener.onUsbEvent("attach"); }
            @Override public void onDetach(UsbDevice d) {
                if (isVideo(d)) { if (cam != null && d.equals(cam.getDevice())) bg.post(() -> closeInternal("Đã rút camera USB")); listener.onUsbEvent("detach"); }
            }
            @Override public void onDeviceOpen(UsbDevice d, USBMonitor.UsbControlBlock cb, boolean createNew) { bg.post(() -> openInternal(cb)); }
            @Override public void onDeviceClose(UsbDevice d, USBMonitor.UsbControlBlock cb) { }
            @Override public void onCancel(UsbDevice d) { state = "error"; msg = "Chưa cho phép app dùng thiết bị USB"; listener.onUsbEvent("status"); }
        });
    }

    void register() { monitor.register(); }
    void unregister() { monitor.unregister(); }
    void destroy() { try { act.unregisterReceiver(permRx); } catch (Exception e) { } bg.post(() -> { closeInternal(""); monitor.destroy(); }); }

    static boolean isVideo(UsbDevice d) {
        if (d.getDeviceClass() == UsbConstants.USB_CLASS_VIDEO) return true;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            if (f.getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO) return true;
        }
        return false;
    }

    static String label(UsbDevice d) {
        String n = null;
        try { n = d.getProductName(); } catch (Exception e) { }
        String m = null;
        try { m = d.getManufacturerName(); } catch (Exception e) { }
        String s = ((m != null ? m + " " : "") + (n != null ? n : "")).trim();
        return s.isEmpty() ? "Camera USB" : s;
    }

    String list() {
        JSONArray a = new JSONArray();
        try {
            for (UsbDevice d : monitor.getDeviceList()) {
                if (!isVideo(d)) continue;
                JSONObject o = new JSONObject();
                o.put("id", d.getDeviceName()); o.put("name", label(d));
                a.put(o);
            }
        } catch (Exception e) { }
        return a.toString();
    }

    String status() {
        JSONObject o = new JSONObject();
        try { o.put("state", state); o.put("msg", msg); o.put("w", w); o.put("h", h); o.put("name", name); o.put("seq", seq); o.put("sizes", sizes); o.put("diag", diag + (irErr.isEmpty() ? "" : " · IR " + irErr)); o.put("log", logTail); } catch (Exception e) { }
        return o.toString();
    }

    void open(String id, boolean max) {
        wantMax = max; wanted = null;
        for (UsbDevice d : monitor.getDeviceList()) {
            if (d.getDeviceName().equals(id) || id.isEmpty() && isVideo(d)) { wanted = d; break; }
        }
        if (wanted == null) { state = "error"; msg = "Không thấy camera USB. Cắm lại cáp và bật USB Streaming trên máy ảnh."; return; }
        name = label(wanted);
        if (act.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            state = "waiting"; msg = "Cần quyền Camera: bấm Cho phép rồi chọn lại camera USB";
            act.runOnUiThread(() -> act.requestPermissions(new String[]{Manifest.permission.CAMERA}, 7));
            return;
        }
        state = "waiting"; msg = "Đang xin quyền USB — bấm Cho phép/OK trên hộp thoại";
        final UsbDevice d = wanted;
        final int gen = ++permGen;
        bg.post(() -> {
            closeInternal(""); state = "waiting";
            if (um.hasPermission(d)) { act.runOnUiThread(() -> monitor.requestPermission(d)); return; }
            act.runOnUiThread(() -> {
                try {
                    Intent it = new Intent(ACT_PERM).setPackage(act.getPackageName());
                    int fl = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                    um.requestPermission(d, PendingIntent.getBroadcast(act, 0, it, fl | PendingIntent.FLAG_UPDATE_CURRENT));
                } catch (Throwable e) { act.runOnUiThread(() -> monitor.requestPermission(d)); }
            });
            pollPerm(d, gen, 0);
        });
    }

    /** Dự phòng: tự kiểm tra quyền mỗi 0,5s (phòng khi hệ thống không gửi kết quả về). */
    private void pollPerm(UsbDevice d, int gen, int n) {
        bg.postDelayed(() -> {
            if (gen != permGen || cam != null || !"waiting".equals(state)) return;
            if (um.hasPermission(d)) { msg = "Đã có quyền USB, đang mở camera…"; act.runOnUiThread(() -> monitor.requestPermission(d)); return; }
            if (n < 240) pollPerm(d, gen, n + 1);
            else fail("Chưa được cấp quyền USB. Rút cáp, cắm lại và bấm Cho phép.");
        }, 500);
    }

    private final BroadcastReceiver permRx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            final UsbDevice d = wanted;
            if (d == null) return;
            boolean ok = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) || um.hasPermission(d);
            if (ok) { msg = "Đã có quyền USB, đang mở camera…"; monitor.requestPermission(d); }
            else { permGen++; fail("Bạn đã từ chối quyền USB. Rút cáp, cắm lại và bấm Cho phép."); }
        }
    };

    void retry() { if (wanted != null) open(wanted.getDeviceName(), wantMax); }

    void close() { bg.post(() -> closeInternal("")); }

    // ---- mở camera + tự thử lần lượt các chế độ cho đến khi có hình ----
    private USBMonitor.UsbControlBlock ctl;
    private List<int[]> cands;
    private int ci, quirk, tryGen, smode;
    private SurfaceTexture ownSt; private Surface ownSurf;
    private ImageReader ir; private Handler irH; private Bitmap irBm; private byte[] irJpeg; private long lastIr; private volatile String irErr = "";
    private static final String[] SNAME = {"ImageReader RGBA", "ImageReader RGBX", "TextureView", "SurfaceTexture"};
    private volatile String logTail = "";
    private volatile String sizes = "", diag = "";
    interface Sup { String get() throws Exception; }
    private static String safe(Sup f) { try { String v = f.get(); return v == null ? "?" : v; } catch (Throwable e) { return "?"; } }

    private void openInternal(USBMonitor.UsbControlBlock cb) {
        closeInternal("");
        ctl = cb; quirk = 0; smode = 0; cands = null; ci = 0; logTail = "";
        try { Runtime.getRuntime().exec(new String[]{"logcat", "-c"}).waitFor(); } catch (Throwable e) { }
        state = "waiting"; msg = "Đang mở camera USB…";
        diag = "USB " + safe(() -> cb.getUsbVersion());
        // Android/Samsung có thể đã gắn driver camera của hệ thống vào cổng video → giành lại (force) rồi nhả cho thư viện dùng
        try {
            android.hardware.usb.UsbDeviceConnection cn = cb.getConnection();
            UsbDevice dv = cb.getDevice();
            int busy = 0, n = 0;
            for (int i = 0; i < dv.getInterfaceCount(); i++) {
                UsbInterface f = dv.getInterface(i);
                if (f.getInterfaceClass() != UsbConstants.USB_CLASS_VIDEO) continue;
                n++;
                if (!cn.claimInterface(f, false)) { busy++; cn.claimInterface(f, true); }
                cn.releaseInterface(f);
            }
            diag += " · video if " + n + (busy > 0 ? " · đã giành lại " + busy + " cổng từ hệ thống" : "");
        } catch (Throwable e) { diag += " · claim lỗi " + e.getClass().getSimpleName(); }
        // Cách 1: tự đọc UVC bằng Java (bulk) — nếu không có hình sau 6s thì quay về thư viện libuvc
        final int g = tryGen;
        JUvc j = null;
        try {
            j = JUvc.start(cb.getConnection(), cb.getDevice(), wantMax, jpg -> { synchronized (lock) { irJpeg = jpg; seq++; } });
        } catch (Throwable e) { diag += " · JUVC " + e.getClass().getSimpleName(); }
        if (j != null && j.ok) {
            juvc = j;
            w = j.w; h = j.h;
            state = "open"; msg = "Đang thử đọc trực tiếp (Java UVC) MJPEG " + w + "×" + h + " [" + diag + "]";
            Log.i("UsbCam", "JUVC " + j.info);
            listener.onUsbEvent("status");
            final long s0 = seq;
            final JUvc jj = j;
            bg.postDelayed(() -> {
                if (g != tryGen || juvc != jj) return;
                if (seq > s0 + 2) { msg = "Camera USB " + w + "×" + h + " (Java UVC)"; diag += " · JUVC ok"; }
                else {
                    diag += " · JUVC không có hình (" + jj.frames + " khung, " + jj.bad + " lỗi, rx " + jj.rx + ", fail " + jj.fail + "; " + jj.info + ")";
                    jj.stop(); juvc = null;
                    attempt(g);
                }
            }, 6000);
            return;
        }
        if (j != null) diag += " · JUVC " + j.err;
        attempt(g);
    }

    private JUvc juvc;

    private static String fmt(int type) { return type == UVCCamera.UVC_VS_FRAME_MJPEG ? "MJPEG" : "YUYV"; }

    private List<int[]> buildCands(List<Size> list) {
        List<int[]> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        long cap = wantMax ? 3840L * 2160 : 1920L * 1080;
        if (list != null) for (Size z : list) {
            sb.append(fmt(z.type)).append(' ').append(z.width).append('x').append(z.height);
            int fps = 0;
            List<Integer> fl = z.fpsList;
            if (fl != null && !fl.isEmpty()) {
                if (fl.contains(30)) fps = 30; else if (fl.contains(25)) fps = 25; else if (fl.contains(24)) fps = 24;
                else for (int f : fl) fps = Math.max(fps, f);
                sb.append('@').append(fl);
            } else fps = z.fps > 0 ? z.fps : 30;
            sb.append("; ");
            if ((long) z.width * z.height > cap || z.width < 320) continue;
            out.add(new int[]{z.width, z.height, z.type, fps});
        }
        sizes = sb.toString();
        // ưu tiên: MJPEG 1080p, MJPEG 720p, YUYV 720p, rồi còn lại (MJPEG trước, lớn trước)
        Collections.sort(out, (x, y) -> score(y) - score(x));
        if (out.size() > 8) out = new ArrayList<>(out.subList(0, 8));
        if (out.isEmpty()) {
            out.add(new int[]{1920, 1080, UVCCamera.UVC_VS_FRAME_MJPEG, 30});
            out.add(new int[]{1280, 720, UVCCamera.UVC_VS_FRAME_MJPEG, 30});
            out.add(new int[]{1280, 720, UVCCamera.UVC_VS_FRAME_UNCOMPRESSED, 30});
            out.add(new int[]{640, 480, UVCCamera.UVC_VS_FRAME_UNCOMPRESSED, 30});
        }
        return out;
    }

    private int score(int[] t) {
        boolean mj = t[2] == UVCCamera.UVC_VS_FRAME_MJPEG;
        if (mj && t[0] == 1920 && t[1] == 1080) return 1000000;
        if (mj && t[0] == 1280 && t[1] == 720) return 900000;
        if (!mj && t[0] == 1280 && t[1] == 720) return 800000;
        return (mj ? 400000 : 0) + Math.min(399999, t[0] * t[1] / 10);
    }

    private void destroyCam() {
        if (cam != null) {
            try { cam.stopPreview(); } catch (Throwable e) { }
            try { cam.destroy(); } catch (Throwable e) { }
            cam = null;
        }
        closeIr();
    }

    private void closeIr() {
        if (ir != null) { try { ir.setOnImageAvailableListener(null, null); ir.close(); } catch (Throwable e) { } ir = null; }
        synchronized (lock) { irJpeg = null; }
    }

    /** Lấy khung hình từ ImageReader (luôn đọc ra để thư viện không bị kẹt) → nén JPEG. */
    private void onIr(ImageReader r) {
        Image im = null;
        try {
            im = r.acquireLatestImage();
            if (im == null) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastIr < 45) return;
            lastIr = now;
            int iw = im.getWidth(), ih = im.getHeight();
            Image.Plane pl = im.getPlanes()[0];
            ByteBuffer b = pl.getBuffer();
            int ps = Math.max(1, pl.getPixelStride()), bw = pl.getRowStride() / ps;
            if (irBm == null || irBm.getWidth() != bw || irBm.getHeight() != ih) irBm = Bitmap.createBitmap(bw, ih, Bitmap.Config.ARGB_8888);
            b.rewind();
            int need = bw * ih * 4;
            if (b.remaining() < need) { ByteBuffer t = ByteBuffer.allocate(need); t.put(b); t.rewind(); b = t; }
            irBm.copyPixelsFromBuffer(b);
            irBm.setHasAlpha(false);
            Bitmap out = bw == iw ? irBm : Bitmap.createBitmap(irBm, 0, 0, iw, ih);
            ByteArrayOutputStream o = new ByteArrayOutputStream(iw * ih / 4);
            out.compress(Bitmap.CompressFormat.JPEG, 90, o);
            synchronized (lock) { irJpeg = o.toByteArray(); seq++; }
        } catch (Throwable e) {
            irErr = e.getClass().getSimpleName() + ": " + e.getMessage();
            Log.w("UsbCam", "ir", e);
        } finally {
            if (im != null) try { im.close(); } catch (Throwable e) { }
        }
    }

    private void attempt(final int gen) {
        if (gen != tryGen || ctl == null) return;
        try {
            if (cam == null) {
                UVCParam p = new UVCParam();
                if (quirk != 0) p.setQuirks(quirk);
                UVCCamera c = new UVCCamera(p);
                int r = c.open(ctl);
                if (r != 0) { try { c.destroy(); } catch (Throwable e) { } fail("Không mở được camera USB (mã " + r + ")"); return; }
                cam = c;
                if (cands == null) cands = buildCands(c.getSupportedSizeList());
            }
            if (ci >= cands.size()) {
                if (smode < 3) { smode++; ci = 0; destroyCam(); bg.post(() -> attempt(gen)); return; }
                if (quirk == 0) { quirk = UVCCamera.UVC_QUIRK_FIX_BANDWIDTH; smode = 0; ci = 0; destroyCam(); bg.post(() -> attempt(gen)); return; }
                destroyCam();
                logTail = readLog();
                fail("Máy ảnh không gửi hình ở mọi chế độ đã thử. [" + diag + "] Chế độ máy báo: " + sizes);
                return;
            }
            final int[] t = cands.get(ci);
            final String lb = fmt(t[2]) + " " + t[0] + "×" + t[1] + " " + t[3] + "fps";
            try { cam.stopPreview(); } catch (Throwable e) { }
            synchronized (lock) { frame = null; }
            cam.setPreviewSize(t[0], t[1], t[2], t[3]);
            Size ps = cam.getPreviewSize();
            w = ps.width; h = ps.height;
            Log.i("UsbCam", "try " + lb + " quirk=" + quirk + " smode=" + smode + " " + diag);
            if (smode <= 1) {
                if (irH == null) { HandlerThread iht = new HandlerThread("usbir"); iht.start(); irH = new Handler(iht.getLooper()); }
                closeIr();
                int fmtc = smode == 0 ? PixelFormat.RGBA_8888 : PixelFormat.RGBX_8888;
                ir = Build.VERSION.SDK_INT >= 29
                        ? ImageReader.newInstance(w, h, fmtc, 3, HardwareBuffer.USAGE_CPU_READ_OFTEN | HardwareBuffer.USAGE_CPU_WRITE_OFTEN)
                        : ImageReader.newInstance(w, h, fmtc, 3);
                ir.setOnImageAvailableListener(this::onIr, irH);
                cam.setPreviewDisplay(ir.getSurface());
            } else if (smode == 2) {
                SurfaceTexture st = tex.getSurfaceTexture();
                if (st == null) { ci = cands.size(); bg.post(() -> attempt(gen)); return; }
                st.setDefaultBufferSize(w, h); cam.setPreviewTexture(st);
            } else {
                if (ownSurf != null) { try { ownSurf.release(); } catch (Throwable e) { } }
                if (ownSt != null) { try { ownSt.release(); } catch (Throwable e) { } }
                ownSt = new SurfaceTexture(false); ownSt.setDefaultBufferSize(w, h); ownSurf = new Surface(ownSt);
                cam.setPreviewDisplay(ownSurf);
            }
            cam.setFrameCallback(frameCb, UVCCamera.PIXEL_FORMAT_NV21);
            cam.startPreview();
            state = "open";
            msg = "Đang thử " + lb + " · " + SNAME[smode] + (quirk != 0 ? " (chế độ băng thông)" : "") + " — " + (ci + 1) + "/" + cands.size() + " [" + diag + "]";
            listener.onUsbEvent("status");
            final long s0 = seq;
            bg.postDelayed(() -> {
                if (gen != tryGen || cam == null) return;
                if (seq == s0) { ci++; attempt(gen); }
                else msg = "Camera USB " + lb;
            }, 4500);
        } catch (Throwable e) {
            Log.w("UsbCam", "attempt error", e);
            ci++;
            bg.post(() -> attempt(gen));
        }
    }

    /** 40 dòng nhật ký gần nhất liên quan tới camera USB (log của chính app). */
    private static String readLog() {
        try {
            Process pr = Runtime.getRuntime().exec(new String[]{"logcat", "-d", "-v", "brief", "-t", "800"});
            BufferedReader r = new BufferedReader(new InputStreamReader(pr.getInputStream()));
            java.util.ArrayDeque<String> q = new java.util.ArrayDeque<>();
            String ln;
            while ((ln = r.readLine()) != null) {
                String l = ln.toLowerCase();
                if (l.contains("uvc") || l.contains("libusb") || l.contains("usbcam") || l.contains("preview") || l.contains("serenegiant") || l.contains("usb")) {
                    q.add(ln.length() > 160 ? ln.substring(0, 160) : ln);
                    if (q.size() > 40) q.poll();
                }
            }
            return String.join("\n", q);
        } catch (Throwable e) { return "log lỗi: " + e; }
    }

    private void fail(String m) { state = "error"; msg = m; listener.onUsbEvent("status"); }

    private void closeInternal(String m) {
        tryGen++;
        if (juvc != null) { try { juvc.stop(); } catch (Throwable e) { } juvc = null; synchronized (lock) { irJpeg = null; } }
        if (cam != null) {
            try { cam.stopPreview(); } catch (Throwable e) { }
            try { cam.destroy(); } catch (Throwable e) { }
            cam = null;
        }
        synchronized (lock) { frame = null; }
        if (!m.isEmpty()) { state = "error"; msg = m; listener.onUsbEvent("status"); }
        else if (!"waiting".equals(state)) state = "idle";
    }

    private final IFrameCallback frameCb = new IFrameCallback() {
        @Override public void onFrame(ByteBuffer b) {
            int n = b.remaining();
            synchronized (lock) {
                if (frame == null || frame.length != n) frame = new byte[n];
                b.get(frame);
                seq++;
            }
        }
    };

    /** Ảnh JPEG của khung hình mới nhất (null nếu chưa có). */
    byte[] jpeg(int quality) {
        byte[] copy;
        int fw = w, fh = h;
        synchronized (lock) {
            if (frame == null || frame.length < fw * fh * 3 / 2) return irJpeg == null ? null : irJpeg.clone();
            copy = frame.clone();
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream(fw * fh / 4);
        new YuvImage(copy, ImageFormat.NV21, fw, fh, null).compressToJpeg(new Rect(0, 0, fw, fh), quality, o);
        return o.toByteArray();
    }
}
