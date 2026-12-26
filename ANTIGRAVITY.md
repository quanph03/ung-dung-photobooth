# Ting Ting Photobooth: hướng dẫn cho Antigravity

> Dán toàn bộ file này vào Antigravity làm yêu cầu đầu tiên, sau khi mở thư mục `TingTing-Photobooth-source`.

## 1. Mục tiêu

Sửa app Android (thư mục `android/`) để **đọc được hình từ máy ảnh Sony A7 IV (ILCE-7M4) qua USB Streaming (UVC)** trên Samsung Galaxy S24 Ultra và Galaxy Tab S9 FE+. Sau đó build APK **ký bằng đúng keystore cũ** để cài đè lên app đang có.

## 2. Hiện trạng (đã kiểm tra trên máy thật)

| Hạng mục | Kết quả |
|---|---|
| Phát hiện thiết bị | OK: app thấy `Sony ILCE-7M4` |
| Quyền USB | OK từ APK 1.2 (tự kiểm tra `UsbManager.hasPermission` mỗi 0,5 giây) |
| `UVCCamera.open()` | OK (trả về 0), đọc được danh sách kiểu hình |
| Kiểu hình máy ảnh khai báo | Cáp USB 2.0: chỉ có `MJPEG 1280x720 @30`. Cáp USB 3: có `MJPEG 1920x1080` |
| `startPreview()` | **LỖI**: không có khung hình nào về (frame callback không chạy, `seq = 0`). Màn hình máy ảnh vẫn báo **"USB Streaming: Standby"**, tức là luồng hình chưa bao giờ được bắt đầu |
| App bên thứ ba **"USB Camera" (Shenyang)** trên cùng điện thoại | **LÊN HÌNH**, MJPG 1920x1080. Vậy điện thoại và máy ảnh đều ổn, lỗi nằm ở thư viện trong app này |

Những cách đã thử ở APK 1.3–1.5, đều thất bại:

- Tự thử lần lượt các kiểu hình (MJPEG/YUYV, nhiều độ phân giải và số khung hình).
- `UVC_QUIRK_FIX_BANDWIDTH`.
- Giành lại cổng video (`claimInterface(force=true)` rồi `release`).
- Hai kiểu bề mặt vẽ: TextureView ẩn 2x2, và `SurfaceTexture` tự tạo cộng `Surface`.

Thư viện đang dùng là `com.herohan:UVCAndroid:1.0.13`, dựa trên saki4510t/libuvc.

## 3. Việc cần làm (theo thứ tự)

1. **Lấy log thật.** Cổng USB của điện thoại đang dùng cho máy ảnh, nên kết nối adb qua Wi-Fi:
   - Trên điện thoại: Cài đặt → Tùy chọn nhà phát triển → **Gỡ lỗi không dây** → Ghép nối bằng mã.
   - Trên máy tính chạy lệnh `adb pair <ip:port>` rồi `adb connect <ip:port>`.
   - Đọc log bằng lệnh `adb logcat -v time | grep -iE "uvc|libusb|usbcam|serenegiant|UVCPreview"`.
   - Cần tìm lỗi khi `uvc_start_streaming` hoặc khi chọn alt setting.
2. **Xem descriptor USB** của máy ảnh (`UsbControlBlock.getRawDescriptors()` hoặc `lsusb -v` trên máy tính) để biết luồng video dùng endpoint **bulk** hay **isochronous**. Sony thường dùng bulk. Một số bản libuvc trên Android xử lý luồng bulk của thiết bị tốc độ SuperSpeed hoặc HighSpeed sai.
3. Nếu thư viện hiện tại không sửa được, **thay thư viện**. Gợi ý theo thứ tự:
   - `com.github.jiangdongguo:AndroidUSBCamera` (AUSBC 3.3.x), cũng dựa trên libuvc nhưng bảo trì tốt hơn.
   - Tự viết phần đọc UVC tối thiểu bằng `UsbDeviceConnection`: gửi PROBE/COMMIT qua control transfer, rồi đọc MJPEG qua `bulkTransfer` hoặc `UsbRequest` nếu endpoint là bulk. Mỗi khung là một JPEG, có thể trả thẳng cho web.
4. Build, cài lên máy (`adb install -r`), cắm A7 IV và xác nhận màn hình máy ảnh chuyển sang **"Output"** và app lên hình.

## 4. Ràng buộc bắt buộc (không được phá)

- **Giữ nguyên** `applicationId` `vn.tingting.photobooth` và file ký `android/tingting.jks` (alias `tingting`; mật khẩu nằm trong `android/keystore.properties`, file này không có trên git). Nếu không, APK mới sẽ không cài đè được.
- **Tăng `versionCode`** mỗi lần build (hiện tại là 6, bản 1.5).
- **Giữ nguyên giao tiếp với phần web**. Web gọi những API này trong `index.html`, tìm `startUsb`:
  - `window.Android.usbList()` trả về JSON `[{id, name}]`.
  - `window.Android.usbOpen(id, want4k)` và `window.Android.usbClose()`.
  - `window.Android.usbStatus()` trả về JSON `{state: idle|waiting|open|error, msg, w, h, seq, sizes, diag, log}`.
  - Khung hình JPEG mới nhất được phục vụ tại `https://appassets.androidplatform.net/usbcam/frame.jpg?q=<chất lượng>`. Trả 503 khi chưa có hình. Xem `shouldInterceptRequest` trong `MainActivity.java`.
  - Sự kiện cắm và rút cáp gửi sang web bằng `window.__usbEvent('attach'|'detach'|'status')`.
- Nếu thư viện mới trả thẳng JPEG (MJPEG) thì nên trả nguyên khung JPEG, khỏi chuyển sang NV21 rồi nén lại.
- `android/app/src/main/assets/app.html` là **bản sao** của `index.html`, dùng khi không có mạng. Khi sửa `index.html` thì copy sang.

## 5. Cấu trúc thư mục

```
index.html                  App photobooth (web, một file duy nhất). Bản mới nhất cũng được tải từ Google Drive
Code.gs                     Google Apps Script: lưu ảnh lên Drive và trả về bản app mới nhất (có KEY bí mật)
Ting Ting Photobooth.html   Trang loader (giống android/app/src/main/assets/index.html)
android/                    Dự án Android (Gradle 8.14.3, AGP 8.7.3, compileSdk 34, minSdk 26)
  app/src/main/java/vn/tingting/photobooth/MainActivity.java   WebView, JS bridge, phục vụ /usbcam/frame.jpg
  app/src/main/java/vn/tingting/photobooth/UsbCam.java         Phần đọc camera USB (chỗ cần sửa)
  app/src/main/res/xml/device_filter.xml                       Lọc thiết bị UVC (class 239/2 và 14)
  tingting.jks                                                 Keystore để ký APK (KHÔNG chia sẻ công khai)
```

Build: `cd android && ./gradlew assembleRelease`. File ra nằm ở `app/build/outputs/apk/release/app-release.apk`.

## 6. Bảo mật

- `android/tingting.jks`, `android/keystore.properties` và KEY thật (trong `secrets/Code.gs`, không có trên git), là thông tin bí mật. Không đưa lên GitHub công khai, không gửi cho người khác.
