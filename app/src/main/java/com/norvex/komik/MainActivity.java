package com.norvex.komik;

import android.Manifest;
import android.app.DownloadManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Environment;
import android.app.Dialog;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.DownloadListener;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 2 wadah: headerBox (toggle) + mainBox (webContainer/galleryList).
 * Toggle Gallery<->Browser kembali ke titik terakhir (web stack pause/resume,
 * gallery scroll + dir dipertahankan). Back silent: mundur per-step, mentok = diam.
 */
public class MainActivity extends AppCompatActivity {

    private static final String START_URL = "https://nhentai.net/";
    private static final String COMIC_SUBDIR = "N_Comic";

    private Button toggleBtn;
    private FrameLayout webContainer;
    private ListView galleryList;
    private ProgressBar progressBar;

    // Browser stack (parity AIA: multi webview id, current/previous/first)
    private final List<WebView> webStack = new ArrayList<>();
    private int currentWebIdx = -1;

    // Gallery stack (parity: mundur sampai mentok, home = diam)
    private final List<File> galleryDirStack = new ArrayList<>();
    private int galleryScroll = 0;
    private boolean inGallery = false;
    private int galleryGen = 0; // versi muat gallery: post basi dibuang
    private volatile boolean drawersCache = false; // hitung di BG, bukan UI thread

    // Logika dasar UI/UX: keyboard -> pop-up -> stack (semua silent)
    private FrameLayout fullscreenContainer;
    private View customView;
    private WebChromeClient.CustomViewCallback customCallback;
    private final java.util.Deque<Dialog> popupStack = new java.util.ArrayDeque<>();
    private View activityRoot;
    private boolean keyboardVisible = false;
    private BroadcastReceiver downloadReceiver;

    // Mesin AdBlock tepat: 4 ember + whitelist-dulu + $options dihormati
    private final AdBlockEngine adBlock = new AdBlockEngine();
    // Host halaman terakhir (diisi di UI thread) agar $domain/third-party di intercept tepat.
    private volatile String lastPageHost = "";
    private static final java.util.Set<String> IMAGE_EXT = new java.util.HashSet<>(java.util.Arrays.asList(
            "jpg", "jpeg", "png", "webp", "gif", "bmp"
    ));
    private static final String TRUSTED_ROOT = "nhentai.net";
    private String pendingBlobMime = "";
    private String pendingBlobDisposition = null;

