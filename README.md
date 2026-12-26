# Ting Ting Photobooth

App photobooth của Tiệm ảnh Ting Ting. Có các phần sau:

- **App web chạy trong một file:** `index.html`. Có camera, đếm ngược, khung 2x6/4x6, bộ lọc màu, làm mịn da, chọn và xếp ảnh vào khung, và mã QR tải ảnh in ngay trên ảnh.
- **Lưu ảnh lên Google Drive:** `Code.gs` (Google Apps Script). Script này cũng trả về bản app mới nhất cho trang loader.
- **Trang loader:** `Ting Ting Photobooth.html` (cùng nội dung với `netlify/index.html` và `android/app/src/main/assets/index.html`).
- **App Android:** thư mục `android/`. Gồm WebView, in ảnh và đọc camera USB (UVC). Có bộ đọc UVC tự viết bằng Java (`JUvc.java`) cho máy Sony A7 IV.

## Bí mật (không có trên git)

| File | Nội dung |
|---|---|
| `secrets/Code.gs` | Bản `Code.gs` đầy đủ, có mã bảo mật và mã các thư mục Drive. `Code.gs` trên git chỉ có chữ giữ chỗ |
| `secrets/drive-ids.txt` | Mã thư mục ảnh và thư mục app riêng tư |
| `android/tingting.jks` + `android/keystore.properties` | File ký APK và mật khẩu. Phải dùng đúng file này thì APK mới cài đè lên bản cũ được |

Nội dung mẫu cho `android/keystore.properties`:

```
storeFile=tingting.jks
storePassword=...
keyAlias=tingting
keyPassword=...
```

Nếu không có `android/keystore.properties`, bản build sẽ ký bằng khóa debug và không cài đè được lên app đang có.

Trong app trên git, ô thư mục Drive và ô mã bảo mật mặc định để trống. Bạn điền một lần trong phần Cài đặt, app sẽ tự nhớ.

## Build APK

```bash
cd android && ./gradlew assembleRelease
```

File APK nằm ở `android/app/build/outputs/apk/release/app-release.apk`.

## Cập nhật app web

Tải `index.html` lên thư mục app riêng tư trên Drive, đặt tên là **file mới** theo mẫu `app-YYYY-MM-DD-vN.html`. Trang loader luôn lấy bản mới nhất, nên máy đang dùng chỉ cần tải lại là có bản mới. Sửa phần web thì không phải cài lại APK.

Xem thêm `ANTIGRAVITY.md`: hướng dẫn chi tiết khi sửa bằng AI agent.
