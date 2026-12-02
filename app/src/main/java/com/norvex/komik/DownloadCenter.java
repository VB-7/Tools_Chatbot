package com.norvex.komik;

import android.app.DownloadManager;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.webkit.CookieManager;
import android.webkit.URLUtil;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Downloader tepat: semua jalur berakhir jadi laci di /Download/N_Comic/.
 * - http(s) file -> DownloadManager ke .tmp -> proses.
 * - .zip -> unzip: bila ada folder di dalam, ambil apa adanya;
 *   bila langsung file tanpa folder, buatkan folder bernama zip-nya (judul),
 *   lalu hapus zip agar tidak jadi sampah.
 * - magnet / .torrent -> TorrentEngine ke laci, hapus .torrent sumber.
 * - file tunggal (pdf/gambar/dll) -> bungkus ke laci bernama file-nya agar gallery tidak abaikan.
 * - blob: -> saveBase64 dari JS bridge.
 */
public final class DownloadCenter {

    private DownloadCenter() {}

    public interface Callback {
        void onDone(File drawer);
        void onError(String msg);
    }

    private static final Map<Long, Pending> pending = new HashMap<>();

    private static class Pending {
        String url;
        String fileName;
        File tmpFile;
        File comicDir;
        Callback cb;
        boolean isTorrentFile;
    }

