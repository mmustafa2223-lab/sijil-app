package com.mustafa.sijil;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.print.PrintAttributes;
import android.print.PrintManager;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.InputStream;
import java.security.MessageDigest;
import java.security.SecureRandom;

public class MainActivity extends Activity {
    private static final int REQ_SAVE_JSON = 1;
    private static final int REQ_OPEN_JSON = 2;
    private static final int REQ_SAVE_EXCEL = 3;
    private static final int REQ_LINK_DRIVE = 4;

    private static final String LOCK_PREFS = "sijil_lock_prefs";
    private static final String LOCK_HASH = "pin_hash";
    private static final String LOCK_SALT = "pin_salt";
    private static final String LOCK_BIO = "bio_enabled";
    private static final long AUTO_LOCK_IDLE_MS = 60_000L;

    private WebView web;
    private String pending;
    private byte[] pendingExcel;
    private long pausedAtMs = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(Color.parseColor("#14532d"));
        }
        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean relock = false;
        if (pausedAtMs > 0 && isPinEnabled() && (System.currentTimeMillis() - pausedAtMs) > AUTO_LOCK_IDLE_MS) {
            relock = true;
        }
        pausedAtMs = 0L;
        if (web != null) {
            eval("if(window.onAppResume)window.onAppResume(" + relock + ")");
        }
        if (DriveBackupManager.isPending(this) && DriveBackupManager.isAutoEnabled(this) && DriveBackupManager.hasAnyTarget(this)) {
            DriveBackupManager.runPendingSyncAsync(this, (ok, needsRetry, msg) -> {
                if (web != null) {
                    eval("if(window.driveStatusChanged)window.driveStatusChanged(" + JSONObject.quote(DriveBackupManager.getStatusJson(this)) + ")");
                }
            });
        }
    }

    @Override
    protected void onPause() {
        pausedAtMs = System.currentTimeMillis();
        if (web != null) {
            eval("if(window.flushDrive)window.flushDrive()");
        }
        super.onPause();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web != null) {
            web.evaluateJavascript("(function(){return !!(window.closeAnyModal && window.closeAnyModal());})()", val -> {
                if (!"true".equals(val)) {
                    MainActivity.super.onBackPressed();
                }
            });
        } else {
            super.onBackPressed();
        }
    }

    private SharedPreferences lockPrefs() {
        return getSharedPreferences(LOCK_PREFS, MODE_PRIVATE);
    }

    private boolean isPinEnabled() {
        String h = lockPrefs().getString(LOCK_HASH, "");
        return h != null && !h.isEmpty();
    }

    private boolean isBioAvailable() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                BiometricManager bm = getSystemService(BiometricManager.class);
                if (bm == null) return false;
                return bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.BIOMETRIC_WEAK)
                        == BiometricManager.BIOMETRIC_SUCCESS;
            } else if (Build.VERSION.SDK_INT >= 29) {
                BiometricManager bm = getSystemService(BiometricManager.class);
                return bm != null && bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS;
            } else if (Build.VERSION.SDK_INT >= 28) {
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static String hashPin(String saltB64, String pin) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update((saltB64 + ":" + pin).getBytes("UTF-8"));
        return Base64.encodeToString(md.digest(), Base64.NO_WRAP);
    }

    private boolean checkPin(String pin) {
        if (pin == null) return false;
        SharedPreferences p = lockPrefs();
        String savedHash = p.getString(LOCK_HASH, "");
        String salt = p.getString(LOCK_SALT, "");
        if (savedHash.isEmpty() || salt.isEmpty()) return false;
        try {
            String got = hashPin(salt, pin.trim());
            return MessageDigest.isEqual(savedHash.getBytes("UTF-8"), got.getBytes("UTF-8"));
        } catch (Exception e) {
            return false;
        }
    }

    private void eval(final String js) {
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript(js, null);
            }
        });
    }

    private void createDoc(String mime, String name, int reqCode, boolean persistable) {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(mime);
        i.putExtra(Intent.EXTRA_TITLE, name);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (persistable) {
            i.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        }
        startActivityForResult(i, reqCode);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (res != RESULT_OK || data == null || data.getData() == null) {
            if (req == REQ_SAVE_JSON && res != RESULT_OK) {
                Toast.makeText(this, "لم تُحفظ النسخة، أعد المحاولة", Toast.LENGTH_LONG).show();
            }
            return;
        }
        Uri uri = data.getData();
        try {
            if (req == REQ_SAVE_EXCEL && pendingExcel != null) {
                DriveBackupManager.writeUriBytes(getContentResolver(), uri, pendingExcel);
                pendingExcel = null;
                eval("if(window.excelSaved)window.excelSaved()");
            } else if (req == REQ_LINK_DRIVE) {
                boolean persisted = true;
                try {
                    getContentResolver().takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    );
                } catch (SecurityException se) {
                    persisted = false;
                }
                DriveBackupManager.setSafUri(this, uri.toString());
                if (!persisted) {
                    Toast.makeText(this, "تم ربط الملف لكن النظام لم يسمح بتثبيت الصلاحية بشكل دائم", Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "✓ تم ربط ملف Google Drive بنجاح", Toast.LENGTH_SHORT).show();
                }
                eval("if(window.driveLinkedNow)window.driveLinkedNow(" + JSONObject.quote(DriveBackupManager.getStatusJson(this)) + ")");
            } else if (req == REQ_SAVE_JSON && pending != null) {
                DriveBackupManager.writeUriBytes(getContentResolver(), uri, pending.getBytes("UTF-8"));
                pending = null;
                eval("if(window.backedUp)window.backedUp()");
                Toast.makeText(this, "تم حفظ النسخة الاحتياطية", Toast.LENGTH_LONG).show();
            } else if (req == REQ_OPEN_JSON) {
                try (InputStream is = getContentResolver().openInputStream(uri)) {
                    if (is == null) throw new Exception("تعذر فتح الملف");
                    String text = DriveBackupManager.readStreamUtf8(is);
                    eval("if(window.restore)window.restore(" + JSONObject.quote(text) + ")");
                }
            }
        } catch (Exception e) {
            Toast.makeText(this, "تعذرت العملية: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    public class Bridge {
        @JavascriptInterface
        public void save(final String name, final String data) {
            runOnUiThread(() -> {
                pending = data;
                createDoc("application/json", name, REQ_SAVE_JSON, false);
            });
        }

        @JavascriptInterface
        public void open() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(i, REQ_OPEN_JSON);
            });
        }

        @JavascriptInterface
        public void print(final String title) {
            runOnUiThread(() -> {
                PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                if (pm != null && web != null) {
                    pm.print(
                            title,
                            web.createPrintDocumentAdapter(title),
                            new PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build()
                    );
                }
            });
        }

        @JavascriptInterface
        public void shareText(final String title, final String text) {
            runOnUiThread(() -> {
                try {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_SUBJECT, title == null ? "سجل الشغل" : title);
                    send.putExtra(Intent.EXTRA_TEXT, text == null ? "" : text);
                    startActivity(Intent.createChooser(send, "مشاركة التقرير"));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "تعذرت المشاركة: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void setStatusBarColor(final String hex) {
            runOnUiThread(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= 21) {
                        getWindow().setStatusBarColor(Color.parseColor(hex));
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void saveExcel(final String name, final String base64) {
            runOnUiThread(() -> {
                pendingExcel = Base64.decode(base64, Base64.DEFAULT);
                createDoc("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", name, REQ_SAVE_EXCEL, false);
            });
        }

        @JavascriptInterface
        public void driveLink(final String name) {
            runOnUiThread(() -> createDoc("application/json", name, REQ_LINK_DRIVE, true));
        }

        @JavascriptInterface
        public boolean driveLinked() {
            return DriveBackupManager.hasAnyTarget(MainActivity.this);
        }

        @JavascriptInterface
        public String driveStatus() {
            return DriveBackupManager.getStatusJson(MainActivity.this);
        }

        @JavascriptInterface
        public void driveWrite(final String data) {
            queueBackup(data);
        }

        @JavascriptInterface
        public void queueBackup(final String data) {
            queueBackupWithExcel(data, null);
        }

        @JavascriptInterface
        public void queueBackupWithExcel(final String data, final String excelB64) {
            DriveBackupManager.queueAndSyncAsync(MainActivity.this, data, excelB64, false, (ok, needsRetry, msg) -> {
                String status = DriveBackupManager.getStatusJson(MainActivity.this);
                eval("if(window.driveDone)window.driveDone(" + ok + "," + JSONObject.quote(status) + ")");
            });
        }

        @JavascriptInterface
        public void driveSyncNow(final String data) {
            driveSyncNowWithExcel(data, null);
        }

        @JavascriptInterface
        public void driveSyncNowWithExcel(final String data, final String excelB64) {
            DriveBackupManager.queueAndSyncAsync(MainActivity.this, data, excelB64, true, (ok, needsRetry, msg) -> {
                String status = DriveBackupManager.getStatusJson(MainActivity.this);
                eval("if(window.driveSyncDone)window.driveSyncDone(" + ok + "," + JSONObject.quote(msg) + "," + JSONObject.quote(status) + ")");
            });
        }

        @JavascriptInterface
        public String driveConfig(String url, String token, boolean autoEnabled, boolean dailyCopy, boolean excelSync) {
            String trimmed = url == null ? "" : url.trim();
            if (!trimmed.isEmpty() && !DriveBackupManager.isValidScriptUrl(trimmed)) {
                return "{\"ok\":false,\"error\":\"الرابط يجب أن يبدأ بـ https://script.google.com/\"}";
            }
            SharedPreferences.Editor ed = DriveBackupManager.prefs(MainActivity.this).edit();
            ed.putString(DriveBackupManager.KEY_SCRIPT_URL, trimmed);
            if (token != null) {
                ed.putString(DriveBackupManager.KEY_SCRIPT_TOKEN, token.trim());
            }
            ed.putBoolean(DriveBackupManager.KEY_AUTO, autoEnabled);
            ed.putBoolean(DriveBackupManager.KEY_DAILY, dailyCopy);
            ed.putBoolean(DriveBackupManager.KEY_EXCEL_SYNC, excelSync);
            ed.putInt(DriveBackupManager.KEY_LAST_HASH, 0);
            ed.apply();
            return "{\"ok\":true,\"status\":" + DriveBackupManager.getStatusJson(MainActivity.this) + "}";
        }

        @JavascriptInterface
        public void driveTestScript() {
            DriveBackupManager.testScriptAsync(MainActivity.this, (ok, msg) ->
                    eval("if(window.driveTestDone)window.driveTestDone(" + ok + "," + JSONObject.quote(msg) + ")")
            );
        }

        @JavascriptInterface
        public void driveCheckRemote() {
            DriveBackupManager.downloadFromScriptAsync(MainActivity.this, (ok, dataOrErr) ->
                    eval("if(window.remoteBackupFound)window.remoteBackupFound(" + ok + "," + JSONObject.quote(dataOrErr) + ")")
            );
        }

        @JavascriptInterface
        public void driveReadSaf() {
            DriveBackupManager.readSafAsync(MainActivity.this, (ok, dataOrErr) ->
                    eval("if(window.restoreFromCloud)window.restoreFromCloud(" + ok + "," + JSONObject.quote(dataOrErr) + ")")
            );
        }

        @JavascriptInterface
        public void driveReadCloud() {
            DriveBackupManager.downloadFromScriptAsync(MainActivity.this, (ok, dataOrErr) ->
                    eval("if(window.restoreFromCloud)window.restoreFromCloud(" + ok + "," + JSONObject.quote(dataOrErr) + ")")
            );
        }

        @JavascriptInterface
        public void driveUnlinkSaf() {
            DriveBackupManager.setSafUri(MainActivity.this, "");
            eval("if(window.driveStatusChanged)window.driveStatusChanged(" + JSONObject.quote(DriveBackupManager.getStatusJson(MainActivity.this)) + ")");
        }

        @JavascriptInterface
        public void driveClearScript() {
            DriveBackupManager.prefs(MainActivity.this).edit()
                    .remove(DriveBackupManager.KEY_SCRIPT_URL)
                    .remove(DriveBackupManager.KEY_SCRIPT_TOKEN)
                    .putInt(DriveBackupManager.KEY_LAST_HASH, 0)
                    .apply();
            eval("if(window.driveStatusChanged)window.driveStatusChanged(" + JSONObject.quote(DriveBackupManager.getStatusJson(MainActivity.this)) + ")");
        }

        @JavascriptInterface
        public String listSnapshots() {
            return DriveBackupManager.listLocalSnapshotsJson(MainActivity.this);
        }

        @JavascriptInterface
        public void restoreSnapshot(final String id) {
            DriveBackupManager.readLocalSnapshotAsync(MainActivity.this, id, (ok, dataOrErr) ->
                    eval("if(window.restoreFromCloud)window.restoreFromCloud(" + ok + "," + JSONObject.quote(dataOrErr) + ")")
            );
        }

        @JavascriptInterface
        public void copyText(final String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("sijil-script", text));
                    Toast.makeText(MainActivity.this, "✓ تم النسخ", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public String lockStatus() {
            JSONObject o = new JSONObject();
            try {
                o.put("enabled", isPinEnabled());
                o.put("bioAvailable", isBioAvailable());
                o.put("bioEnabled", lockPrefs().getBoolean(LOCK_BIO, true));
            } catch (Exception ignored) {}
            return o.toString();
        }

        @JavascriptInterface
        public boolean setPin(String pin, boolean bioEnabled) {
            if (pin == null) return false;
            String p = pin.trim();
            if (p.length() < 4 || p.length() > 6 || !p.matches("[0-9]+")) return false;
            try {
                byte[] salt = new byte[16];
                new SecureRandom().nextBytes(salt);
                String saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP);
                String hash = hashPin(saltB64, p);
                lockPrefs().edit()
                        .putString(LOCK_SALT, saltB64)
                        .putString(LOCK_HASH, hash)
                        .putBoolean(LOCK_BIO, bioEnabled)
                        .apply();
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean verifyPin(String pin) {
            return checkPin(pin);
        }

        @JavascriptInterface
        public boolean disablePin(String currentPin) {
            if (!checkPin(currentPin)) return false;
            lockPrefs().edit().remove(LOCK_SALT).remove(LOCK_HASH).apply();
            return true;
        }

        @JavascriptInterface
        public void setBioEnabled(boolean enabled) {
            lockPrefs().edit().putBoolean(LOCK_BIO, enabled).apply();
        }

        @JavascriptInterface
        public void promptBiometric() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT < 28 || !isBioAvailable()) {
                    eval("if(window.onBiometricResult)window.onBiometricResult(false,'البصمة غير متوفرة على هذا الجهاز')");
                    return;
                }
                try {
                    BiometricPrompt bp = new BiometricPrompt.Builder(MainActivity.this)
                            .setTitle("فتح سجل الشغل")
                            .setSubtitle("استخدم البصمة للدخول")
                            .setNegativeButton("استخدام الرمز", getMainExecutor(), (d, w) ->
                                    eval("if(window.onBiometricResult)window.onBiometricResult(false,'')"))
                            .build();
                    bp.authenticate(new CancellationSignal(), getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                            eval("if(window.onBiometricResult)window.onBiometricResult(true,'')");
                        }

                        @Override
                        public void onAuthenticationError(int errorCode, CharSequence errString) {
                            eval("if(window.onBiometricResult)window.onBiometricResult(false," + JSONObject.quote(String.valueOf(errString)) + ")");
                        }
                    });
                } catch (Exception e) {
                    eval("if(window.onBiometricResult)window.onBiometricResult(false,'تعذر تشغيل البصمة')");
                }
            });
        }
    }
}
