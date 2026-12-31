package com.mustafa.sijil;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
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

public class MainActivity extends Activity {
    private static final int REQ_SAVE_JSON = 1;
    private static final int REQ_OPEN_JSON = 2;
    private static final int REQ_SAVE_EXCEL = 3;
    private static final int REQ_LINK_DRIVE = 4;

    private WebView web;
    private String pending;
    private byte[] pendingExcel;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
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
        if (web != null) {
            eval("if(window.onAppResume)window.onAppResume()");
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
        if (web != null) {
            eval("if(window.flushDrive)window.flushDrive()");
        }
        super.onPause();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web != null) {
            web.evaluateJavascript("(function(){return !!(window.closeDriveModal && window.closeDriveModal());})()", val -> {
                if (!"true".equals(val)) {
                    MainActivity.super.onBackPressed();
                }
            });
        } else {
            super.onBackPressed();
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
            DriveBackupManager.queueAndSyncAsync(MainActivity.this, data, false, (ok, needsRetry, msg) -> {
                String status = DriveBackupManager.getStatusJson(MainActivity.this);
                eval("if(window.driveDone)window.driveDone(" + ok + "," + JSONObject.quote(status) + ")");
            });
        }

        @JavascriptInterface
        public void driveSyncNow(final String data) {
            DriveBackupManager.queueAndSyncAsync(MainActivity.this, data, true, (ok, needsRetry, msg) -> {
                String status = DriveBackupManager.getStatusJson(MainActivity.this);
                eval("if(window.driveSyncDone)window.driveSyncDone(" + ok + "," + JSONObject.quote(msg) + "," + JSONObject.quote(status) + ")");
            });
        }

        @JavascriptInterface
        public String driveConfig(String url, String token, boolean autoEnabled, boolean dailyCopy) {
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
        public void copyText(final String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("sijil-script", text));
                    Toast.makeText(MainActivity.this, "✓ تم نسخ الكود", Toast.LENGTH_SHORT).show();
                }
            });
        }
    }
}
