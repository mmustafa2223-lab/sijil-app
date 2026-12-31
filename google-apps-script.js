// الصق هذا الكود في script.google.com ثم Deploy -> Web app
// Execute as: Me | Who has access: Anyone
const FOLDER_NAME = 'SijilBackup';
const SECRET_TOKEN = ''; // اختياري: ضع رمز سري هنا وطابقه داخل التطبيق

function getFolder() {
  const it = DriveApp.getFoldersByName(FOLDER_NAME);
  return it.hasNext() ? it.next() : DriveApp.createFolder(FOLDER_NAME);
}

function upsertText(folder, name, content) {
  const it = folder.getFilesByName(name);
  if (it.hasNext()) {
    const f = it.next();
    f.setContent(content);
    return f;
  }
  return folder.createFile(name, content, MimeType.PLAIN_TEXT);
}

function upsertBinary(folder, name, base64, mimeType) {
  const blob = Utilities.newBlob(Utilities.base64Decode(base64), mimeType, name);
  const it = folder.getFilesByName(name);
  if (it.hasNext()) {
    const f = it.next();
    f.setTrashed(true);
  }
  return folder.createFile(blob);
}

function json(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}

function checkToken(t) {
  return !SECRET_TOKEN || String(t || '') === SECRET_TOKEN;
}

function doGet(e) {
  const p = (e && e.parameter) || {};
  if (!checkToken(p.token)) return json({ ok: false, error: 'unauthorized' });
  const action = p.action || 'ping';
  const folder = getFolder();
  if (action === 'ping') return json({ ok: true });
  if (action === 'load') {
    const name = p.filename || 'sijil-drive-backup.json';
    const it = folder.getFilesByName(name);
    if (!it.hasNext()) return json({ ok: false, error: 'not_found' });
    const f = it.next();
    return json({ ok: true, data: f.getBlob().getDataAsString('UTF-8'), updatedAt: f.getLastUpdated().toISOString() });
  }
  return json({ ok: false, error: 'unknown_action' });
}

function doPost(e) {
  try {
    const body = JSON.parse(e.postData.contents);
    if (!checkToken(body.token)) return json({ ok: false, error: 'unauthorized' });
    if (body.action !== 'save') return json({ ok: false, error: 'unknown_action' });
    const folder = getFolder();
    const name = body.filename || 'sijil-drive-backup.json';
    upsertText(folder, name, body.data);
    if (body.daily && body.date) {
      upsertText(folder, 'sijil-' + body.date + '.json', body.data);
    }
    if (body.excelBase64) {
      upsertBinary(
        folder,
        body.excelName || 'sijil-latest.xlsx',
        body.excelBase64,
        'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'
      );
    }
    return json({ ok: true, updatedAt: new Date().toISOString() });
  } catch (err) {
    return json({ ok: false, error: String(err) });
  }
}