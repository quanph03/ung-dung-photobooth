package vn.tingting.photobooth;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Đọc camera UVC trực tiếp bằng Java (không qua libuvc), cho thiết bị truyền hình qua endpoint BULK
 * (vd Sony Alpha ở chế độ USB Streaming). Tự gửi PROBE/COMMIT rồi ghép các gói MJPEG thành từng ảnh JPEG.
 */
final class JUvc {
    interface Sink { void frame(byte[] jpeg); }

    boolean ok;
    int w, h;
    String info = "", err = "";
    volatile int frames, bad, rx, fail, chunk;

    private volatile boolean run;
    private Thread th;
    private UsbDeviceConnection cn;
    private UsbInterface vs;
    private UsbEndpoint ep;
    private int maxPayload;

    private static final int SC_VIDEOSTREAMING = 2;

    static JUvc start(UsbDeviceConnection cn, UsbDevice d, boolean max, Sink sink) {
        JUvc j = new JUvc();
        try { j.init(cn, d, max, sink); }
        catch (Throwable e) { j.err = e.getClass().getSimpleName() + ": " + e.getMessage(); j.ok = false; j.cleanup(); }
        return j;
    }

    private static int u16(byte[] b, int o) { return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8; }
    private static int u32(byte[] b, int o) { return u16(b, o) | u16(b, o + 2) << 16; }
    private static void p16(byte[] b, int o, int v) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); }
    private static void p32(byte[] b, int o, int v) { p16(b, o, v); p16(b, o + 2, v >> 16); }

    private void init(UsbDeviceConnection c, UsbDevice d, boolean max, Sink sink) throws Exception {
        cn = c;
        byte[] raw = c.getRawDescriptors();
        if (raw == null) { err = "không đọc được descriptor"; return; }

        // ---- phân tích descriptor: tìm interface VideoStreaming + các khung MJPEG ----
        int curIf = -1, curCls = -1, curSub = -1, bcdUVC = 0x0100, vsIf = -1;
        int curFmt = -1; boolean curMjpeg = false;
        List<int[]> fr = new ArrayList<>(); // {ifnum, fmtIdx, frameIdx, w, h, defInterval}
        for (int i = 0; i + 1 < raw.length; ) {
            int len = raw[i] & 0xff, type = raw[i + 1] & 0xff;
            if (len < 2 || i + len > raw.length) break;
            if (type == 0x04 && len >= 9) { curIf = raw[i + 2] & 0xff; curCls = raw[i + 5] & 0xff; curSub = raw[i + 6] & 0xff; }
            else if (type == 0x24 && curCls == UsbConstants.USB_CLASS_VIDEO) {
                int sub = raw[i + 2] & 0xff;
                if (curSub == 1 && sub == 0x01 && len >= 5) bcdUVC = u16(raw, i + 3);
                if (curSub == SC_VIDEOSTREAMING) {
                    if (sub == 0x06 && len >= 4) { curFmt = raw[i + 3] & 0xff; curMjpeg = true; }
                    else if (sub == 0x04 || sub == 0x10 || sub == 0x0C) curMjpeg = false;
                    else if (sub == 0x07 && curMjpeg && len >= 26) {
                        fr.add(new int[]{curIf, curFmt, raw[i + 3] & 0xff, u16(raw, i + 5), u16(raw, i + 7), u32(raw, i + 21)});
                    }
                }
            }
            i += len;
        }
        if (fr.isEmpty()) { err = "không thấy khung MJPEG"; return; }

        long cap = max ? 3840L * 2160 : 1920L * 1080;
        int[] best = null;
        for (int[] f : fr) {
            if ((long) f[3] * f[4] > cap) continue;
            if (best == null || (long) f[3] * f[4] > (long) best[3] * best[4]) best = f;
        }
        if (best == null) best = fr.get(0);
        vsIf = best[0];

        // ---- interface VS alt 0 phải có endpoint BULK IN ----
        UsbInterface alt0 = null;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            if (f.getId() == vsIf && f.getAlternateSetting() == 0) { alt0 = f; break; }
        }
        if (alt0 == null) { err = "không thấy interface VS " + vsIf; return; }
        for (int e = 0; e < alt0.getEndpointCount(); e++) {
            UsbEndpoint x = alt0.getEndpoint(e);
            if (x.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK && x.getDirection() == UsbConstants.USB_DIR_IN) { ep = x; break; }
        }
        if (ep == null) { err = "camera dùng isochronous (không đọc Java được)"; return; }

        vs = alt0;
        if (!c.claimInterface(vs, true)) { err = "không giành được interface VS"; return; }
        try { c.setInterface(vs); } catch (Throwable ignore) { }

        // ---- PROBE / COMMIT ----
        int plen = bcdUVC >= 0x0150 ? 48 : bcdUVC >= 0x0110 ? 34 : 26;
        byte[] pb = new byte[plen];
        c.controlTransfer(0xA1, 0x81, 0x0100, vsIf, pb, plen, 1000); // GET_CUR probe (giá trị hiện tại)
        p16(pb, 0, 1);              // bmHint: giữ dwFrameInterval
        pb[2] = (byte) best[1];     // bFormatIndex
        pb[3] = (byte) best[2];     // bFrameIndex
        if (best[5] > 0) p32(pb, 4, best[5]);
        int r = c.controlTransfer(0x21, 0x01, 0x0100, vsIf, pb, plen, 1000);
        if (r < 0) { // một số máy chỉ nhận độ dài 26 hoặc 34
            for (int alt : new int[]{34, 26, 48}) {
                if (alt == plen) continue;
                byte[] q = new byte[alt]; System.arraycopy(pb, 0, q, 0, Math.min(alt, plen));
                r = c.controlTransfer(0x21, 0x01, 0x0100, vsIf, q, alt, 1000);
                if (r >= 0) { pb = q; plen = alt; break; }
            }
        }
        if (r < 0) { err = "PROBE SET_CUR lỗi"; cleanup(); return; }
        c.controlTransfer(0xA1, 0x81, 0x0100, vsIf, pb, plen, 1000); // GET_CUR probe (giá trị đã thoả thuận)
        maxPayload = u32(pb, 22);
        int maxFrame = u32(pb, 18);
        r = c.controlTransfer(0x21, 0x01, 0x0200, vsIf, pb, plen, 1000); // SET_CUR commit
        if (r < 0) { err = "COMMIT lỗi"; cleanup(); return; }

        w = best[3]; h = best[4];
        info = "bulk ep 0x" + Integer.toHexString(ep.getAddress()) + " fmt" + best[1] + "/frm" + best[2] + " " + w + "x" + h
                + " payload " + maxPayload + " frame " + maxFrame + " uvc " + Integer.toHexString(bcdUVC);
        ok = true;

        final int bufSize = 16384; // đọc từng khúc nhỏ: Android không cấp được bộ nhớ liền 1,4MB cho một lần đọc
        run = true;
        th = new Thread(() -> loop(sink, bufSize), "juvc");
        th.setPriority(Thread.MAX_PRIORITY);
        th.start();
    }

    private void loop(Sink sink, int bufSize) {
        byte[] buf = new byte[bufSize];
        ByteArrayOutputStream fb = new ByteArrayOutputStream(512 * 1024);
        int lastFid = -1, payRemain = 0;
        boolean pendingEof = false;
        while (run) {
            int n = cn.bulkTransfer(ep, buf, chunk > 0 ? chunk : buf.length, 1000);
            if (n < 0) { fail++; if (fail % 50 == 0 && chunk == 0) chunk = 512 * 8; continue; }
            if (n == 0) { if (payRemain > 0) { payRemain = 0; if (pendingEof) emit(fb, sink); } continue; } // gói rỗng = hết payload
            rx++;
            int L = chunk > 0 ? chunk : buf.length;
            if (payRemain <= 0) { // gói mới: có header UVC
                int hl = buf[0] & 0xff, bh = buf[1] & 0xff;
                if (hl < 2 || hl > n || hl > 12) { bad++; continue; }
                int fid = bh & 1;
                boolean eof = (bh & 0x02) != 0;
                if ((bh & 0x40) != 0) { fb.reset(); lastFid = fid; bad++; continue; } // lỗi luồng → bỏ khung
                if (lastFid != -1 && fid != lastFid && fb.size() > 0) emit(fb, sink);
                lastFid = fid;
                fb.write(buf, hl, n - hl);
                payRemain = (n == L && maxPayload > L) ? maxPayload - n : 0;
                pendingEof = eof;
                if (eof && payRemain <= 0) emit(fb, sink);
            } else { // phần tiếp theo của một gói lớn
                fb.write(buf, 0, n);
                payRemain -= n;
                if (n < L) payRemain = 0;
                if (payRemain <= 0 && pendingEof) emit(fb, sink);
            }
        }
    }

    private void emit(ByteArrayOutputStream fb, Sink sink) {
        byte[] f = fb.toByteArray();
        fb.reset();
        if (f.length > 200 && (f[0] & 0xff) == 0xFF && (f[1] & 0xff) == 0xD8) { frames++; sink.frame(f); }
        else bad++;
    }

    void stop() {
        run = false;
        if (th != null) { try { th.join(1500); } catch (InterruptedException ignore) { } th = null; }
        cleanup();
    }

    private void cleanup() {
        try { if (cn != null && vs != null) cn.releaseInterface(vs); } catch (Throwable ignore) { }
    }
}