    public static String sanitize(String name) {
        if (name == null) return "file";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch == '\\' || ch == '/' || ch == ':' || ch == '*' || ch == '?'
                    || ch == '"' || ch == '<' || ch == '>' || ch == '|' || ch < 32) sb.append('_');
            else sb.append(ch);
        }
        String s = sb.toString().trim();
        return s.isEmpty() ? "file" : s;
    }

    public static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        int n = 1;
        while (true) {
            File g = new File(dir, base + "_" + n + ext);
            if (!g.exists()) return g;
            n++;
        }
    }

    public static File uniqueDir(File parent, String name) {
        String s = sanitize(name);
        if (s.isEmpty()) s = "Comic";
        File d = new File(parent, s);
        if (!d.exists()) return d;
        int n = 1;
        while (true) {
            File g = new File(parent, s + "_" + n);
            if (!g.exists()) return g;
            n++;
        }
    }

    private static File tmpDir(File comicDir) {
        File d = new File(comicDir, ".tmp");
        if (!d.exists()) d.mkdirs();
        // pastikan .nomedia agar galeri sistem tidak indeks
        try {
            File nm = new File(d, ".nomedia");
            if (!nm.exists()) nm.createNewFile();
        } catch (Exception ignored1) {}
        return d;
    }

    public static boolean isZipName(String name) {
        return name != null && name.toLowerCase(Locale.US).endsWith(".zip");
    }

    /** Enqueue unduhan http(s). Magnet langsung ke torrent engine (tanpa DownloadManager). */
    public static void enqueue(Context ctx, String url, String userAgent, String contentDisposition,
                               String mime, File comicDir, Callback cb) {
        if (url == null) {
            if (cb != null) cb.onError("URL kosong");
            return;
        }
        String u = url.trim();
        try {
            // magnet: langsung torrent
            if (TorrentEngine.isMagnetLink(u)) {
                downloadTorrentContent(ctx, u, null, comicDir, cb);
                return;
            }
            String guess = URLUtil.guessFileName(u, contentDisposition, mime);
            if (guess == null || guess.isEmpty()) guess = "download";
            guess = sanitize(guess);
            boolean torrentFile = u.toLowerCase(Locale.US).contains(".torrent")
                    || "application/x-bittorrent".equalsIgnoreCase(mime);
            File tmp = tmpDir(comicDir);
            File dst = uniqueFile(tmp, guess);
            DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
            DownloadManager.Request r = new DownloadManager.Request(Uri.parse(u));
            r.setTitle(guess);
            r.setDestinationUri(Uri.fromFile(dst));
            r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            if (userAgent != null) r.addRequestHeader("User-Agent", userAgent);
            try {
                String cookie = CookieManager.getInstance().getCookie(u);
                if (cookie != null) r.addRequestHeader("Cookie", cookie);
            } catch (Exception ignored2) {}
            r.setAllowedOverMetered(true);
            r.setAllowedOverRoaming(true);
            long id = dm.enqueue(r);
            Pending p = new Pending();
            p.url = u; p.fileName = guess; p.tmpFile = dst; p.comicDir = comicDir; p.cb = cb;
            p.isTorrentFile = torrentFile || isZipName(guess) || guess.toLowerCase(Locale.US).endsWith(".torrent");
            synchronized (pending) { pending.put(id, p); }
            // TEPAT: unduhan http pun tercatat (progres/pause/cancel/retry di sheet).
            Item hit = new Item();
            hit.key = "dm:" + id;
            hit.name = guess;
            hit.kind = "http";
            hit.status = "running";
            hit.total = -1;
            hit.dmId = id;
            hit.url = u;
            hit.userAgent = userAgent;
            hit.disposition = contentDisposition;
            hit.mime = mime;
            hit.comicPath = comicDir.getAbsolutePath();
            synchronized (items) { items.add(0, hit); if (items.size() > 30) items.remove(items.size() - 1); }
            emit();
            DownloadService.ensureRunning(ctx);
            pollDm(ctx, id);
        } catch (Exception e) {
            if (cb != null) cb.onError(e.getMessage());
        }
    }

    /** Unduh langsung ke drawer pilihan (long-press browser). Zip tetap di-unzip + dihapus. */
    public static void enqueueToDrawer(Context ctx, String url, String userAgent, File drawer, Callback cb) {
        if (url == null || drawer == null) {
            if (cb != null) cb.onError("URL/drawer kosong");
            return;
        }
        try {
            if (TorrentEngine.isMagnetLink(url.trim())) {
                // torrent ke comicDir (engine buat sub-laci sendiri), bukan paksa ke drawer
                enqueue(ctx, url, userAgent, null, null, drawer.getParentFile(), cb);
                return;
            }
            String guess = URLUtil.guessFileName(url, null, null);
            if (guess == null || guess.isEmpty()) guess = "image";
            guess = sanitize(guess);
            File tmp = tmpDir(drawer.getParentFile() != null ? drawer.getParentFile() : drawer);
            File dst = uniqueFile(tmp, guess);
            DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
            DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
            r.setTitle(guess);
            r.setDestinationUri(Uri.fromFile(dst));
            r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            if (userAgent != null) r.addRequestHeader("User-Agent", userAgent);
            try {
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null) r.addRequestHeader("Cookie", cookie);
            } catch (Exception ignored3) {}
            long id = dm.enqueue(r);
            // bungkus pending khusus: tandai target drawer
            Pending p = new Pending();
            p.url = url; p.fileName = guess; p.tmpFile = dst;
            p.comicDir = drawer.getParentFile() != null ? drawer.getParentFile() : drawer;
            p.cb = new Callback() {
                @Override public void onDone(File autoDrawer) {
                    try {
                        // pindahkan hasil ke drawer pilihan bila berupa file tunggal
                        // (zip sudah jadi drawer sendiri -> pindahkan isinya bila beda)
                        if (autoDrawer != null && !autoDrawer.getCanonicalPath().equals(drawer.getCanonicalPath())) {
                            if (autoDrawer.isDirectory() && drawer.isDirectory()) {
                                // gabung: pindahkan isi auto -> drawer
                                File[] fs = autoDrawer.listFiles();
                                if (fs != null) for (File f : fs) {
                                    File t = uniqueFile(drawer, f.getName());
                                    f.renameTo(t);
                                }
                                deleteRecursive(autoDrawer);
                                if (cb != null) cb.onDone(drawer);
                            } else if (autoDrawer.isFile()) {
                                File t = uniqueFile(drawer, autoDrawer.getName());
                                autoDrawer.renameTo(t);
                                if (cb != null) cb.onDone(drawer);
                            } else {
                                if (cb != null) cb.onDone(autoDrawer);
                            }
                        } else {
                            if (cb != null) cb.onDone(drawer);
                        }
                    } catch (Exception e) {
                        if (cb != null) cb.onDone(autoDrawer);
                    }
                }
                @Override public void onError(String msg) { if (cb != null) cb.onError(msg); }
            };
            p.isTorrentFile = false;
            // simpan drawer target di nama? pakai map terpisah via final
            synchronized (pending) { pending.put(id, p); }
            // TEPAT: unduhan http ke drawer pun tercatat di sheet.
            Item hit2 = new Item();
            hit2.key = "dm:" + id;
            hit2.name = guess;
            hit2.kind = "http";
            hit2.status = "running";
            hit2.total = -1;
            hit2.dmId = id;
            hit2.url = url;
            hit2.userAgent = userAgent;
            hit2.comicPath = (drawer.getParentFile() != null ? drawer.getParentFile() : drawer).getAbsolutePath();
            synchronized (items) { items.add(0, hit2); if (items.size() > 30) items.remove(items.size() - 1); }
            emit();
            DownloadService.ensureRunning(ctx);
            pollDm(ctx, id);
            // tandai target: simpan di tag file .target (sederhana, tepat)
            try {
                File tag = new File(dst.getAbsolutePath() + ".target");
                FileOutputStream fo = new FileOutputStream(tag);
                try { fo.write(drawer.getCanonicalPath().getBytes("UTF-8")); } finally { try { fo.close(); } catch (Exception ignored4) {} }
            } catch (Exception ignored5) {}
        } catch (Exception e) {
            if (cb != null) cb.onError(String.valueOf(e.getMessage()));
        }
    }

    private static void deleteRecursive(File f) {
        try {
            if (f == null || !f.exists()) return;
            if (f.isDirectory()) {
                File[] subs = f.listFiles();
                if (subs != null) for (File c : subs) deleteRecursive(c);
            }
            f.delete();
        } catch (Exception ignored6) {}
    }

    /** Dipanggil dari BroadcastReceiver ACTION_DOWNLOAD_COMPLETE. True bila id milik kita. */
    public static boolean onDownloadComplete(Context ctx, long downloadId) {
        Pending p;
        synchronized (pending) { p = pending.remove(downloadId); }
        if (p == null) return false;
        // bila ada .target (enqueueToDrawer), alihkan comicDir ke drawer target
        File targetDrawer = null;
        try {
            File tag = new File(p.tmpFile.getAbsolutePath() + ".target");
            if (tag.exists()) {
                byte[] b = readAll(tag);
                String tp = new String(b, "UTF-8").trim();
                if (!tp.isEmpty()) targetDrawer = new File(tp);
                try { tag.delete(); } catch (Exception ignored7) {}
            }
        } catch (Exception ignored8) {}
        try {
            File f = p.tmpFile;
            if (!f.exists()) {
                // DownloadManager kadang pindah (scoped storage): coba query
                markDmFinished(downloadId, false, "File tidak ketemu: " + f.getName());
                if (p.cb != null) p.cb.onError("File tidak ketemu: " + f.getName());
                return true;
            }
            String low = f.getName().toLowerCase(Locale.US);
            if (low.endsWith(".torrent")) {
                // file .torrent -> isi via engine, lalu hapus sumber
                byte[] data = readAll(f);
                try { f.delete(); } catch (Exception ignored9) {}
                downloadTorrentContent(ctx, p.url, data, p.comicDir, p.cb);
                markDmFinished(downloadId, true, "Lanjut via torrent");
                return true;
            }
            if (low.endsWith(".zip")) {
                File drawer = unzipToDrawer(f, p.comicDir);
                try { f.delete(); } catch (Exception ignored10) {}
                markDmFinished(downloadId, true, null);
                if (p.cb != null) p.cb.onDone(drawer);
                return true;
            }
            // bila target drawer eksplisit (browser long-press): langsung taruh di sana
            if (targetDrawer != null && targetDrawer.isDirectory()) {
                String n = f.getName();
                File dst = uniqueFile(targetDrawer, n);
                if (!f.renameTo(dst)) {
                    FileInputStream in = new FileInputStream(f);
                    try {
                        FileOutputStream out = new FileOutputStream(dst);
                        try {
                            byte[] buf = new byte[32768];
                            int nn;
                            while ((nn = in.read(buf)) > 0) out.write(buf, 0, nn);
                        } finally { try { out.close(); } catch (Exception ignored11) {} }
                    } finally { try { in.close(); } catch (Exception ignored12) {} }
                    try { f.delete(); } catch (Exception ignored13) {}
                }
                if (p.cb != null) p.cb.onDone(targetDrawer);
                markDmFinished(downloadId, true, null);
                return true;
            }
            // file tunggal -> bungkus ke laci agar tidak diabaikan gallery
            File drawer = wrapSingleToDrawer(f, p.comicDir);
            try {
                Item it = findByDm(downloadId);
                if (it != null) { it.status = "done"; if (it.total < 0) it.total = it.done; emit(); }
            } catch (Exception ignored14) {}
            if (p.cb != null) p.cb.onDone(drawer);
            return true;
        } catch (Exception e) {
            markDmFinished(downloadId, false, String.valueOf(e.getMessage()));
            if (p.cb != null) p.cb.onError(e.getMessage());
            return true;
        }
    }

    /** TEPAT: tiap hasil DM menutup Item-nya (sukses/gagal jelas di sheet, bukan "running" selamanya). */
    private static void markDmFinished(long dmId, boolean ok, String note) {
        try {
            Item it = findByDm(dmId);
            if (it == null) return;
            it.status = ok ? "done" : "error";
            if (ok && it.total < 0) it.total = it.done;
            if (note != null) it.note = note;
            emit();
        } catch (Exception ignoredF) {}
    }

    public static void saveBlobBase64(Context ctx, String fileName, String base64, File comicDir, Callback cb) {
        Item bit = new Item();
        try {
            byte[] data;
            try {
                data = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
            } catch (OutOfMemoryError oom) {
                if (cb != null) cb.onError("Blob terlalu besar untuk RAM, batal aman.");
                return;
            }
            bit.key = "blob:" + System.currentTimeMillis();
            bit.name = sanitize(fileName == null || fileName.isEmpty() ? "blob" : fileName);
            bit.kind = "blob";
            bit.status = "running";
            bit.total = data.length;
            bit.done = 0;
            // Tanpa clone (2x RAM): simpan referensi saja, dan hanya bila kecil.
            // Blob besar tidak dipertahankan agar retry tidak menahan puluhan MB.
            if (data.length <= 8 * 1024 * 1024) bit.blobData = data;
            else { bit.blobData = null; bit.note = "Besar: tidak disimpan di memori"; }
            bit.comicPath = comicDir.getAbsolutePath();
            synchronized (items) { items.add(0, bit); if (items.size() > 30) items.remove(items.size() - 1); }
            emit();
            DownloadService.ensureRunning(ctx);
            String name = sanitize(fileName == null || fileName.isEmpty() ? "blob" : fileName);
            File tmp = new File(tmpDir(comicDir), name);
            tmp = uniqueFile(tmp.getParentFile(), tmp.getName());
            FileOutputStream out = new FileOutputStream(tmp);
            try { out.write(data); } finally { try { out.close(); } catch (Exception ignored16) {} }
            if (name.toLowerCase(Locale.US).endsWith(".zip")) {
                File drawer = unzipToDrawer(tmp, comicDir);
                try { tmp.delete(); } catch (Exception ignored17) {}
                if (cb != null) cb.onDone(drawer);
            } else {
                File drawer = wrapSingleToDrawer(tmp, comicDir);
                if (cb != null) cb.onDone(drawer);
            }
        } catch (Exception e) {
            if (cb != null) cb.onError(e.getMessage());
        }
    }

    // ---- Progress + notifikasi + pause/cancel (tepat, tanpa hemat) ----
    public static class Item {
        public String key = "";
        public String name = "";
        public String kind = "http"; // http | torrent | blob
        public long done = 0;
        public long total = -1;
        public String status = "running"; // running | paused | done | error | canceled
        public long dmId = -1;
        public String note = "";
        // retry tepat (termasuk url sekali pakai -> user ambil ulang bila 403/404/410)
        public String url = "";
        public String userAgent = "";
        public String disposition = "";
        public String mime = "";
        public String comicPath = "";
        public byte[] blobData;
    }

    public static boolean hasActive() {
        synchronized (items) {
            for (Item it : items) {
                if ("running".equals(it.status) || "paused".equals(it.status)) return true;
            }
        }
        return false;
    }

    /** Unduh ulang: jaringan putus / file hilang / url sekali pakai (coba url sama, gagal -> ambil ulang dari halaman). */
    public static void retryItem(Context ctx, Item it) {
        if (it == null) return;
        try {
            File comicDir = it.comicPath == null || it.comicPath.isEmpty()
                    ? new File(android.os.Environment.getExternalStoragePublicDirectory(
                            android.os.Environment.DIRECTORY_DOWNLOADS), "N_Comic")
                    : new File(it.comicPath);
            if ("torrent".equals(it.kind)) {
                it.status = "running";
                emit();
                DownloadService.ensureRunning(ctx);
                downloadTorrentContent(ctx, it.url, null, comicDir, new Callback() {
                    @Override public void onDone(File drawer) {}
                    @Override public void onError(String msg) {
                        it.status = "error";
                        it.note = msg == null ? "" : msg;
                        emit();
                    }
                });
                return;
            }
            if ("blob".equals(it.kind) && it.blobData == null) {
                it.status = "error";
                it.note = "Data blob sudah dibuang (hemat RAM). Unduh ulang dari halaman.";
                emit();
                return;
            }
            if ("blob".equals(it.kind)) {
                it.status = "running";
                emit();
                DownloadService.ensureRunning(ctx);
                saveBlobBase64(ctx, it.name, android.util.Base64.encodeToString(it.blobData, android.util.Base64.DEFAULT),
                        comicDir, new Callback() {
                            @Override public void onDone(File drawer) {
                                it.status = "done";
                                emit();
                            }
                            @Override public void onError(String msg) {
                                it.status = "error";
                                it.note = msg == null ? "" : msg;
                                emit();
                            }
                        });
                return;
            }
            // http biasa: enqueue ulang url sama (single-use yang kadaluarsa bakal 403/404 -> note jelas)
            it.status = "running";
            it.note = "";
            emit();
            DownloadService.ensureRunning(ctx);
            enqueue(ctx, it.url, it.userAgent, it.disposition, it.mime, comicDir, new Callback() {
                @Override public void onDone(File drawer) {}
                @Override public void onError(String msg) {
                    it.status = "error";
                    it.note = msg == null ? "" : msg;
                    emit();
                }
            });
        } catch (Exception e) {
            it.status = "error";
            it.note = String.valueOf(e.getMessage());
            emit();
        }
    }

    public interface Observer { void onChanged(); }

    private static final java.util.List<Item> items = new java.util.ArrayList<>();
    private static final java.util.Set<Observer> observers = new java.util.HashSet<>();
    private static final java.util.Map<String, TorrentCtl> torrents = new java.util.HashMap<>();

    private static class TorrentCtl {
        volatile boolean cancelled = false;
        volatile boolean paused = false;
    }

    public static void addObserver(Observer o) { synchronized (observers) { observers.add(o); } }
    public static void removeObserver(Observer o) { synchronized (observers) { observers.remove(o); } }

    public static java.util.List<Item> snapshot() {
        synchronized (items) { return new java.util.ArrayList<>(items); }
    }

    private static android.os.Handler mainHandler() {
        try { return new android.os.Handler(android.os.Looper.getMainLooper()); } catch (Exception e) { return null; }
    }

    private static void emit() {
        android.os.Handler h = mainHandler();
        java.util.Set<Observer> copy;
        synchronized (observers) { copy = new java.util.HashSet<>(observers); }
        if (h != null) {
            h.post(() -> { for (Observer o : copy) { try { o.onChanged(); } catch (Exception ignored18) {} } });
        } else {
            for (Observer o : copy) { try { o.onChanged(); } catch (Exception ignored19) {} }
        }
    }

    private static Item findByDm(long dmId) {
        synchronized (items) {
            for (Item it : items) if (it.dmId == dmId) return it;
        }
        return null;
    }

    private static void pollDm(Context ctx, long dmId) {
        new Thread(() -> {
            try {
                DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
                boolean alive = true;
                while (alive) {
                    try { Thread.sleep(600); } catch (Exception ignored20) { break; }
                    Item it = findByDm(dmId);
                    if (it == null) break;
                    if (!"running".equals(it.status)) {
                        // paused via cancel-resume tidak didukung DM: pause = stop polling, status tetap paused
                        if ("canceled".equals(it.status) || "done".equals(it.status) || "error".equals(it.status)) break;
                        continue;
                    }
                    try {
                        android.database.Cursor c = dm.query(new DownloadManager.Query().setFilterById(dmId));
                        try {
                            if (c != null && c.moveToFirst()) {
                                int bi = c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR);
                                int ti = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES);
                                int si = c.getColumnIndex(DownloadManager.COLUMN_STATUS);
                                int ri = c.getColumnIndex(DownloadManager.COLUMN_REASON);
                                long done = bi >= 0 ? c.getLong(bi) : it.done;
                                long total = ti >= 0 ? c.getLong(ti) : it.total;
                                int st = si >= 0 ? c.getInt(si) : -1;
                                int reason = ri >= 0 ? c.getInt(ri) : -1;
                                it.done = done;
                                if (total > 0) it.total = total;
                                if (st == DownloadManager.STATUS_PAUSED) it.status = "paused";
                                if (st == DownloadManager.STATUS_FAILED) {
                                    it.status = "error";
                                    // 404/410/403 ~ url sekali pakai / hilang di jaringan
                                    if (reason == 404 || reason == 410 || reason == 403) {
                                        it.note = "URL sekali pakai/kadaluarsa (" + reason + "). Ambil ulang dari halaman.";
                                    } else {
                                        it.note = "Gagal jaringan (" + reason + "). Bisa coba lagi.";
                                    }
                                }
                                emit();
                                if (st == DownloadManager.STATUS_SUCCESSFUL
                                        || st == DownloadManager.STATUS_FAILED) break;
                            } else {
                                break;
                            }
                        } finally { try { if (c != null) c.close(); } catch (Exception ignored21) {} }
                    } catch (Exception ignored22) { break; }
                }
            } catch (Exception ignored23) {}
        }).start();
    }

    /** Pause: torrent = tahan; http-DM = tidak didukung presisi -> batal + tandai paused agar resume = enqueue ulang. */
    public static void pauseItem(Context ctx, Item it) {
        if (it == null) return;
        try {
            if ("torrent".equals(it.kind)) {
                TorrentCtl ctl;
                synchronized (torrents) { ctl = torrents.get(it.key); }
                if (ctl != null) { ctl.paused = true; it.status = "paused"; emit(); updateTorrentNotif(ctx, it); }
            } else if (it.dmId >= 0) {
                // DownloadManager publik tidak ada pause tepat: tahan polling + tandai paused.
                // Resume = lanjut polling (unduhan sistem tetap jalan, tepat tanpa putus).
                it.status = "paused";
                emit();
            }
        } catch (Exception ignored24) {}
    }

    public static void resumeItem(Context ctx, Item it) {
        if (it == null) return;
        try {
            if ("torrent".equals(it.kind)) {
                TorrentCtl ctl;
                synchronized (torrents) { ctl = torrents.get(it.key); }
                if (ctl != null) {
                    synchronized (ctl) { ctl.paused = false; ctl.notifyAll(); }
                    it.status = "running";
                    emit();
                    updateTorrentNotif(ctx, it);
                }
            } else if (it.dmId >= 0) {
                it.status = "running";
                emit();
            }
        } catch (Exception ignored25) {}
    }

    public static void cancelItem(Context ctx, Item it) {
        if (it == null) return;
        try {
            if ("torrent".equals(it.kind)) {
                TorrentCtl ctl;
                synchronized (torrents) { ctl = torrents.get(it.key); }
                if (ctl != null) { ctl.cancelled = true; synchronized (ctl) { ctl.notifyAll(); } }
                it.status = "canceled";
                emit();
                cancelTorrentNotif(ctx, it);
            } else if (it.dmId >= 0) {
                try {
                    DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
                    dm.remove(it.dmId);
                } catch (Exception ignored26) {}
                it.status = "canceled";
                emit();
            }
        } catch (Exception ignored27) {}
    }

    private static String notifChannel(Context ctx) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                android.app.NotificationManager nm = (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                android.app.NotificationChannel ch = new android.app.NotificationChannel(
                        "komik_dl", "Unduhan", android.app.NotificationManager.IMPORTANCE_LOW);
                try { nm.createNotificationChannel(ch); } catch (Exception ignored28) {}
            }
        } catch (Exception ignored29) {}
        return "komik_dl";
    }

    private static void updateTorrentNotif(Context ctx, Item it) {
        try {
            String ch = notifChannel(ctx);
            int pct = it.total > 0 ? (int) (it.done * 100 / it.total) : -1;
            android.app.Notification.Builder b;
            if (android.os.Build.VERSION.SDK_INT >= 26) b = new android.app.Notification.Builder(ctx, ch);
            else b = new android.app.Notification.Builder(ctx);
            b.setContentTitle(it.name)
             .setContentText("paused".equals(it.status) ? "Jeda" : (pct >= 0 ? pct + "%" : it.done + "B"))
             .setSmallIcon(android.R.drawable.stat_sys_download);
            if (pct >= 0) b.setProgress(100, pct, false);
            else b.setProgress(0, 0, true);
            android.app.NotificationManager nm = (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            try { nm.notify(("torrent:" + it.key).hashCode(), b.build()); } catch (Exception ignored30) {}
        } catch (Exception ignored31) {}
    }

    private static void cancelTorrentNotif(Context ctx, Item it) {
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            nm.cancel(("torrent:" + it.key).hashCode());
        } catch (Exception ignored32) {}
    }

    private static void doneTorrentNotif(Context ctx, Item it) {
        try {
            String ch = notifChannel(ctx);
            android.app.Notification.Builder b;
            if (android.os.Build.VERSION.SDK_INT >= 26) b = new android.app.Notification.Builder(ctx, ch);
            else b = new android.app.Notification.Builder(ctx);
            b.setContentTitle("Selesai: " + it.name)
             .setContentText("Tersimpan di laci")
             .setSmallIcon(android.R.drawable.stat_sys_download_done)
             .setProgress(0, 0, false);
            android.app.NotificationManager nm = (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            try { nm.notify(("torrent:" + it.key).hashCode(), b.build()); } catch (Exception ignored33) {}
        } catch (Exception ignored34) {}
    }

    private static byte[] readAll(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally { try { in.close(); } catch (Exception ignored35) {} }
    }

    /** Aturan laci zip: ada folder di dalam -> ambil apa adanya; langsung file -> buatkan folder bernama zip. */
    public static File unzipToDrawer(File zipFile, File comicDir) throws Exception {
        ZipFile zf = new ZipFile(zipFile);
        try {
            boolean hasFolder = false;
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (n.startsWith("__MACOSX/") || n.contains(".DS_Store")) continue;
                if (e.isDirectory() || n.contains("/")) { hasFolder = true; break; }
            }
            File targetRoot;
            if (hasFolder) {
                targetRoot = comicDir;
            } else {
                String base = zipFile.getName();
                int dot = base.lastIndexOf('.');
                if (dot > 0) base = base.substring(0, dot);
                targetRoot = uniqueDir(comicDir, base);
                targetRoot.mkdirs();
            }
            en = zf.entries();
            File firstTop = null;
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (n.startsWith("__MACOSX/") || n.contains(".DS_Store")) continue;
                // cegah traversal
                if (n.contains("..")) continue;
                while (n.startsWith("/")) n = n.substring(1);
                if (n.isEmpty()) continue;
                File out = new File(targetRoot, n);
                // pastikan tetap di dalam targetRoot
                if (!out.getCanonicalPath().startsWith(targetRoot.getCanonicalPath())) continue;
                if (e.isDirectory()) {
                    out.mkdirs();
                    if (firstTop == null) firstTop = out;
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                InputStream in = new BufferedInputStream(zf.getInputStream(e));
                try {
                    FileOutputStream fout = new FileOutputStream(out);
                    try {
                        BufferedOutputStream bout = new BufferedOutputStream(fout);
                        try {
                            byte[] buf = new byte[32768];
                            int r;
                            while ((r = in.read(buf)) > 0) bout.write(buf, 0, r);
                            bout.flush();
                        } finally { try { bout.close(); } catch (Exception ignored36) {} }
                    } finally { try { fout.close(); } catch (Exception ignored37) {} }
                } finally { try { in.close(); } catch (Exception ignored38) {} }
                if (firstTop == null && out.getParentFile() != null) {
                    // untuk kasus ber-folder, catat top folder pertama sebagai drawer
                    try {
                        String rel = targetRoot.toURI().relativize(out.getParentFile().toURI()).getPath();
                        int slash = rel.indexOf('/');
                        if (slash > 0) firstTop = new File(targetRoot, rel.substring(0, slash));
                        else if (hasFolder) firstTop = out.getParentFile();
                    } catch (Exception ignored39) {}
                }
            }
            if (hasFolder) {
                return firstTop != null ? firstTop : comicDir;
            }
            return targetRoot;
        } finally {
            try { zf.close(); } catch (Exception ignored40) {}
        }
    }

    private static File wrapSingleToDrawer(File tmpFile, File comicDir) throws Exception {
        String name = tmpFile.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        File drawer = uniqueDir(comicDir, base);
        drawer.mkdirs();
        File dst = uniqueFile(drawer, name);
        // pindah (rename, fallback copy)
        if (!tmpFile.renameTo(dst)) {
            FileInputStream in = new FileInputStream(tmpFile);
            try {
                FileOutputStream out = new FileOutputStream(dst);
                try {
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                } finally { try { out.close(); } catch (Exception ignored41) {} }
            } finally { try { in.close(); } catch (Exception ignored42) {} }
            try { tmpFile.delete(); } catch (Exception ignored43) {}
        }
        return drawer;
    }

    private static void downloadTorrentContent(Context ctx, String input, byte[] preTorrent,
                                               File comicDir, Callback cb) {
        final String tkey = "t:" + System.currentTimeMillis() + ":" + (input == null ? "" : input.hashCode());
        final Item tit = new Item();
        tit.key = tkey;
        tit.name = input != null && input.startsWith("magnet:") ? "torrent" : "torrent";
        tit.kind = "torrent";
        tit.status = "running";
        tit.url = input == null ? "" : input;
        tit.comicPath = comicDir.getAbsolutePath();
        synchronized (items) { items.add(0, tit); if (items.size() > 30) items.remove(items.size() - 1); }
        final TorrentCtl ctl = new TorrentCtl();
        synchronized (torrents) { torrents.put(tkey, ctl); }
        emit();
        updateTorrentNotif(ctx, tit);
        new Thread(() -> {
            try {
                TorrentEngine.Result r = TorrentEngine.downloadAuto(input, preTorrent, comicDir,
                        new TorrentEngine.Listener() {
                            @Override public boolean isCancelled() { return ctl.cancelled; }
                            @Override public void waitIfPaused() throws TorrentEngine.Cancelled {
                                synchronized (ctl) {
                                    while (ctl.paused && !ctl.cancelled) {
                                        try { ctl.wait(300); } catch (Exception ignored44) {}
                                    }
                                }
                                if (ctl.cancelled) throw new TorrentEngine.Cancelled();
                            }
                            @Override public void onStarted(String name, String savePath, long total) {
                                tit.name = name == null || name.isEmpty() ? tit.name : name;
                                tit.total = total;
                                emit();
                                updateTorrentNotif(ctx, tit);
                            }
                            @Override public void onProgress(long done, long total) {
                                tit.done = done;
                                tit.total = total;
                                emit();
                                updateTorrentNotif(ctx, tit);
                            }
                        });
                File drawer = r != null && r.savePath != null && !r.savePath.isEmpty()
                        ? new File(r.savePath) : comicDir;
                if (cb != null) {
                    tit.status = "done";
                emit();
                doneTorrentNotif(ctx, tit);
                try { synchronized (torrents) { torrents.remove(tkey); } } catch (Exception ignored45) {}
                File d = drawer;
                    try { ((android.app.Activity) ctx).runOnUiThread(() -> cb.onDone(d)); } catch (Exception ignored46) {}
                }
            } catch (Exception e) {
                tit.status = "canceled";
                emit();
                cancelTorrentNotif(ctx, tit);
                if (cb != null) {
                    String msg = String.valueOf(e.getMessage());
                    try { ((android.app.Activity) ctx).runOnUiThread(() -> cb.onError(msg)); } catch (Exception ignored47) {}
                }
            }
        }).start();
    }
}