    private static String JSONObject_quote(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder();
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') sb.append('\\').append('"');
            else if (c == '\\') sb.append('\\').append('\\');
            else if (c == '\n') sb.append('\\').append('n');
            else if (c == '\r') sb.append('\\').append('r');
            else if (c == '\t') sb.append('\\').append('t');
            else if (c < 32) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        sb.append('"');
        return sb.toString();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        toggleBtn = findViewById(R.id.toggleBtn);
        webContainer = findViewById(R.id.webContainer);
        galleryList = findViewById(R.id.galleryList);
        progressBar = findViewById(R.id.progressBar);
        fullscreenContainer = findViewById(R.id.fullscreenContainer);
        activityRoot = findViewById(android.R.id.content);
        activityRoot.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                Rect r = new Rect();
                activityRoot.getWindowVisibleDisplayFrame(r);
                int screenH = activityRoot.getRootView().getHeight();
                int keypad = screenH - r.bottom;
                keyboardVisible = keypad > screenH * 0.15;
            }
        });

        ensureComicDir();
        adBlock.addDefaults();
        try { loadCustomLists(); } catch (Exception ignored1) {}
        try {
            AdBlockUpdater.refreshInBackground(getApplicationContext(), adBlock, null);
        } catch (Exception ignored2) {}
        galleryDirStack.add(comicDir());

        makeWebView(START_URL);
        refreshGalleryButton();

        toggleBtn.setOnClickListener(v -> {
            if (!inGallery) showGallery();
            else showBrowser();
        });
        toggleBtn.setOnLongClickListener(v -> {
            try { showDownloadsSheet(); } catch (Exception ignored3) {}
            return true;
        });
        galleryList.setOnItemClickListener((p, view, pos, id) -> {
            Object o = p.getItemAtPosition(pos);
            if (o == null) return;
            File cur = galleryDirStack.get(galleryDirStack.size() - 1);
            File next = new File(cur, String.valueOf(o));
            if (!next.isDirectory()) return; // file diabaikan, laci = folder
            File[] subDrawers = next.listFiles(File::isDirectory);
            int nSub = 0;
            if (subDrawers != null) {
                for (File f : subDrawers) if (!f.getName().startsWith(".")) nSub++;
            }
            if (nSub > 0) {
                galleryScroll = 0;
                galleryDirStack.add(next);
                loadGallery();
            } else {
                List<File> imgs = listImages(next);
                if (!imgs.isEmpty()) {
                    openImageSlider(next.getName(), next, imgs);
                } else {
                    galleryDirStack.add(next);
                    loadGallery();
                }
            }
        });
        galleryList.setOnItemLongClickListener((p, view, pos, id) -> {
            Object o = p.getItemAtPosition(pos);
            if (o == null) return true;
            File cur = galleryDirStack.get(galleryDirStack.size() - 1);
            File target = new File(cur, String.valueOf(o));
            if (!target.isDirectory()) return true;
            showDrawerManage(target);
            return true;
        });

        ensureStorageAccess();
        downloadReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                try {
                    long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L);
                    if (id < 0) return;
                    boolean ours = DownloadCenter.onDownloadComplete(MainActivity.this, id);
                    if (ours) {
                        // laci berubah: segarkan tombol + gallery bila sedang di gallery
                        refreshGalleryButton();
                        if (inGallery) loadGallery();
                    }
                } catch (Exception ignored4) {}
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(downloadReceiver,
                        new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                        Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(downloadReceiver,
                        new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE));
            }
        } catch (Exception ignored5) {}
    }

    private File comicDir() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), COMIC_SUBDIR);
    }

    private void ensureComicDir() {
        try {
            File d = comicDir();
            if (!d.exists()) d.mkdirs();
            File nomedia = new File(d, ".nomedia");
            if (!nomedia.exists()) nomedia.createNewFile();
        } catch (Exception ignored6) {}
    }

    // ---- Browser stack ----

    private WebView currentWebView() {
        if (currentWebIdx < 0 || currentWebIdx >= webStack.size()) return null;
        return webStack.get(currentWebIdx);
    }

    private static final int MAX_WEBVIEWS = 4; // batas stack: tiap WebView makan puluhan MB RAM

    private void evictOldWebViews() {
        try {
            while (webStack.size() >= MAX_WEBVIEWS) {
                int drop = -1;
                for (int i = 0; i < webStack.size(); i++) {
                    if (i != currentWebIdx) { drop = i; break; }
                }
                if (drop < 0) break;
                WebView gone = webStack.remove(drop);
                try { webContainer.removeView(gone); } catch (Exception ignoredEv1) {}
                try { gone.destroy(); } catch (Exception ignoredEv2) {}
                if (drop < currentWebIdx) currentWebIdx--;
            }
        } catch (Exception ignoredEv3) {}
    }

    private void makeWebView(String url) {
        evictOldWebViews();
        WebView prev = currentWebView();
        if (prev != null) {
            prev.onPause();
            prev.setVisibility(View.GONE);
        }
        WebView wv = createWebView();
        webStack.add(wv);
        currentWebIdx = webStack.size() - 1;
        webContainer.addView(wv,
                new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        wv.setVisibility(View.VISIBLE);
        wv.loadUrl(url);
    }

    private WebView createWebView() {
        WebView webView = new WebView(this);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        CookieManager.getInstance().setAcceptCookie(true);
        // Samakan UA dengan Chrome mobile: satu-satunya sidik beda aplikasi vs browser
        // adalah token "Version/4.0" — sebagian pelindung bot memperlakukan WebView beda.
        try {
            String ua0 = s.getUserAgentString();
            if (ua0 != null && ua0.contains("Version/4.0")) {
                s.setUserAgentString(ua0.replace("Version/4.0 ", ""));
            }
        } catch (Exception ignoredUA) {}

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String u = request.getUrl().toString();
                boolean mainFrame = true;
                try { mainFrame = request.isForMainFrame(); } catch (Exception ignored7) {}
                // Navigasi utama ke host tepercaya JANGAN PERNAH diblokir diam-diam (false-positive = tap mati).
                if (mainFrame && isTrustedUrl(u)) return false;
                if (isBlocked(u, pageHostOf(view))) {
                    // Dulu diam total: tombol (mis. konfirmasi gate umur) terasa mati.
                    // Kini beri tahu singkat agar jelas diblokir AdBlock, bukan rusak.
                    if (mainFrame) {
                        try {
                            android.widget.Toast.makeText(MainActivity.this,
                                    "Diblokir AdBlock", android.widget.Toast.LENGTH_SHORT).show();
                        } catch (Exception ignoredBT) {}
                    }
                    return true; // blockedTap: tetap di url sekarang
                }
                if (mainFrame && !isTrustedUrl(u)) {
                    // asing + lolos pencegat -> anggap iklan: dialog bawah, stay dulu
                    final WebView fv = view;
                    final String fu = u;
                    showUnknownUrlSheet(fu, pageHostOf(view), () -> {
                        try { fv.loadUrl(fu); } catch (Exception ignored8) {}
                    });
                    return true;
                }
                // window.open / target=_blank -> webview baru (masuk stack)
                if (request.hasGesture() && request.isForMainFrame()) {
                    // biarkan WebView handle navigasi normal; hanya new-window via onCreateWindow tidak dipakai v1
                }
                return false;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                try {
                    String u = request.getUrl().toString();
                    // data:/blob:/about:/file: jangan disentuh samasekali
                    // (regex di string base64 raksasa = hang).
                    if (u == null || !u.regionMatches(true, 0, "http", 0, 4)) {
                        try { return super.shouldInterceptRequest(view, request); }
                        catch (Exception ignoredS0) { return null; }
                    }
                    // Dokumen utama JANGAN PERNAH diblokir di sini: respons kosong = halaman putih.
                    // Navigasi utama ditangani shouldOverrideUrlLoading (boleh/tolak + dialog).
                    boolean mainFrame = false;
                    try { mainFrame = request.isForMainFrame(); } catch (Exception ignoredMF) {}
                    if (mainFrame) {
                        try { return super.shouldInterceptRequest(view, request); }
                        catch (Exception ignoredMF2) { return null; }
                    }
                    // Cek dengan host halaman asli (first-party tepat, $domain/third-party tidak false-positive).
                    // Tidak boleh meledak: gagal = lolos (halaman tetap jalan).
                    if (u != null && adBlock.isBlocked(u, lastPageHost)) {
                        return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                    }
                } catch (Exception ignoredS) {}
                try {
                    return super.shouldInterceptRequest(view, request);
                } catch (Exception ignoredS2) {
                    return null;
                }
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                try { lastPageHost = AdBlockEngine.hostOfUrl(url); } catch (Exception ignoredPh1) {}
                try {
                    if (view == currentWebView() && !inGallery) {
                        progressBar.setVisibility(View.VISIBLE);
                    }
                } catch (Exception ignored9) {}
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                try {
                    if (view == currentWebView() && !inGallery) {
                        progressBar.setVisibility(View.GONE);
                    }
                } catch (Exception ignored10) {}
                injectCosmetic(view);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                // Gagal muat dokumen utama (mis. offline/DNS): jangan diam putih — beri tahu + matikan progres.
                try {
                    boolean mainFrame = false;
                    try { mainFrame = request.isForMainFrame(); } catch (Exception ignoredE0) {}
                    if (mainFrame && view == currentWebView() && !inGallery) {
                        progressBar.setVisibility(View.GONE);
                        String desc = "";
                        try { desc = String.valueOf(error.getDescription()); } catch (Exception ignoredE1) {}
                        android.widget.Toast.makeText(MainActivity.this, "Gagal muat: " + desc, android.widget.Toast.LENGTH_SHORT).show();
                    }
                } catch (Exception ignoredE2) {}
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse errorResponse) {
                try {
                    boolean mainFrame = false;
                    try { mainFrame = request.isForMainFrame(); } catch (Exception ignoredH0) {}
                    if (mainFrame && view == currentWebView() && !inGallery) {
                        progressBar.setVisibility(View.GONE);
                        // Error HTTP (500 dsb) = server SITUS yang rusak, bukan aplikasi.
                        // Beri tahu singkat agar user tak mengira aplikasi/tombol rusak — jangan diam.
                        int sc = 0;
                        try { sc = errorResponse.getStatusCode(); } catch (Exception ignoredH2) {}
                        try {
                            android.widget.Toast.makeText(MainActivity.this,
                                    sc > 0 ? "Server situs error (" + sc + ")" : "Server situs error",
                                    android.widget.Toast.LENGTH_SHORT).show();
                        } catch (Exception ignoredH3) {}
                        // Halaman error situs hanya punya tombol situs — bila server tetap error,
                        // tap itu balik ke situ lagi = "nyangkut". Sediakan jalan keluar level
                        // aplikasi: muat ulang / buka di browser luar.
                        try {
                            final WebView fv2 = view;
                            String furl0 = "";
                            try { furl0 = view.getUrl(); } catch (Exception ignoredH4) {}
                            final String ffurl = furl0 == null ? "" : furl0;
                            final int fsc = sc;
                            android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(MainActivity.this)
                                    .setTitle("Halaman gagal dimuat" + (fsc > 0 ? " (" + fsc + ")" : ""))
                                    .setMessage((ffurl.isEmpty() ? "" : ffurl + "\n\n")
                                            + "Server situs mengembalikan error. Ini dari situsnya, bukan aplikasi. Muat ulang atau buka di browser luar.")
                                    .setPositiveButton("Muat ulang", (di, w) -> {
                                        try { fv2.reload(); } catch (Exception ignoredH5) {}
                                    })
                                    .setNeutralButton("Browser luar", (di, w) -> {
                                        try {
                                            android.content.Intent it = new android.content.Intent(
                                                    android.content.Intent.ACTION_VIEW,
                                                    android.net.Uri.parse(ffurl));
                                            startActivity(it);
                                        } catch (Exception ignoredH6) {}
                                    })
                                    .setNegativeButton("Tutup", null)
                                    .create();
                            showSheet(dlg);
                        } catch (Exception ignoredH7) {}
                    }
                } catch (Exception ignoredH1) {}
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                // Renderer mati (RAM habis dsb) = halaman jadi BLANK permanen tanpa pesan,
                // Gallery (native) tetap jalan sehingga user baru sadar saat balik ke web.
                // Jangan diam: buang view mati, ganti baru di URL terakhir.
                try {
                    String last = START_URL;
                    try {
                        String u = view.getUrl();
                        if (u != null && !u.isEmpty() && !u.startsWith("about:")) last = u;
                    } catch (Exception ignoredR0) {}
                    final String fLast = last;
                    try { webContainer.removeView(view); } catch (Exception ignoredR1) {}
                    try {
                        int idx = webStack.indexOf(view);
                        if (idx >= 0) {
                            webStack.remove(idx);
                            if (currentWebIdx >= webStack.size()) currentWebIdx = webStack.size() - 1;
                            if (currentWebIdx < 0 && !webStack.isEmpty()) currentWebIdx = 0;
                        }
                    } catch (Exception ignoredR2) {}
                    try { view.destroy(); } catch (Exception ignoredR3) {}
                    try {
                        android.widget.Toast.makeText(MainActivity.this,
                                "WebView mati (RAM) — memuat ulang halaman", android.widget.Toast.LENGTH_SHORT).show();
                    } catch (Exception ignoredR4) {}
                    try {
                        if (currentWebView() == null) makeWebView(fLast);
                        else {
                            WebView cur2 = currentWebView();
                            try { cur2.setVisibility(View.VISIBLE); } catch (Exception ignoredR5) {}
                            try { if (!inGallery) cur2.onResume(); } catch (Exception ignoredR6) {}
                            try { cur2.loadUrl(fLast); } catch (Exception ignoredR7) {}
                        }
                    } catch (Exception ignoredR8) {}
                } catch (Exception ignoredR9) {}
                return true; // kami tangani sendiri: jangan hancurkan aplikasi
            }

            @Override
            public void onReceivedSslError(WebView view, final android.webkit.SslErrorHandler handler,
                    android.net.http.SslError error) {
                // Dulu: tanpa override = batal diam-diam (halaman/gate mati tanpa sebab).
                // Kini: tanya user sekali (lanjut atau batal).
                try {
                    String host = "";
                    try { host = AdBlockEngine.hostOfUrl(view.getUrl()); } catch (Exception ignoredS1) {}
                    final String fHost = host;
                    android.app.AlertDialog d = new android.app.AlertDialog.Builder(MainActivity.this)
                            .setTitle("Sertifikat bermasalah")
                            .setMessage((fHost.isEmpty() ? "" : fHost + "\n")
                                    + "Sertifikat tidak valid. Lanjut hanya bila yakin.")
                            .setPositiveButton("Lanjut", (di, w) -> {
                                try { handler.proceed(); } catch (Exception ignoredS2) {}
                            })
                            .setNegativeButton("Batal", (di, w) -> {
                                try { handler.cancel(); } catch (Exception ignoredS3) {}
                            })
                            .setOnCancelListener(di -> {
                                try { handler.cancel(); } catch (Exception ignoredS4) {}
                            })
                            .create();
                    trackPopup(d);
                    d.show();
                } catch (Exception ignoredS5) {
                    try { handler.cancel(); } catch (Exception ignoredS6) {}
                }
            }

            @Override
            public void onReceivedHttpAuthRequest(WebView view,
                    final android.webkit.HttpAuthHandler handler, String host, String realm) {
                // Dulu: tanpa override = auth tak pernah diminta (gate berbasis auth diam).
                try {
                    final android.widget.LinearLayout box =
                            new android.widget.LinearLayout(MainActivity.this);
                    box.setOrientation(android.widget.LinearLayout.VERTICAL);
                    final android.widget.EditText user =
                            new android.widget.EditText(MainActivity.this);
                    user.setHint("Nama");
                    final android.widget.EditText pass =
                            new android.widget.EditText(MainActivity.this);
                    pass.setHint("Sandi");
                    try {
                        pass.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
                    } catch (Exception ignoredA0) {}
                    box.addView(user);
                    box.addView(pass);
                    android.app.AlertDialog d = new android.app.AlertDialog.Builder(MainActivity.this)
                            .setTitle("Masuk: " + host)
                            .setView(box)
                            .setPositiveButton(android.R.string.ok, (di, w) -> {
                                try {
                                    handler.proceed(user.getText().toString(),
                                            pass.getText().toString());
                                } catch (Exception ignoredA1) {}
                            })
                            .setNegativeButton(android.R.string.cancel, (di, w) -> {
                                try { handler.cancel(); } catch (Exception ignoredA2) {}
                            })
                            .setOnCancelListener(di -> {
                                try { handler.cancel(); } catch (Exception ignoredA3) {}
                            })
                            .create();
                    trackPopup(d);
                    d.show();
                } catch (Exception ignoredA4) {
                    try { handler.cancel(); } catch (Exception ignoredA5) {}
                }
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) {
                    try { callback.onCustomViewHidden(); } catch (Exception ignored11) {}
                    return;
                }
                customView = view;
                customCallback = callback;
                fullscreenContainer.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                fullscreenContainer.setVisibility(View.VISIBLE);
            }

            @Override
            public void onHideCustomView() {
                if (customView == null) return;
                try {
                    fullscreenContainer.removeView(customView);
                } catch (Exception ignored12) {}
                fullscreenContainer.setVisibility(View.GONE);
                customView = null;
                if (customCallback != null) {
                    try { customCallback.onCustomViewHidden(); } catch (Exception ignored13) {}
                    customCallback = null;
                }
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                showJsAlertDialog(message, result);
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                showJsConfirmDialog(message, result);
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
                showJsPromptDialog(message, defaultValue, result);
                return true;
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, android.os.Message resultMsg) {
                // window.open / target=_blank: buat webview bayangan dulu untuk dapat URL-nya,
                // kalau iklan -> abaikan (tidak masuk stack, tetap di titik terakhir).
                try {
                    WebView temp = createWebView();
                    // Bayangan juga butuh dialog JS: gate/syarat yang dibuka via
                    // window.open sering memvonis lewat confirm(); tanpa ini = diam.
                    temp.setWebChromeClient(new WebChromeClient() {
                        @Override
                        public boolean onJsAlert(WebView v, String url, String message, JsResult result) {
                            showJsAlertDialog(message, result);
                            return true;
                        }

                        @Override
                        public boolean onJsConfirm(WebView v, String url, String message, JsResult result) {
                            showJsConfirmDialog(message, result);
                            return true;
                        }

                        @Override
                        public boolean onJsPrompt(WebView v, String url, String message,
                                String defaultValue, JsPromptResult result) {
                            showJsPromptDialog(message, defaultValue, result);
                            return true;
                        }
                    });
                    temp.setWebViewClient(new WebViewClient() {
                        @Override
                        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                            String u = request.getUrl().toString();
                            if (isBlocked(u, pageHostOf(view))) {
                                try { v.destroy(); } catch (Exception ignored14) {}
                                try {
                                    android.widget.Toast.makeText(MainActivity.this,
                                            "Diblokir AdBlock", android.widget.Toast.LENGTH_SHORT).show();
                                } catch (Exception ignoredBT2) {}
                                return true; // iklan diabaikan
                            }
                            if (!isTrustedUrl(u)) {
                                final String fu = u;
                                try { v.destroy(); } catch (Exception ignored15) {}
                                showUnknownUrlSheet(fu, pageHostOf(view), () -> makeWebView(fu));
                                return true;
                            }
                            // bukan iklan: pindahkan ke stack utama sebagai webview baru
                            try { temp.destroy(); } catch (Exception ignored16) {}
                            makeWebView(u);
                            return true;
                        }

                        @Override
                        public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) {
                            super.onPageStarted(v, url, favicon);
                            if (url != null && isBlocked(url, pageHostOf(view))) {
                                try { v.stopLoading(); } catch (Exception ignored17) {}
                                try { v.destroy(); } catch (Exception ignored18) {}
                            }
                        }

                        @Override
                        public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail detail) {
                            try { v.destroy(); } catch (Exception ignoredRP) {}
                            return true;
                        }
                    });
                    android.webkit.WebView.WebViewTransport transport =
                            (android.webkit.WebView.WebViewTransport) resultMsg.obj;
                    transport.setWebView(temp);
                    resultMsg.sendToTarget();
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }

            @Override
            public void onCloseWindow(WebView window) {
                // parity RemoveWebView: tutup webview itu, tampilkan previous, mentok diam
                try {
                    int idx = webStack.indexOf(window);
                    if (idx >= 0) {
                        try { webContainer.removeView(window); } catch (Exception ignored19) {}
                        try { window.destroy(); } catch (Exception ignored20) {}
                        webStack.remove(idx);
                        if (currentWebIdx >= webStack.size()) currentWebIdx = webStack.size() - 1;
                        if (currentWebIdx < 0 && !webStack.isEmpty()) currentWebIdx = 0;
                        WebView cur = currentWebView();
                        if (cur != null && !inGallery) {
                            cur.setVisibility(View.VISIBLE);
                            cur.onResume();
                        }
                        return;
                    }
                } catch (Exception ignored21) {}
                // bukan dari stack kita: abaikan diam
            }

            @Override
            public void onProgressChanged(WebView view, int p) {
                // hanya progres webview aktif
                if (view != currentWebView()) return;
                if (inGallery) return;
                if (p < 100) {
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setProgress(p);
                } else {
                    progressBar.setVisibility(View.GONE);
                }
            }
        });
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition, String mime, long len) {
                try {
                    String fn0 = android.webkit.URLUtil.guessFileName(url, contentDisposition, mime);
                    showDownloadConfirm(url, fn0, mime, () -> startDownloadAfterConfirm(url, userAgent, contentDisposition, mime));
                } catch (Exception ignored22) {}
            }

            private void startDownloadAfterConfirm(String url, String userAgent, String contentDisposition, String mime) {
                try {
                    if (url != null && url.startsWith("blob:")) {
                        // blob: -> ambil via JS fetch -> base64 -> laci (zip tetap di-unzip + dihapus)
                        String js = "(function(){try{var u=" + JSONObject_quote(url) + ";fetch(u).then(r=>r.blob()).then(b=>{var fr=new FileReader();fr.onload=function(){try{var b64=(fr.result||'').toString().split(',')[1]||'';KomikBlob.onBlob(b64);}catch(e){}};fr.readAsDataURL(b);}).catch(e=>{});}catch(e){}} )();";
                        try {
                            webView.evaluateJavascript(js, null);
                        } catch (Exception ignored23) {}
                        // fallback nama: pakai guess, mime
                        pendingBlobMime = mime;
                        pendingBlobDisposition = contentDisposition;
                        return;
                    }
                    DownloadCenter.enqueue(MainActivity.this, url, userAgent, contentDisposition, mime, comicDir(),
                            new DownloadCenter.Callback() {
                                @Override public void onDone(File drawer) {
                                    refreshGalleryButton();
                                    if (inGallery) loadGallery();
                                }
                                @Override public void onError(String msg) {}
                            });
                } catch (Exception ignored24) {}
            }
        });
        webView.setOnLongClickListener(v -> {
            try {
                WebView.HitTestResult hr = webView.getHitTestResult();
                if (hr == null) return false;
                int t = hr.getType();
                String extra = hr.getExtra();
                if (extra == null) return false;
                if (t == WebView.HitTestResult.IMAGE_TYPE
                        || t == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                    showImageManage(extra);
                    return true;
                } else if (t == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
                    showLinkManage(extra);
                    return true;
                }
            } catch (Exception ignored25) {}
            return false;
        });
        try {
            webView.addJavascriptInterface(new Object() {
                @android.webkit.JavascriptInterface
                public void onBlob(String base64) {
                    try {
                        String name = URLUtil.guessFileName(webView.getUrl(), pendingBlobDisposition, pendingBlobMime);
                        if (name == null || name.isEmpty()) name = "blob.bin";
                        DownloadCenter.saveBlobBase64(MainActivity.this, name, base64, comicDir(),
                                new DownloadCenter.Callback() {
                                    @Override public void onDone(File drawer) {
                                        runOnUiThread(() -> {
                                            refreshGalleryButton();
                                            if (inGallery) loadGallery();
                                        });
                                    }
                                    @Override public void onError(String msg) {}
                                });
                    } catch (Exception ignored26) {}
                }
            }, "KomikBlob");
        } catch (Exception ignored27) {}
        return webView;
    }

    private boolean hasDrawers() {
        try {
            File d = comicDir();
            File[] subs = d.listFiles(File::isDirectory);
            return subs != null && subs.length > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void refreshGalleryButton() {
        // hasDrawers() = I/O disk: JANGAN di UI thread (sumber kaku). Hitung di BG.
        final boolean gal = inGallery;
        new Thread(() -> {
            boolean h = false;
            try { h = hasDrawers(); } catch (Exception ignored28a) {}
            drawersCache = h;
            final boolean fh = h;
            runOnUiThread(() -> {
                try {
                    if (!gal) toggleBtn.setEnabled(fh);
                    else toggleBtn.setEnabled(true);
                } catch (Exception ignored28) {}
            });
        }).start();
    }

    private void showGallery() {
        if (!hasDrawers()) {
            // JANGAN diam: tombol Gallery tampak aktif tapi tak terjadi apa-apa = "nyangkut".
            try {
                android.widget.Toast.makeText(MainActivity.this,
                        "Galeri kosong — unduh komik dulu dari browser", android.widget.Toast.LENGTH_SHORT).show();
            } catch (Exception ignoredGE) {}
            refreshGalleryButton();
            return;
        }
        inGallery = true;
        toggleBtn.setText(R.string.browser);
        refreshGalleryButton();
        galleryScroll = galleryList.getFirstVisiblePosition();
        WebView cur = currentWebView();
        if (cur != null) cur.onPause();
        webContainer.setVisibility(View.GONE);
        galleryList.setVisibility(View.VISIBLE);
        progressBar.setVisibility(View.GONE);
        loadGallery();
    }

    private void showBrowser() {
        inGallery = false;
        toggleBtn.setText(R.string.gallery);
        refreshGalleryButton();
        galleryScroll = galleryList.getFirstVisiblePosition();
        galleryList.setVisibility(View.GONE);
        webContainer.setVisibility(View.VISIBLE);
        WebView cur = currentWebView();
        if (cur != null) {
            cur.setVisibility(View.VISIBLE);
            cur.onResume();
        }
        // pastikan hanya webview aktif yang visible (titik terakhir)
        for (int i = 0; i < webStack.size(); i++) {
            if (i != currentWebIdx) webStack.get(i).setVisibility(View.GONE);
        }
    }

    private void loadGallery() {
        // I/O + sort di BG (sumber kaku bila ratusan laci); post basi dibuang via galleryGen.
        final int gen = ++galleryGen;
        File startDir = null;
        try { startDir = galleryDirStack.get(galleryDirStack.size() - 1); } catch (Exception ignored29a) { return; }
        final File dir = startDir;
        final int scroll = galleryScroll;
        new Thread(() -> {
            List<String> names = new ArrayList<>();
            try {
                File[] subs = dir.listFiles(File::isDirectory);
                if (subs != null) {
                    Arrays.sort(subs, NaturalOrder.BY_NAME);
                    for (File f : subs) {
                        if (f.getName().startsWith(".")) continue;
                        names.add(f.getName());
                    }
                }
            } catch (Exception ignored29) {}
            final List<String> out = names;
            runOnUiThread(() -> {
                try {
                    if (gen != galleryGen) return; // sudah ada muat yang lebih baru
                    File cur;
                    try { cur = galleryDirStack.get(galleryDirStack.size() - 1); }
                    catch (Exception ignored29b) { return; }
                    if (!cur.equals(dir)) return; // user sudah pindah laci
                    ArrayAdapter<String> ad = new ArrayAdapter<>(MainActivity.this, android.R.layout.simple_list_item_1, out);
                    galleryList.setAdapter(ad);
                    try { galleryList.setSelection(scroll); } catch (Exception ignored30) {}
                } catch (Exception ignored29c) {}
            });
        }).start();
    }

    private List<File> listImages(File dir) {
        List<File> out = new ArrayList<>();
        try {
            File[] fs = dir.listFiles();
            if (fs == null) return out;
            Arrays.sort(fs, NaturalOrder.BY_NAME);
            for (File f : fs) {
                if (!f.isFile()) continue;
                if (f.getName().startsWith(".")) continue;
                String n = f.getName();
                int dot = n.lastIndexOf('.');
                if (dot < 0) continue;
                String ext = n.substring(dot + 1).toLowerCase(java.util.Locale.US);
                if (IMAGE_EXT.contains(ext)) out.add(f);
            }
        } catch (Exception ignored31) {}
        return out;
    }

    private void openImageSlider(String title, File dir, List<File> imgs) {
        try {
            // Hemat RAM selama baca: semua WebView dijeda + timer global dijeda.
            // Tanpa ini tumpukan WebView di belakang slider tetap jalan (JS/animasi)
            // dan ikut makan memori sampai LMK menutup aplikasi saat baca lama.
            try {
                for (WebView wv : webStack) {
                    try {
                        if (wv == null) continue;
                        wv.onPause();
                        wv.pauseTimers(); // instance (berlaku global): jeda timer semua WebView
                    } catch (Exception ignoredP1) {}
                }
            } catch (Exception ignoredP3) {}
            ImageSliderDialog d = new ImageSliderDialog(this, title, dir.getAbsolutePath(), imgs);
            d.setOnClosedListener(() -> {
                try {
                    for (WebView wv : webStack) {
                        try { if (wv != null) wv.resumeTimers(); } catch (Exception ignoredP4) {}
                        // pasangan onPause() saat buka: bangunkan lagi yg seharusnya hidup,
                        // yg di galeri tetap jeda (diurus showBrowser/showGallery).
                        try {
                            if (wv != null && wv == currentWebView() && !inGallery) wv.onResume();
                        } catch (Exception ignoredP6) {}
                    }
                } catch (Exception ignoredP5) {}
            });
            showSheet(d);
        } catch (Exception ignored32) {}
    }

    private void showDrawerManage(File target) {
        try {
            List<File> imgs = listImages(target);
            File[] subs = target.listFiles(File::isDirectory);
            int nSub = 0;
            if (subs != null) for (File f : subs) if (!f.getName().startsWith(".")) nSub++;
            String info = target.getName() + "\n" + nSub + " laci, " + imgs.size() + " gambar";
            android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                    .setTitle("Kelola laci")
                    .setMessage(info)
                    .setItems(new String[]{"Buka", "Ganti nama", "Hapus", "Detail"}, (di, which) -> {
                        try {
                            if (which == 0) {
                                galleryScroll = 0;
                                galleryDirStack.add(target);
                                loadGallery();
                            } else if (which == 1) {
                                android.widget.EditText input = new android.widget.EditText(this);
                                input.setText(target.getName());
                                android.app.AlertDialog rd = new android.app.AlertDialog.Builder(this)
                                        .setTitle("Ganti nama laci")
                                        .setView(input)
                                        .setPositiveButton("OK", (d2, w) -> {
                                            try {
                                                String nn = DownloadCenter.sanitize(input.getText().toString());
                                                if (nn.isEmpty()) return;
                                                File nt = new File(target.getParentFile(), nn);
                                                if (nt.exists()) return;
                                                target.renameTo(nt);
                                                loadGallery();
                                                refreshGalleryButton();
                                            } catch (Exception ignored33) {}
                                        })
                                        .setNegativeButton("Batal", null)
                                        .create();
                                showSheet(rd);
                            } else if (which == 2) {
                                android.app.AlertDialog cd = new android.app.AlertDialog.Builder(this)
                                        .setTitle("Hapus laci?")
                                        .setMessage(target.getName() + "\nIsi ikut terhapus.")
                                        .setPositiveButton("Hapus", (d2, w) -> {
                                            try {
                                                deleteRecursive(target);
                                                loadGallery();
                                                refreshGalleryButton();
                                            } catch (Exception ignored34) {}
                                        })
                                        .setNegativeButton("Batal", null)
                                        .create();
                                showSheet(cd);
                            } else {
                                android.app.AlertDialog id = new android.app.AlertDialog.Builder(this)
                                        .setTitle(target.getName())
                                        .setMessage(info + "\n" + target.getAbsolutePath())
                                        .setPositiveButton("OK", null)
                                        .create();
                                showSheet(id);
                            }
                        } catch (Exception ignored35) {}
                    })
                    .create();
            showSheet(dlg);
        } catch (Exception ignored36) {}
    }

    private static void deleteRecursive(File f) {
        try {
            if (f == null || !f.exists()) return;
            if (f.isDirectory()) {
                File[] subs = f.listFiles();
                if (subs != null) for (File c : subs) deleteRecursive(c);
            }
            f.delete();
        } catch (Exception ignored37) {}
    }

    // ---- AdBlock helpers ----

    private String pageHostOf(WebView view) {
        try {
            String u = view.getUrl();
            if (u == null) return "";
            String h = Uri.parse(u).getHost();
            return h == null ? "" : h.toLowerCase(Locale.US);
        } catch (Exception e) {
            return "";
        }
    }

    private boolean isBlocked(String url) {
        // tanpa konteks halaman: anggap first-party (tetap tepat untuk subresource umum)
        try {
            return adBlock.isBlocked(url, null);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isBlocked(String url, String pageHost) {
        try {
            return adBlock.isBlocked(url, pageHost);
        } catch (Exception e) {
            return false;
        }
    }

    private void injectCosmetic(WebView view) {
        try {
            String pageUrl = view.getUrl();
            if (pageUrl == null) return;
            java.util.List<String> sels = adBlock.cosmeticsFor(pageUrl);
            if (sels.isEmpty()) return;
            // TEPAT: semua selector dipakai, dipecah per-200 agar injeksi tidak hang/OOM.
            // KAKU: batasi 6 chunk (1200 selector) per halaman agar UI tidak beku di evaluateJavascript.
            for (int a = 0, nChunk = 0; a < sels.size() && nChunk < 6; a += 200, nChunk++) {
                int b = Math.min(a + 200, sels.size());
                StringBuilder sb = new StringBuilder("(function(){try{var s=[");
                for (int i = a; i < b; i++) {
                    if (i > a) sb.append(",");
                    sb.append("'").append(sels.get(i).replace("\\", "\\\\").replace("'", "\\'").replace("\n", "").replace("\r", "")).append("'");
                }
                sb.append("];s.forEach(function(sel){try{document.querySelectorAll(sel).forEach(function(e){e.style.display='none';});}catch(_){}});}catch(_){}})();");
                try { view.evaluateJavascript(sb.toString(), null); } catch (Exception ignoredChunk) {}
            }
        } catch (Exception ignored38) {}
    }

    private void trackPopup(Dialog d) {
        // pop-up selalu lewat satu pintu (stack) agar back tutup satu-per-satu
        popupStack.push(d);
        try {
            d.setOnDismissListener(di -> popupStack.remove(d));
        } catch (Exception ignored39) {}
    }

    /** Dipakai sheet/slider preview gallery (parity Tools_Sheet). */
    private void showSheet(Dialog d) {
        trackPopup(d);
        try { d.show(); } catch (Exception ignored40) {}
    }

    // ---- Dialog JS (dipakai WebView utama + bayangan window.open: popup gate
    // umur/syarat situs sering hidup di window baru; tanpa ini confirm-nya diam) ----

    private void showJsAlertDialog(String message, final JsResult result) {
        try {
            android.app.AlertDialog d = new android.app.AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, (di, w) -> result.confirm())
                    .setOnCancelListener(di -> result.cancel())
                    .create();
            trackPopup(d);
            d.show();
        } catch (Exception ignoredJa) { try { result.confirm(); } catch (Exception ignoredJa2) {} }
    }

    private void showJsConfirmDialog(String message, final JsResult result) {
        try {
            android.app.AlertDialog d = new android.app.AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, (di, w) -> result.confirm())
                    .setNegativeButton(android.R.string.cancel, (di, w) -> result.cancel())
                    .setOnCancelListener(di -> result.cancel())
                    .create();
            trackPopup(d);
            d.show();
        } catch (Exception ignoredJc) { try { result.cancel(); } catch (Exception ignoredJc2) {} }
    }

    private void showJsPromptDialog(String message, String defaultValue, final JsPromptResult result) {
        try {
            final android.widget.EditText input = new android.widget.EditText(MainActivity.this);
            input.setText(defaultValue);
            android.app.AlertDialog d = new android.app.AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setView(input)
                    .setPositiveButton(android.R.string.ok, (di, w) -> result.confirm(input.getText().toString()))
                    .setNegativeButton(android.R.string.cancel, (di, w) -> result.cancel())
                    .setOnCancelListener(di -> result.cancel())
                    .create();
            trackPopup(d);
            d.show();
        } catch (Exception ignoredJp) { try { result.cancel(); } catch (Exception ignoredJp2) {} }
    }

    private boolean closeTopPopupIfShown() {
        if (customView != null) {
            try {
                fullscreenContainer.removeView(customView);
            } catch (Exception ignored41) {}
            fullscreenContainer.setVisibility(View.GONE);
            customView = null;
            if (customCallback != null) {
                try { customCallback.onCustomViewHidden(); } catch (Exception ignored42) {}
                customCallback = null;
            }
            return true;
        }
        if (fullscreenContainer.getVisibility() == View.VISIBLE
                && fullscreenContainer.getChildCount() > 0) {
            try { fullscreenContainer.removeAllViews(); } catch (Exception ignored43) {}
            fullscreenContainer.setVisibility(View.GONE);
            return true;
        }
        while (!popupStack.isEmpty()) {
            Dialog d = popupStack.peek();
            if (d == null) { popupStack.poll(); continue; }
            try {
                if (d.isShowing()) {
                    d.dismiss();
                    return true;
                } else {
                    popupStack.poll();
                }
            } catch (Exception ignored44) {
                try { popupStack.poll(); } catch (Exception ignored45) {}
            }
        }
        return false;
    }

    private boolean hideKeyboardIfShown() {
        android.view.View focus = getCurrentFocus();
        boolean active = keyboardVisible;
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && focus != null && imm.isActive(focus)) active = true;
        } catch (Exception ignored46) {}
        if (!active) return false;
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(getWindow().getDecorView().getWindowToken(), 0);
            }
        } catch (Exception ignored47) {}
        // titik terakhir dipertahankan: fokus tidak di-clear
        keyboardVisible = false;
        return true;
    }

    
    private boolean isTrustedUrl(String url) {
        try {
            if (url == null) return true;
            String u = url.trim();
            if (u.startsWith("about:") || u.startsWith("data:")) return true;
            String host = AdBlockEngine.hostOfUrl(u);
            if (host.isEmpty()) return true;
            return host.equals(TRUSTED_ROOT) || host.endsWith("." + TRUSTED_ROOT);
        } catch (Exception e) {
            return false;
        }
    }

    private void loadCustomLists() {
        try {
            java.io.File dir = getFilesDir();
            java.io.File b = new java.io.File(dir, "custom_block.txt");
            if (b.exists()) {
                String t = readAllText(b);
                synchronized (adBlock) {
                    adBlock.startSource();
                    for (String line : t.split("\\r?\\n")) {
                        if (!line.trim().isEmpty()) adBlock.addLine(line.trim());
                    }
                }
            }
            java.io.File w = new java.io.File(dir, "custom_white.txt");
            if (w.exists()) {
                String t = readAllText(w);
                synchronized (adBlock) {
                    for (String line : t.split("\\r?\\n")) {
                        if (line.trim().isEmpty()) continue;
                        String h = line.trim().toLowerCase(java.util.Locale.US);
                        if (h.startsWith("@@")) adBlock.addLine(h);
                        else adBlock.addLine("@@" + h);
                    }
                }
            }
        } catch (Exception ignored48) {}
    }

    private static String readAllText(java.io.File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } finally { try { in.close(); } catch (Exception ignored49) {} }
    }

    private void appendLine(java.io.File f, String line) {
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(f, true);
            try { out.write((line + "\n").getBytes("UTF-8")); } finally { try { out.close(); } catch (Exception ignored50) {} }
        } catch (Exception ignored51) {}
    }

    private void showUnknownUrlSheet(final String url, final String pageHost, final Runnable onAllow) {
        try {
            String host = AdBlockEngine.hostOfUrl(url);
            android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                    .setTitle("Buka luar nhentai?")
                    .setMessage(host + "\n" + url + "\n\nDianggap iklan bila tidak dikenal.")
                    .setPositiveButton("Bukan iklan", (di, w) -> {
                        try {
                            String h = AdBlockEngine.hostOfUrl(url);
                            if (!h.isEmpty()) {
                                synchronized (adBlock) { adBlock.addLine("@@" + h); }
                                appendLine(new java.io.File(getFilesDir(), "custom_white.txt"), h);
                            }
                            if (onAllow != null) onAllow.run();
                        } catch (Exception ignored52) {}
                    })
                    .setNegativeButton("Batal", (di, w) -> {})
                    .setNeutralButton("Tandai iklan", (di, w) -> {
                        try {
                            String h = AdBlockEngine.hostOfUrl(url);
                            if (!h.isEmpty()) {
                                synchronized (adBlock) { adBlock.addLine(h); }
                                appendLine(new java.io.File(getFilesDir(), "custom_block.txt"), h);
                            } else {
                                synchronized (adBlock) { adBlock.addLine(url); }
                                appendLine(new java.io.File(getFilesDir(), "custom_block.txt"), url);
                            }
                        } catch (Exception ignored53) {}
                    })
                    .create();
            showSheet(dlg);
            try {
                android.view.Window win = dlg.getWindow();
                if (win != null) {
                    win.setGravity(80);
                    android.view.WindowManager.LayoutParams lp = win.getAttributes();
                    lp.width = android.view.WindowManager.LayoutParams.MATCH_PARENT;
                    win.setAttributes(lp);
                }
            } catch (Exception ignored54) {}
        } catch (Exception ignored55) {}
    }

    private void showDownloadConfirm(String url, String fileName, String mime, Runnable onConfirm) {
        try {
            String msg = (fileName == null ? "" : fileName + "\n") + url
                    + (mime == null || mime.isEmpty() ? "" : "\n" + mime)
                    + "\n\nBisa jadi iklan/malware. Unduh hanya bila yakin.";
            android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                    .setTitle("Unduh?")
                    .setMessage(msg)
                    .setPositiveButton("Unduh", (di, w) -> {
                        try { if (onConfirm != null) onConfirm.run(); } catch (Exception ignored56) {}
                    })
                    .setNegativeButton("Batal", null)
                    .create();
            showSheet(dlg);
            try {
                android.view.Window win = dlg.getWindow();
                if (win != null) {
                    win.setGravity(80);
                    android.view.WindowManager.LayoutParams lp = win.getAttributes();
                    lp.width = android.view.WindowManager.LayoutParams.MATCH_PARENT;
                    win.setAttributes(lp);
                }
            } catch (Exception ignored57) {}
        } catch (Exception ignored58) {}
    }

    private void showImageManage(String imgUrl) {
        try {
            android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                    .setTitle("Gambar")
                    .setItems(new String[]{"Simpan ke laci...", "Buka di window baru"}, (di, which) -> {
                        try {
                            if (which == 0) chooseDrawerToSave(imgUrl);
                            else makeWebView(imgUrl);
                        } catch (Exception ignored59) {}
                    })
                    .create();
            showSheet(dlg);
        } catch (Exception ignored60) {}
    }

    private void showLinkManage(String linkUrl) {
        try {
            boolean ad = isBlocked(linkUrl, pageHostOf(currentWebView()));
            android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                    .setTitle(ad ? "Link (iklan)" : "Link")
                    .setItems(new String[]{"Buka di window baru", "Unduh target"}, (di, which) -> {
                        try {
                            if (which == 0) {
                                if (ad) return;
                                makeWebView(linkUrl);
                            } else {
                                String fn1 = android.webkit.URLUtil.guessFileName(linkUrl, null, null);
                                showDownloadConfirm(linkUrl, fn1, "", () -> DownloadCenter.enqueue(this, linkUrl, null, null, null, comicDir(),
                                        new DownloadCenter.Callback() {
                                            @Override public void onDone(File drawer) {
                                                runOnUiThread(() -> {
                                                    refreshGalleryButton();
                                                    if (inGallery) loadGallery();
                                                });
                                            }
                                            @Override public void onError(String msg) {}
                                        }));
                            }
                        } catch (Exception ignored61) {}
                    })
                    .create();
            showSheet(dlg);
        } catch (Exception ignored62) {}
    }

    private void chooseDrawerToSave(String imgUrl) {
        try {
            File root = comicDir();
            File[] subs = root.listFiles(File::isDirectory);
            java.util.List<File> drawers = new java.util.ArrayList<>();
            java.util.List<String> names = new java.util.ArrayList<>();
            if (subs != null) {
                Arrays.sort(subs, NaturalOrder.BY_NAME);
                for (File f : subs) {
                    if (f.getName().startsWith(".")) continue;
                    if (f.getName().equals(".tmp")) continue;
                    drawers.add(f);
                    names.add(f.getName());
                }
            }
            names.add("Laci baru (judul halaman)...");
            android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                    .setTitle("Simpan ke laci")
                    .setItems(names.toArray(new String[0]), (di, which) -> {
                        try {
                            File target;
                            if (which < drawers.size()) target = drawers.get(which);
                            else {
                                String title = currentWebView() != null && currentWebView().getTitle() != null
                                        ? currentWebView().getTitle() : "Comic";
                                target = DownloadCenter.uniqueDir(root, title);
                                target.mkdirs();
                            }
                            String ua = null;
                            try { ua = currentWebView().getSettings().getUserAgentString(); } catch (Exception ignored63) {}
                            final File fTarget = target;
                            final String fUa = ua;
                            showDownloadConfirm(imgUrl, android.webkit.URLUtil.guessFileName(imgUrl, null, null), "", () -> DownloadCenter.enqueueToDrawer(this, imgUrl, fUa, fTarget,
                                    new DownloadCenter.Callback() {
                                        @Override public void onDone(File drawer) {
                                            runOnUiThread(() -> {
                                                refreshGalleryButton();
                                                if (inGallery) loadGallery();
                                            });
                                        }
                                        @Override public void onError(String msg) {}
                                    }));
                        } catch (Exception ignored64) {}
                    })
                    .create();
            showSheet(dlg);
            try {
                android.view.Window win = dlg.getWindow();
                if (win != null) {
                    win.setGravity(80);
                    android.view.WindowManager.LayoutParams lp = win.getAttributes();
                    lp.width = android.view.WindowManager.LayoutParams.MATCH_PARENT;
                    win.setAttributes(lp);
                }
            } catch (Exception ignored65) {}
        } catch (Exception ignored66) {}
    }

    private void showDownloadsSheet() {
        try {
            android.app.Dialog dlg = new android.app.Dialog(this);
            dlg.setContentView(R.layout.dialog_downloads);
            ListView list = dlg.findViewById(R.id.dlList);
            java.util.List<DownloadCenter.Item> data = DownloadCenter.snapshot();
            android.widget.BaseAdapter ad = new android.widget.BaseAdapter() {
                @Override public int getCount() { return data.size(); }
                @Override public Object getItem(int p) { return data.get(p); }
                @Override public long getItemId(int p) { return p; }
                @Override public View getView(int p, View cv, ViewGroup parent) {
                    View v = cv;
                    if (v == null) {
                        v = getLayoutInflater().inflate(R.layout.item_download, parent, false);
                    }
                    DownloadCenter.Item it = data.get(p);
                    TextView name = v.findViewById(R.id.dlName);
                    ProgressBar bar = v.findViewById(R.id.dlBar);
                    TextView note = v.findViewById(R.id.dlNote);
                    TextView st = v.findViewById(R.id.dlStatus);
                    Button pause = v.findViewById(R.id.dlPause);
                    Button retry = v.findViewById(R.id.dlRetry);
                    Button cancel = v.findViewById(R.id.dlCancel);
                    name.setText(it.name);
                    int pct = it.total > 0 ? (int) (it.done * 100 / it.total) : 0;
                    bar.setProgress(it.total > 0 ? pct : 0);
                    bar.setIndeterminate(it.total <= 0 && "running".equals(it.status));
                    String detail = it.status + (it.total > 0 ? " " + pct + "%" : " " + it.done + "B");
                    st.setText(detail);
                    if (it.note != null && !it.note.isEmpty()) {
                        note.setVisibility(View.VISIBLE);
                        note.setText(it.note);
                    } else note.setVisibility(View.GONE);
                    pause.setText("paused".equals(it.status) ? "Lanjut" : "Pause");
                    pause.setEnabled("running".equals(it.status) || "paused".equals(it.status));
                    boolean active = "running".equals(it.status) || "paused".equals(it.status);
                    cancel.setEnabled(active);
                    boolean canRetry = "error".equals(it.status) || "canceled".equals(it.status);
                    retry.setVisibility(canRetry ? View.VISIBLE : View.GONE);
                    retry.setOnClickListener(vv -> {
                        try { DownloadCenter.retryItem(MainActivity.this, it); } catch (Exception ignored67) {}
                    });
                    pause.setOnClickListener(vv -> {
                        try {
                            if ("paused".equals(it.status)) DownloadCenter.resumeItem(MainActivity.this, it);
                            else DownloadCenter.pauseItem(MainActivity.this, it);
                        } catch (Exception ignored68) {}
                    });
                    cancel.setOnClickListener(vv -> {
                        try { DownloadCenter.cancelItem(MainActivity.this, it); } catch (Exception ignored69) {}
                    });
                    return v;
                }
            };
            list.setAdapter(ad);
            DownloadCenter.Observer obs = () -> {
                try {
                    data.clear();
                    data.addAll(DownloadCenter.snapshot());
                    ad.notifyDataSetChanged();
                } catch (Exception ignored70) {}
            };
            DownloadCenter.addObserver(obs);
            dlg.setOnDismissListener(d -> {
                try { DownloadCenter.removeObserver(obs); } catch (Exception ignored71) {}
            });
            showSheet(dlg);
            try {
                android.view.Window win = dlg.getWindow();
                if (win != null) {
                    win.setGravity(80);
                    android.view.WindowManager.LayoutParams lp = win.getAttributes();
                    lp.width = android.view.WindowManager.LayoutParams.MATCH_PARENT;
                    win.setAttributes(lp);
                }
            } catch (Exception ignored72) {}
        } catch (Exception ignored73) {}
    }

    // ---- Logika dasar UI/UX (berlaku untuk back & semua aksi): keyboard -> pop-up -> stack, mentok = diam ----

    @Override
    public void onBackPressed() {
        // 1) keyboard dulu
        if (hideKeyboardIfShown()) return;
        // 2) pop-up (fullscreen video / sheet / JS dialog)
        if (closeTopPopupIfShown()) return;
        // 3) baru stack
        if (inGallery) {
            // mundur gallery sampai mentok (home = diam)
            if (galleryDirStack.size() > 1) {
                galleryDirStack.remove(galleryDirStack.size() - 1);
                galleryScroll = 0;
                loadGallery();
            }
            // mentok: diam, tanpa notif/exit
            return;
        }
        WebView cur = currentWebView();
        if (cur != null && cur.canGoBack()) {
            cur.goBack();
            return;
        }
        // mentok di webview ini -> masuk webview sebelumnya bila ada
        if (currentWebIdx > 0) {
            try {
                WebView gone = webStack.remove(currentWebIdx);
                webContainer.removeView(gone);
                gone.destroy();
            } catch (Exception ignored74) {}
            currentWebIdx = webStack.size() - 1;
            WebView prev = currentWebView();
            if (prev != null) {
                prev.setVisibility(View.VISIBLE);
                prev.onResume();
            }
            return;
        }
        // webview utama + mentok: diam, tidak keluar aplikasi
    }

    private void ensureStorageAccess() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                // Android 11+: butuh MANAGE_ALL_FILES untuk /Download/N_Comic/ publik
                if (!Environment.isExternalStorageManager()) {
                    try {
                        android.content.Intent it = new android.content.Intent(
                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:" + getPackageName()));
                        startActivity(it);
                    } catch (Exception e) {
                        try {
                            startActivity(new android.content.Intent(
                                    android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                        } catch (Exception ignored75) {}
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 33) {
                java.util.List<String> req = new java.util.ArrayList<>();
                if (checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED)
                    req.add(Manifest.permission.READ_MEDIA_IMAGES);
                try {
                    if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
                        req.add("android.permission.POST_NOTIFICATIONS");
                } catch (Exception ignored76) {}
                if (!req.isEmpty()) ActivityCompat.requestPermissions(this, req.toArray(new String[0]), 1);
            } else {
                if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                        || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(this, new String[]{
                            Manifest.permission.READ_EXTERNAL_STORAGE,
                            Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
                }
            }
        } catch (Exception ignored77) {}
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        try {
            ensureComicDir();
            refreshGalleryButton();
            if (inGallery) loadGallery();
        } catch (Exception ignored78) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        try {
            if (!inGallery) {
                WebView cur = currentWebView();
                if (cur != null) cur.onResume();
            }
        } catch (Exception ignoredR0) {}
        try {
            ensureComicDir();
            refreshGalleryButton();
            if (inGallery) loadGallery();
        } catch (Exception ignored79) {}
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            WebView cur = currentWebView();
            if (cur != null) cur.onPause();
        } catch (Exception ignoredP) {}
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        try {
            if (level >= TRIM_MEMORY_MODERATE) {
                for (WebView wv : webStack) {
                    try { if (wv != null) wv.clearCache(false); } catch (Exception ignoredM1) {}
                }
            }
        } catch (Exception ignoredM2) {}
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(downloadReceiver); } catch (Exception ignored80) {}
        for (WebView wv : webStack) {
            try { wv.destroy(); } catch (Exception ignored81) {}
        }
        webStack.clear();
        super.onDestroy();
    }
}
