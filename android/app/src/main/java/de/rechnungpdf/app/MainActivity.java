package de.rechnungpdf.app;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.OutputStream;
import java.util.EnumSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import android.content.SharedPreferences;
import org.json.JSONObject;
import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPReply;
import org.apache.commons.net.ftp.FTPSClient;
import org.apache.commons.net.util.TrustManagerUtils;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;

public class MainActivity extends Activity {
    private static final int PICK = 1;
    private static final int CAM = 2;
    private Uri camUri;
    private WebView web;
    private ValueCallback<Uri[]> fileCb;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xFF1240E0);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                if (p.isCaptureEnabled()) {
                    try {
                        ContentValues cv = new ContentValues();
                        cv.put(MediaStore.Images.Media.DISPLAY_NAME, "Beleg_" + System.currentTimeMillis() + ".jpg");
                        cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                        cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Rechnung-PDF");
                        camUri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                        Intent c = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                        c.putExtra(MediaStore.EXTRA_OUTPUT, camUri);
                        c.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                        startActivityForResult(c, CAM);
                        return true;
                    } catch (Exception e) { camUri = null; }
                }
                ArrayList<String> types = new ArrayList<>();
                for (String t : p.getAcceptTypes()) {
                    t = t.trim();
                    if (t.equals(".pdf")) t = "application/pdf";
                    if (t.equals(".json")) t = "application/json";
                    if (t.contains("/")) types.add(t);
                }
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                if (!types.isEmpty()) i.putExtra(Intent.EXTRA_MIME_TYPES, types.toArray(new String[0]));
                if (p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try { startActivityForResult(Intent.createChooser(i, "Datei wählen"), PICK); }
                catch (Exception e) { fileCb = null; return false; }
                return true;
            }
        });
        if (state != null) web.restoreState(state);
        else web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onActivityResult(int req, int code, Intent data) {
        if (req == CAM && fileCb != null) {
            if (code == RESULT_OK && camUri != null) fileCb.onReceiveValue(new Uri[]{camUri});
            else { if (camUri != null) try { getContentResolver().delete(camUri, null, null); } catch (Exception ignored) { } fileCb.onReceiveValue(null); }
            fileCb = null; camUri = null; return;
        }
        if (req != PICK || fileCb == null) { super.onActivityResult(req, code, data); return; }
        Uri[] res = null;
        if (code == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                res = new Uri[n];
                for (int k = 0; k < n; k++) res[k] = data.getClipData().getItemAt(k).getUri();
            } else if (data.getData() != null) {
                res = new Uri[]{data.getData()};
            }
        }
        fileCb.onReceiveValue(res);
        fileCb = null;
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    private final ExecutorService io = Executors.newSingleThreadExecutor();

    interface ShareJob { void run(DiskShare share, String base) throws Exception; }
    interface FtpJob { void run(FTPSClient f, String base) throws Exception; }

    private boolean isFtps() { return "ftps".equals(nasPrefs().getString("mode", "smb")); }

    private void ftpMkdirs(FTPSClient f, String dir) throws Exception {
        String cur = "";
        for (String part : dir.split("/")) {
            if (part.isEmpty()) continue;
            cur = cur + "/" + part;
            if (!f.changeWorkingDirectory(cur)) f.makeDirectory(cur);
        }
    }

    private void ftps(FtpJob job) throws Exception {
        SharedPreferences p = nasPrefs();
        String host = p.getString("host", ""), user = p.getString("user", ""), pass = p.getString("pass", ""), dir = p.getString("dir", "");
        int port = 21;
        try { port = Integer.parseInt(p.getString("port", "21").trim()); } catch (Exception ignored) { }
        boolean insecure = p.getBoolean("insecure", false);
        if (host.isEmpty()) throw new Exception("FritzBox-Adresse fehlt");
        FTPSClient f = new FTPSClient("TLS", false);
        if (insecure) f.setTrustManager(TrustManagerUtils.getAcceptAllTrustManager());
        else f.setEndpointCheckingEnabled(true);
        f.setConnectTimeout(20000);
        f.setDefaultTimeout(30000);
        try {
            f.connect(host, port);
            if (!FTPReply.isPositiveCompletion(f.getReplyCode())) throw new Exception("Server antwortet nicht richtig");
            if (!f.login(user, pass)) throw new Exception("Anmeldung fehlgeschlagen (Benutzer/Passwort?)");
            f.execPBSZ(0);
            f.execPROT("P");
            f.enterLocalPassiveMode();
            f.setFileType(FTP.BINARY_FILE_TYPE);
            String base = dir.replace('\\', '/').replaceAll("^/+|/+$", "");
            if (!base.isEmpty()) ftpMkdirs(f, base);
            job.run(f, base);
        } catch (javax.net.ssl.SSLException e) {
            throw new Exception("Verschlüsselung fehlgeschlagen – evtl. „Zertifikat nicht prüfen“ einschalten (" + errText(e) + ")");
        } finally {
            try { f.logout(); } catch (Exception ignored) { }
            try { f.disconnect(); } catch (Exception ignored) { }
        }
    }

    private SharedPreferences nasPrefs() { return getSharedPreferences("nas", MODE_PRIVATE); }

    private void nasCallback(String id, boolean ok, String msg) {
        final String js = "window.__nasDone&&window.__nasDone(" + JSONObject.quote(id) + "," + ok + "," + JSONObject.quote(msg == null ? "" : msg) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    private static String errText(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    private void mkdirs(DiskShare sh, String dir) {
        String cur = "";
        for (String part : dir.split("\\\\")) {
            if (part.isEmpty()) continue;
            cur = cur.isEmpty() ? part : cur + "\\" + part;
            if (!sh.folderExists(cur)) sh.mkdir(cur);
        }
    }

    private void smb(ShareJob job) throws Exception {
        SharedPreferences p = nasPrefs();
        String host = p.getString("host", ""), shareName = p.getString("share", ""), user = p.getString("user", ""), pass = p.getString("pass", ""), dir = p.getString("dir", "");
        if (host.isEmpty() || shareName.isEmpty()) throw new Exception("NAS nicht eingerichtet");
        SmbConfig cfg = SmbConfig.builder().withTimeout(20, TimeUnit.SECONDS).withSoTimeout(30, TimeUnit.SECONDS).build();
        try (SMBClient client = new SMBClient(cfg); Connection c = client.connect(host)) {
            AuthenticationContext ac = user.isEmpty() ? AuthenticationContext.guest() : new AuthenticationContext(user, pass.toCharArray(), "");
            Session s = c.authenticate(ac);
            try (DiskShare sh = (DiskShare) s.connectShare(shareName)) {
                String base = dir.replace('/', '\\').replaceAll("^\\\\+|\\\\+$", "");
                if (!base.isEmpty()) mkdirs(sh, base);
                job.run(sh, base);
            }
        }
    }

    private Uri write(String name, String b64, String mime) throws Exception {
        byte[] d = Base64.decode(b64, Base64.DEFAULT);
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
        cv.put(MediaStore.Downloads.MIME_TYPE, mime);
        cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Rechnung-PDF");
        Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
        if (u == null) throw new Exception("kein Speicherplatz");
        try (OutputStream o = getContentResolver().openOutputStream(u)) { o.write(d); }
        return u;
    }

    class Bridge {
        @JavascriptInterface
        public String save(String name, String b64, String mime) {
            try {
                final Uri u = write(name, b64, mime);
                final String m = mime;
                runOnUiThread(() -> {
                    try {
                        Intent sh = new Intent(Intent.ACTION_SEND);
                        sh.setType(m);
                        sh.putExtra(Intent.EXTRA_STREAM, u);
                        sh.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(sh, "Öffnen oder teilen"));
                    } catch (Exception ignored) { }
                });
                return "ok";
            } catch (Exception e) {
                return String.valueOf(e.getMessage());
            }
        }

        @JavascriptInterface
        public String share(String name, String b64, String mime, String to, String subject, String text) {
            try {
                final Uri u = write(name, b64, mime);
                runOnUiThread(() -> {
                    try {
                        Intent sh = new Intent(Intent.ACTION_SEND);
                        sh.setType(mime);
                        sh.putExtra(Intent.EXTRA_STREAM, u);
                        if (to != null && !to.isEmpty()) sh.putExtra(Intent.EXTRA_EMAIL, new String[]{to});
                        sh.putExtra(Intent.EXTRA_SUBJECT, subject);
                        sh.putExtra(Intent.EXTRA_TEXT, text);
                        sh.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(sh, "Senden mit"));
                    } catch (Exception ignored) { }
                });
                return "ok";
            } catch (Exception e) {
                return String.valueOf(e.getMessage());
            }
        }

        @JavascriptInterface
        public String nasGet() {
            try {
                SharedPreferences p = nasPrefs();
                JSONObject o = new JSONObject();
                o.put("mode", p.getString("mode", "smb"));
                o.put("port", p.getString("port", ""));
                o.put("insecure", p.getBoolean("insecure", false));
                o.put("host", p.getString("host", ""));
                o.put("share", p.getString("share", ""));
                o.put("dir", p.getString("dir", ""));
                o.put("user", p.getString("user", ""));
                o.put("hasPass", !p.getString("pass", "").isEmpty());
                return o.toString();
            } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public void nasSet(String json) {
            try {
                JSONObject o = new JSONObject(json);
                SharedPreferences.Editor ed = nasPrefs().edit();
                ed.putString("mode", o.optString("mode", "smb"));
                ed.putString("port", o.optString("port", "").trim());
                ed.putBoolean("insecure", o.optBoolean("insecure", false));
                ed.putString("host", o.optString("host", "").trim());
                ed.putString("share", o.optString("share", "").trim());
                ed.putString("dir", o.optString("dir", "").trim());
                ed.putString("user", o.optString("user", "").trim());
                String pw = o.optString("pass", "");
                if (!pw.isEmpty()) ed.putString("pass", pw);
                ed.apply();
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void nasTest(String id) {
            io.execute(() -> {
                try {
                    if (isFtps()) ftps((f, base) -> { if (!base.isEmpty() && !f.changeWorkingDirectory("/" + base)) throw new Exception("Ordner nicht gefunden: " + base); });
                    else smb((sh, base) -> sh.list(base));
                    nasCallback(id, true, "");
                } catch (Exception e) { nasCallback(id, false, errText(e)); }
            });
        }

        @JavascriptInterface
        public void nasPut(String id, String path, String b64) {
            io.execute(() -> {
                try {
                    final byte[] data = Base64.decode(b64, Base64.DEFAULT);
                    if (isFtps()) {
                        ftps((f, base) -> {
                            String full = (base.isEmpty() ? "" : "/" + base) + "/" + path;
                            int cut = full.lastIndexOf('/');
                            if (cut > 0) ftpMkdirs(f, full.substring(0, cut));
                            try (InputStream in = new ByteArrayInputStream(data)) {
                                if (!f.storeFile(full, in)) throw new Exception("Hochladen fehlgeschlagen: " + f.getReplyString().trim());
                            }
                        });
                        nasCallback(id, true, "");
                        return;
                    }
                    smb((sh, base) -> {
                        String rel = path.replace('/', '\\');
                        String full = base.isEmpty() ? rel : base + "\\" + rel;
                        int cut = full.lastIndexOf('\\');
                        if (cut > 0) mkdirs(sh, full.substring(0, cut));
                        com.hierynomus.smbj.share.File f = sh.openFile(full, EnumSet.of(AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OVERWRITE_IF, null);
                        try (OutputStream os = f.getOutputStream()) { os.write(data); } finally { f.close(); }
                    });
                    nasCallback(id, true, "");
                } catch (Exception e) { nasCallback(id, false, errText(e)); }
            });
        }

        @JavascriptInterface
        public boolean canBio() {
            try {
                BiometricManager bm = getSystemService(BiometricManager.class);
                return bm != null && bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS;
            } catch (Exception e) { return false; }
        }

        @JavascriptInterface
        public void bio() {
            runOnUiThread(() -> {
                try {
                    BiometricPrompt bp = new BiometricPrompt.Builder(MainActivity.this)
                        .setTitle("Rechnung & PDF entsperren")
                        .setSubtitle("Fingerabdruck auflegen")
                        .setNegativeButton("Mit PIN", getMainExecutor(), (d, w) -> { })
                        .build();
                    bp.authenticate(new CancellationSignal(), getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                            web.evaluateJavascript("window.__bioOk&&window.__bioOk()", null);
                        }
                    });
                } catch (Exception ignored) { }
            });
        }
    }
}
