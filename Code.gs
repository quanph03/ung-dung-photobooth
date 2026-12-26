/**
 * Ting Ting Photobooth – nhận ảnh từ app và lưu vào Google Drive.
 * Cấu trúc: Ting Ting Photobooth / 2026-12-10 / 14-32-05 Ten su kien / (anh-goc-1.jpg..., in-4x6.jpg, dai-2x6.jpg)
 * Mỗi thư mục lượt chụp được chia sẻ "Bất kỳ ai có đường liên kết – Người xem" để khách quét QR tải ảnh.
 */
const ROOT_ID = 'ID_THU_MUC_ANH';       // thư mục mặc định "Ting Ting Photobooth" (app có thể gửi link thư mục khác)
const KEY = 'DOI_THANH_MA_BAO_MAT_CUA_BAN';                       // mã bảo mật, phải giống ô "Mã bảo mật" trong app
const APP_FOLDER_ID = 'ID_THU_MUC_APP_RIENG_TU'; // thư mục riêng tư chứa các bản app (.html), luôn lấy bản mới nhất

function rootOf(id) {
  return DriveApp.getFolderById(id || ROOT_ID); // báo lỗi nếu tài khoản này không mở được thư mục
}

function doGet(e) {
  try {
    const p = (e && e.parameter) || {};
    if (p.key !== KEY) return out({ ok: false, error: 'Sai mã bảo mật' });
    if (p.action === 'app') return latestApp();
    const r = rootOf(p.root);
    return out({ ok: true, app: 'Ting Ting Photobooth', folder: r.getName(), url: r.getUrl() });
  } catch (err) {
    return out({ ok: false, error: 'Không mở được thư mục Drive này: ' + err });
  }
}

function doPost(e) {
  try {
    const b = JSON.parse(e.postData.contents);
    if (b.key !== KEY) return out({ ok: false, error: 'Sai mã bảo mật' });
    const root = rootOf(b.root);

    if (b.action === 'folder') {
      const dayName = String(b.day || Utilities.formatDate(new Date(), 'Asia/Ho_Chi_Minh', 'yyyy-MM-dd')).slice(0, 20);
      const it = root.getFoldersByName(dayName);
      const day = it.hasNext() ? it.next() : root.createFolder(dayName);
      const f = day.createFolder(String(b.name || 'luot').slice(0, 80));
      f.setSharing(DriveApp.Access.ANYONE_WITH_LINK, DriveApp.Permission.VIEW);
      return out({ ok: true, id: f.getId(), url: f.getUrl() });
    }

    if (b.action === 'file') {
      const f = DriveApp.getFolderById(b.folderId);
      if (!isUnder(f, root.getId())) return out({ ok: false, error: 'Thư mục không hợp lệ' });
      const name = String(b.name).replace(/[\/\\]/g, '-').slice(0, 80);
      const old = f.getFilesByName(name);
      while (old.hasNext()) old.next().setTrashed(true); // chụp lại / đổi khung thì thay file cũ
      const blob = Utilities.newBlob(Utilities.base64Decode(b.data), b.mime || 'image/jpeg', name);
      const file = f.createFile(blob);
      return out({ ok: true, id: file.getId() });
    }

    return out({ ok: false, error: 'Yêu cầu không hợp lệ' });
  } catch (err) {
    return out({ ok: false, error: String(err) });
  }
}

// Trả về bản app mới nhất trong APP_FOLDER_ID — Claude chỉ cần thêm file .html mới, không phải sửa script nữa
function latestApp() {
  const it = DriveApp.getFolderById(APP_FOLDER_ID).getFiles();
  let best = null;
  while (it.hasNext()) {
    const f = it.next();
    if (f.isTrashed() || !/\.html$/i.test(f.getName())) continue;
    if (!best || f.getDateCreated() > best.getDateCreated()) best = f;
  }
  if (!best) return out({ ok: false, error: 'Chưa có file app trong thư mục' });
  return out({ ok: true, version: best.getName(), html: best.getBlob().getDataAsString('UTF-8') });
}

function isUnder(folder, id) {
  let f = folder;
  for (let i = 0; i < 3; i++) {
    const p = f.getParents();
    if (!p.hasNext()) return false;
    f = p.next();
    if (f.getId() === id) return true;
  }
  return false;
}

function out(o) {
  return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON);
}
