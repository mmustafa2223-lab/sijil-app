package com.mustafa.sijil;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class DriveBackupManager {
    public static final String PREFS = "sijil_backup_prefs";
    public static final String OLD_PREFS = "MainActivity";
    public static final String KEY_DRIVE_URI = "drive_uri";
    public static final String KEY_SCRIPT_URL = "script_url";
    public static final String KEY_SCRIPT_TOKEN = "script_token";
    public static final String KEY_AUTO = "auto_enabled";
    public static final String KEY_DAILY = "daily_copy";
    public static final String KEY_EXCEL_SYNC = "excel_sync";
    public static final String KEY_LAST_OK_MS = "last_ok_ms";
    public static final String KEY_LAST_OK_MODE = "last_ok_mode";
    public static final String KEY_LAST_ERR = "last_error";
    public static final String KEY_PENDING = "pending";
    public static final String KEY_LAST_HASH = "last_uploaded_hash";
    public static final String KEY_LAST_SNAP_MS = "last_local_snap_ms";

    private static final String SNAPSHOT_FILE = "pending_backup.json";
    private static final String EXCEL_FILE = "pending_excel.b64";
    private static final String SNAP_DIR = "snapshots";
    private static final int MAX_LOCAL_SNAPS = 5;
    private static final long MIN_AUTO_SNAP_GAP_MS = 10L * 60L * 1000L;

    private static final String BACKUP_FILENAME = "sijil-drive-backup.json";
    private static final String EXCEL_FILENAME = "sijil-latest.xlsx";
    private static final int JOB_ID = 4201;
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 25000;
    private static final int MAX_REDIRECTS = 5;

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    public interface SyncCallback {
        void onDone(boolean ok, boolean needsRetry, String message);
    }

    public interface DataCallback {
        void onDone(boolean ok, String dataOrError);
    }

    private DriveBackupManager() {}

    public static SharedPreferences prefs(Context ctx) {
        SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!p.contains(KEY_DRIVE_URI)) {
            SharedPreferences old = ctx.getApplicationContext().getSharedPreferences(OLD_PREFS, Context.MODE_PRIVATE);
            String oldUri = old.getString("drive", null);
            if (oldUri != null && !oldUri.isEmpty()) {
                p.edit().putString(KEY_DRIVE_URI, oldUri).apply();
            }
        }
        return p;
    }

    public static String getSafUri(Context ctx) {
        return prefs(ctx).getString(KEY_DRIVE_URI, "");
    }

    public static void setSafUri(Context ctx, String uri) {
        SharedPreferences.Editor ed = prefs(ctx).edit();
        if (uri == null || uri.isEmpty()) {
            ed.remove(KEY_DRIVE_URI);
        } else {
            ed.putString(KEY_DRIVE_URI, uri);
            ed.putInt(KEY_LAST_HASH, 0);
        }
        ed.apply();
    }

    public static String getScriptUrl(Context ctx) {
        return prefs(ctx).getString(KEY_SCRIPT_URL, "");
    }

    public static String getScriptToken(Context ctx) {
        return prefs(ctx).getString(KEY_SCRIPT_TOKEN, "");
    }

    public static boolean isAutoEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_AUTO, true);
    }

    public static boolean isDailyEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_DAILY, true);
    }

    public static boolean isExcelSyncEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EXCEL_SYNC, false);
    }

    public static boolean hasAnyTarget(Context ctx) {
        return !getSafUri(ctx).isEmpty() || isValidScriptUrl(getScriptUrl(ctx));
    }

    public static boolean isPending(Context ctx) {
        return prefs(ctx).getBoolean(KEY_PENDING, false);
    }

    public static boolean isValidScriptUrl(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        if (!s.startsWith("https://")) return false;
        try {
            URL u = new URL(s);
            String host = u.getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.US);
            return host.equals("script.google.com") || host.equals("script.googleusercontent.com");
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isOnline(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps == null) return false;
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean hasNonEmptyMonths(String json) {
        if (json == null || json.trim().isEmpty()) return false;
        try {
            JSONObject obj = new JSONObject(json);
            JSONObject months = obj.optJSONObject("months");
            return months != null && months.length() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static synchronized void writeFileAtomic(Context ctx, String name, String content) {
        if (content == null) return;
        File dir = ctx.getApplicationContext().getFilesDir();
        File tmp = new File(dir, name + ".tmp");
        File target = new File(dir, name);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(content.getBytes("UTF-8"));
            fos.getFD().sync();
        } catch (Exception e) {
            return;
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(content.getBytes("UTF-8"));
            } catch (Exception ignored) {}
            tmp.delete();
        }
    }

    private static synchronized String readFileUtf8(File target) {
        if (target == null || !target.exists()) return null;
        try (FileInputStream fis = new FileInputStream(target)) {
            return readStreamUtf8(fis);
        } catch (Exception e) {
            return null;
        }
    }

    public static synchronized void saveSnapshot(Context ctx, String json) {
        if (json == null || json.isEmpty()) return;
        writeFileAtomic(ctx, SNAPSHOT_FILE, json);
    }

    public static synchronized void saveExcelPending(Context ctx, String excelB64) {
        if (excelB64 == null || excelB64.isEmpty()) return;
        writeFileAtomic(ctx, EXCEL_FILE, excelB64);
    }

    public static synchronized String readSnapshot(Context ctx) {
        return readFileUtf8(new File(ctx.getApplicationContext().getFilesDir(), SNAPSHOT_FILE));
    }

    public static synchronized String readExcelPending(Context ctx) {
        return readFileUtf8(new File(ctx.getApplicationContext().getFilesDir(), EXCEL_FILE));
    }

    public static synchronized void recordLocalSnapshot(Context ctx, String json, boolean force) {
        if (!hasNonEmptyMonths(json)) return;
        long now = System.currentTimeMillis();
        long last = prefs(ctx).getLong(KEY_LAST_SNAP_MS, 0);
        if (!force && (now - last) < MIN_AUTO_SNAP_GAP_MS) return;

        File dir = new File(ctx.getApplicationContext().getFilesDir(), SNAP_DIR);
        if (!dir.exists() && !dir.mkdirs()) return;

        String name = "snap_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(now)) + ".json";
        File out = new File(dir, name);
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(json.getBytes("UTF-8"));
            prefs(ctx).edit().putLong(KEY_LAST_SNAP_MS, now).apply();
        } catch (Exception ignored) {
            return;
        }

        File[] files = dir.listFiles((d, n) -> n.startsWith("snap_") && n.endsWith(".json"));
        if (files != null && files.length > MAX_LOCAL_SNAPS) {
            Arrays.sort(files, (a, b) -> b.getName().compareTo(a.getName()));
            for (int i = MAX_LOCAL_SNAPS; i < files.length; i++) {
                files[i].delete();
            }
        }
    }

    public static String listLocalSnapshotsJson(Context ctx) {
        JSONArray arr = new JSONArray();
        File dir = new File(ctx.getApplicationContext().getFilesDir(), SNAP_DIR);
        File[] files = dir.listFiles((d, n) -> n.startsWith("snap_") && n.endsWith(".json"));
        if (files != null) {
            Arrays.sort(files, (a, b) -> b.getName().compareTo(a.getName()));
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
            for (File f : files) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", f.getName());
                    o.put("label", fmt.format(new Date(f.lastModified())));
                    o.put("sizeKb", Math.max(1, Math.round(f.length() / 1024f)));
                    arr.put(o);
                } catch (Exception ignored) {}
            }
        }
        return arr.toString();
    }

    public static void readLocalSnapshotAsync(Context ctx, String id, DataCallback cb) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            if (id == null || !id.matches("snap_[0-9]{8}_[0-9]{6}\\.json")) {
                cb.onDone(false, "اسم النسخة غير صالح");
                return;
            }
            File f = new File(new File(app.getFilesDir(), SNAP_DIR), id);
            String data = readFileUtf8(f);
            if (data == null || data.isEmpty()) {
                cb.onDone(false, "تعذر قراءة النسخة المحلية");
            } else {
                cb.onDone(true, data);
            }
        });
    }

    public static void queueAndSyncAsync(Context ctx, String json, String excelB64, boolean force, SyncCallback cb) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            if (json != null && !json.isEmpty()) {
                if (!hasNonEmptyMonths(json)) {
                    if (cb != null) cb.onDone(false, false, "لا توجد بيانات لحفظها بعد");
                    return;
                }
                saveSnapshot(app, json);
                recordLocalSnapshot(app, json, force);
            }
            if (excelB64 != null && !excelB64.isEmpty()) {
                saveExcelPending(app, excelB64);
            }

            if (!hasAnyTarget(app)) {
                if (cb != null) cb.onDone(false, false, "لم يتم ربط Google Drive بعد");
                return;
            }

            if (!force && !isAutoEnabled(app)) {
                prefs(app).edit().putBoolean(KEY_PENDING, true).apply();
                if (cb != null) cb.onDone(false, false, "النسخ التلقائي متوقف");
                return;
            }

            String data = (json != null && !json.isEmpty()) ? json : readSnapshot(app);
            if (!hasNonEmptyMonths(data)) {
                if (cb != null) cb.onDone(false, false, "لا توجد بيانات محفوظة للرفع");
                return;
            }

            String xls = (excelB64 != null && !excelB64.isEmpty()) ? excelB64 : (isExcelSyncEnabled(app) ? readExcelPending(app) : null);
            int hash = (data + "|" + (isExcelSyncEnabled(app) && xls != null ? xls.hashCode() : 0)).hashCode();
            if (!force && !isPending(app) && hash == prefs(app).getInt(KEY_LAST_HASH, 0)) {
                if (cb != null) cb.onDone(true, false, "");
                return;
            }

            doSyncBlocking(app, data, xls, hash, cb);
        });
    }

    public static void runPendingSyncAsync(Context ctx, SyncCallback cb) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            if (!hasAnyTarget(app) || !isAutoEnabled(app)) {
                if (cb != null) cb.onDone(true, false, "");
                return;
            }
            if (!isPending(app)) {
                if (cb != null) cb.onDone(true, false, "");
                return;
            }
            String data = readSnapshot(app);
            if (!hasNonEmptyMonths(data)) {
                prefs(app).edit().putBoolean(KEY_PENDING, false).apply();
                if (cb != null) cb.onDone(true, false, "");
                return;
            }
            String xls = isExcelSyncEnabled(app) ? readExcelPending(app) : null;
            int hash = (data + "|" + (xls != null ? xls.hashCode() : 0)).hashCode();
            doSyncBlocking(app, data, xls, hash, cb);
        });
    }

    private static void doSyncBlocking(Context app, String data, String excelB64, int hash, SyncCallback cb) {
        String scriptUrl = getScriptUrl(app);
        boolean useCloud = isValidScriptUrl(scriptUrl);
        String safUri = getSafUri(app);
        boolean useSaf = !safUri.isEmpty();

        boolean cloudOk = false;
        boolean safOk = false;
        boolean needRetry = false;
        StringBuilder errs = new StringBuilder();

        if (useCloud) {
            if (!isOnline(app)) {
                needRetry = true;
                errs.append("لا يوجد اتصال بالإنترنت — تم جدولة الرفع عند عودة النت");
            } else {
                String err = uploadToScript(app, scriptUrl, getScriptToken(app), data, excelB64);
                if (err == null) {
                    cloudOk = true;
                } else {
                    needRetry = true;
                    errs.append(err);
                }
            }
        }

        if (useSaf) {
            String err = writeSaf(app, Uri.parse(safUri), data);
            if (err == null) {
                safOk = true;
            } else {
                needRetry = true;
                if (errs.length() > 0) errs.append(" | ");
                errs.append(err);
            }
        }

        boolean allOk = (!useCloud || cloudOk) && (!useSaf || safOk) && (useCloud || useSaf);
        boolean anyOk = cloudOk || safOk;

        SharedPreferences.Editor ed = prefs(app).edit();
        if (allOk) {
            ed.putBoolean(KEY_PENDING, false);
            ed.putLong(KEY_LAST_OK_MS, System.currentTimeMillis());
            ed.putString(KEY_LAST_OK_MODE, (cloudOk && safOk) ? "both" : (cloudOk ? "cloud" : "saf"));
            ed.putString(KEY_LAST_ERR, "");
            ed.putInt(KEY_LAST_HASH, hash);
            ed.apply();
            cancelRetryJob(app);
            if (cb != null) cb.onDone(true, false, "");
        } else {
            ed.putBoolean(KEY_PENDING, true);
            if (anyOk) {
                ed.putLong(KEY_LAST_OK_MS, System.currentTimeMillis());
                ed.putString(KEY_LAST_OK_MODE, cloudOk ? "cloud" : "saf");
            }
            String errMsg = errs.toString();
            ed.putString(KEY_LAST_ERR, errMsg);
            ed.apply();
            if (needRetry) {
                scheduleRetryJob(app);
            }
            if (cb != null) cb.onDone(false, needRetry, errMsg);
        }
    }

    public static String writeSaf(Context ctx, Uri uri, String json) {
        try {
            byte[] bytes = json.getBytes("UTF-8");
            writeUriBytes(ctx.getContentResolver(), uri, bytes);
            return null;
        } catch (SecurityException se) {
            return "انتهت صلاحية ملف Drive — أعد ربط الملف";
        } catch (Exception e) {
            String msg = e.getMessage();
            return "تعذرت الكتابة في ملف Drive" + (msg != null && !msg.isEmpty() ? ": " + msg : "");
        }
    }

    public static void writeUriBytes(ContentResolver cr, Uri uri, byte[] bytes) throws IOException {
        String[] modes = new String[]{"rwt", "wt", "w"};
        IOException last = null;
        for (String mode : modes) {
            OutputStream os = null;
            try {
                os = cr.openOutputStream(uri, mode);
                if (os == null) continue;
                os.write(bytes);
                os.flush();
                os.close();
                return;
            } catch (IOException ioe) {
                last = ioe;
                if (os != null) {
                    try { os.close(); } catch (Exception ignored) {}
                }
            } catch (UnsupportedOperationException uoe) {
                last = new IOException(uoe.getMessage(), uoe);
                if (os != null) {
                    try { os.close(); } catch (Exception ignored) {}
                }
            }
        }
        if (last != null) throw last;
        throw new IOException("Could not open output stream");
    }

    public static void readSafAsync(Context ctx, DataCallback cb) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            String uriStr = getSafUri(app);
            if (uriStr.isEmpty()) {
                cb.onDone(false, "لا يوجد ملف Drive مربوط");
                return;
            }
            try (InputStream is = app.getContentResolver().openInputStream(Uri.parse(uriStr))) {
                if (is == null) {
                    cb.onDone(false, "تعذر فتح ملف Drive");
                    return;
                }
                cb.onDone(true, readStreamUtf8(is));
            } catch (Exception e) {
                cb.onDone(false, "تعذرت القراءة من ملف Drive: " + safeMsg(e));
            }
        });
    }

    public static void testScriptAsync(Context ctx, DataCallback cb) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            String url = getScriptUrl(app);
            if (!isValidScriptUrl(url)) {
                cb.onDone(false, "الرابط غير صحيح — يجب أن يبدأ بـ https://script.google.com/");
                return;
            }
            if (!isOnline(app)) {
                cb.onDone(false, "لا يوجد اتصال بالإنترنت");
                return;
            }
            try {
                String token = getScriptToken(app);
                String target = appendQuery(url, "action=ping&token=" + URLEncoder.encode(token, "UTF-8"));
                String resp = httpGetFollowingRedirects(target);
                JSONObject obj = new JSONObject(resp);
                if (obj.optBoolean("ok", false)) {
                    cb.onDone(true, "✓ الاتصال بـ Google Drive ناجح!");
                } else {
                    cb.onDone(false, mapScriptError(obj.optString("error", "فشل التحقق")));
                }
            } catch (Exception e) {
                cb.onDone(false, "تعذر الاتصال: " + safeMsg(e));
            }
        });
    }

    public static void downloadFromScriptAsync(Context ctx, DataCallback cb) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            String url = getScriptUrl(app);
            if (!isValidScriptUrl(url)) {
                cb.onDone(false, "لم يتم إدخال رابط Google Drive المباشر");
                return;
            }
            if (!isOnline(app)) {
                cb.onDone(false, "لا يوجد اتصال بالإنترنت");
                return;
            }
            try {
                String token = getScriptToken(app);
                String target = appendQuery(url, "action=load&filename=" + URLEncoder.encode(BACKUP_FILENAME, "UTF-8") + "&token=" + URLEncoder.encode(token, "UTF-8"));
                String resp = httpGetFollowingRedirects(target);
                JSONObject obj = new JSONObject(resp);
                if (!obj.optBoolean("ok", false)) {
                    cb.onDone(false, mapScriptError(obj.optString("error", "لا توجد نسخة على Drive")));
                    return;
                }
                String data = obj.optString("data", "");
                if (data.isEmpty()) {
                    cb.onDone(false, "النسخة الموجودة على Drive فارغة");
                    return;
                }
                cb.onDone(true, data);
            } catch (Exception e) {
                cb.onDone(false, "تعذر الاسترجاع من Drive: " + safeMsg(e));
            }
        });
    }

    private static String uploadToScript(Context app, String url, String token, String json, String excelB64) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("action", "save");
            payload.put("token", token == null ? "" : token);
            payload.put("filename", BACKUP_FILENAME);
            payload.put("daily", isDailyEnabled(app));
            payload.put("date", new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date()));
            payload.put("data", json);
            if (isExcelSyncEnabled(app) && excelB64 != null && !excelB64.isEmpty()) {
                payload.put("excelBase64", excelB64);
                payload.put("excelName", EXCEL_FILENAME);
            }

            String resp = httpPostJsonAppsScript(url, payload.toString());
            JSONObject obj = new JSONObject(resp);
            if (obj.optBoolean("ok", false)) {
                return null;
            }
            return mapScriptError(obj.optString("error", "رفض السكربت عملية الحفظ"));
        } catch (Exception e) {
            return "فشل الرفع إلى Drive: " + safeMsg(e);
        }
    }

    private static String mapScriptError(String err) {
        if (err == null) return "خطأ غير معروف";
        if (err.equals("unauthorized")) return "الرمز السري غير مطابق للسكربت";
        if (err.equals("not_found")) return "لا توجد نسخة احتياطية على Google Drive بعد";
        return err;
    }

    private static String appendQuery(String base, String q) {
        return base + (base.contains("?") ? "&" : "?") + q;
    }

    private static String httpPostJsonAppsScript(String urlStr, String jsonBody) throws IOException {
        byte[] body = jsonBody.getBytes("UTF-8");
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setRequestProperty("Accept", "application/json");
        conn.setFixedLengthStreamingMode(body.length);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(body);
            os.flush();
        }

        int code = conn.getResponseCode();
        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
            String loc = conn.getHeaderField("Location");
            conn.disconnect();
            if (loc == null || !loc.startsWith("https://")) {
                throw new IOException("تحويل غير صالح من Google Script");
            }
            return httpGetFollowingRedirects(loc);
        }

        try {
            if (code >= 200 && code < 300) {
                return readStreamUtf8(conn.getInputStream());
            }
            InputStream err = conn.getErrorStream();
            String msg = err != null ? readStreamUtf8(err) : "";
            throw new IOException("HTTP " + code + (msg.length() > 0 && msg.length() < 120 ? " " + msg : ""));
        } finally {
            conn.disconnect();
        }
    }

    private static String httpGetFollowingRedirects(String urlStr) throws IOException {
        String current = urlStr;
        for (int i = 0; i < MAX_REDIRECTS; i++) {
            if (!current.startsWith("https://")) {
                throw new IOException("يجب أن يكون الرابط HTTPS");
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json");

            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("تحويل بدون عنوان");
                }
                current = loc;
                continue;
            }
            try {
                if (code >= 200 && code < 300) {
                    return readStreamUtf8(conn.getInputStream());
                }
                throw new IOException("HTTP " + code);
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("عدد التحويلات كبير جداً");
    }

    public static void scheduleRetryJob(Context ctx) {
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            ComponentName cn = new ComponentName(ctx, BackupJobService.class);
            JobInfo info = new JobInfo.Builder(JOB_ID, cn)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(15000L)
                    .setBackoffCriteria(60000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .build();
            js.schedule(info);
        } catch (Exception ignored) {}
    }

    public static void cancelRetryJob(Context ctx) {
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) js.cancel(JOB_ID);
        } catch (Exception ignored) {}
    }

    public static String getStatusJson(Context ctx) {
        SharedPreferences p = prefs(ctx);
        JSONObject o = new JSONObject();
        try {
            String saf = p.getString(KEY_DRIVE_URI, "");
            String url = p.getString(KEY_SCRIPT_URL, "");
            long lastMs = p.getLong(KEY_LAST_OK_MS, 0);
            String lastFmt = "";
            if (lastMs > 0) {
                lastFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(lastMs));
            }
            o.put("safLinked", !saf.isEmpty());
            o.put("cloudLinked", isValidScriptUrl(url));
            o.put("scriptUrl", url);
            o.put("hasToken", !p.getString(KEY_SCRIPT_TOKEN, "").isEmpty());
            o.put("autoEnabled", p.getBoolean(KEY_AUTO, true));
            o.put("dailyCopy", p.getBoolean(KEY_DAILY, true));
            o.put("excelSync", p.getBoolean(KEY_EXCEL_SYNC, false));
            o.put("pending", p.getBoolean(KEY_PENDING, false));
            o.put("lastOk", lastFmt);
            o.put("lastOkMs", lastMs);
            o.put("lastMode", p.getString(KEY_LAST_OK_MODE, ""));
            o.put("lastError", p.getString(KEY_LAST_ERR, ""));
            o.put("online", isOnline(ctx));
        } catch (Exception ignored) {}
        return o.toString();
    }

    public static String readStreamUtf8(InputStream is) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toString("UTF-8");
    }

    private static String safeMsg(Exception e) {
        String m = e.getMessage();
        return (m == null || m.isEmpty()) ? e.getClass().getSimpleName() : m;
    }
}
