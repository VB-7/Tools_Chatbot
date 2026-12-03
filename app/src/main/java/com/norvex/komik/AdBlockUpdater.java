package com.norvex.komik;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Update AdBlock otomatis di background. User tidak mengatur apapun.
 * Default: 25 sumber nyala, mode Auto (hormat Expires, fallback Harian).
 * Urutan = prioritas (riset isi 2026-12-03): ABPindo dulu (target Indonesia),
 * lalu general, kosmetik utama lebih awal (jatah kosmetik per sumber kecil),
 * hosts, privasi/malware, anti-adblock, regional, raksasa generik (OISD)
 * paling akhir sebagai backfill. UBOAnnoyances DIBUANG (isinya cuma
 * !#include, 0 aturan; liputan setara via Fanboy+AdGuard Annoyances).
 */
public final class AdBlockUpdater {

    private AdBlockUpdater() {}

    public static final List<String> SOURCES = Arrays.asList(
            "https://raw.githubusercontent.com/ABPindo/indonesianadblockrules/master/subscriptions/abpindo.txt",
            "https://easylist.to/easylist/easylist.txt",
            "https://easylist.to/easylist/easyprivacy.txt",
            "https://filters.adtidy.org/extension/ublock/filters/2_without_easylist.txt",
            "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters.txt",
            "https://filters.adtidy.org/extension/ublock/filters/14.txt",
            "https://secure.fanboy.co.nz/fanboy-annoyance.txt",
            "https://secure.fanboy.co.nz/fanboy-cookiemonster.txt",
            "https://raw.githubusercontent.com/bogachenko/fuckfuckadblock/master/fuckfuckadblock.txt",
            "https://secure.fanboy.co.nz/fanboy-indian.txt",
            "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/unbreak.txt",
            "https://filters.adtidy.org/extension/ublock/filters/11.txt",
            "https://raw.githubusercontent.com/reek/anti-adblock-killer/master/anti-adblock-killer-filters.txt",
            "https://easylist-downloads.adblockplus.org/antiadblockfilters.txt",
            "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/badware.txt",
            "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/privacy.txt",
            "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/resource-abuse.txt",
            "https://malware-filter.gitlab.io/malware-filter/urlhaus-filter-online.txt",
            "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=1&mimetype=plaintext",
            "https://pgl.yoyo.org/as/serverlist.php?hostformat=nohtml&showintro=0&mimetype=plaintext",
            "https://badmojr.github.io/1Hosts/Lite/hosts.txt",
            "https://filters.adtidy.org/windows/filters/13.txt?id=13",
            "https://filters.adtidy.org/windows/filters/1.txt?id=1",
            "https://easylist-downloads.adblockplus.org/easylistgermany.txt",
            "https://abp.oisd.nl"
    );

    private static File cacheDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "adblock_cache");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("adblock_auto", Context.MODE_PRIVATE);
    }

    private static long parseExpiresToMs(String header) {
        // "! Expires: 1 day / 4 days / 12 hours" -> ms. Gagal -> Harian.
        try {
            String h = header.toLowerCase(Locale.US);
            long day = 24L * 3600 * 1000;
            if (h.contains("hour")) {
                long n = firstNumber(h, 12);
                return n * 3600 * 1000;
            }
            long n = firstNumber(h, 1);
            if (h.contains("day")) return n * day;
            return day;
        } catch (Exception e) {
            return 24L * 3600 * 1000;
        }
    }

    private static long firstNumber(String s, long def) {
        try {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c >= '0' && c <= '9') b.append(c);
                else if (b.length() > 0) break;
            }
            if (b.length() == 0) return def;
            return Long.parseLong(b.toString());
        } catch (Exception e) {
            return def;
        }
    }

    private static byte[] fetch(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "Komik/1.0");
        c.setInstanceFollowRedirects(true);
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
        InputStream in = c.getInputStream();
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[32768];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 4 * 1024 * 1024) break; // cap 4MB per list (hemat RAM)
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally { try { in.close(); } catch (Exception ignored1) {} }
    }

    /** Jalankan sekali di background saat app start. Silent total. */
    public static void refreshInBackground(Context ctx, AdBlockEngine engine, Runnable onDone) {
        new Thread(() -> {
            try {
                // Mulai bersih: tanpa ini refresh kedua menumpuk duplikat di list (bukan Set).
                try { engine.clear(); engine.addDefaults(); } catch (Exception ignoredC) {}
                File dir = cacheDir(ctx);
                SharedPreferences sp = prefs(ctx);
                long now = System.currentTimeMillis();
                boolean changed = false;
                for (int i = 0; i < SOURCES.size(); i++) {
                    String url = SOURCES.get(i);
                    String key = "next2_" + i;
                    long next = sp.getLong(key, 0);
                    File cf = new File(dir, "list2_" + i + ".txt");
                    byte[] data = null;
                    boolean useCache = cf.exists() && now < next;
                    if (useCache) {
                        try {
                            FileInputStream fin = new FileInputStream(cf);
                            try {
                                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                                byte[] buf = new byte[32768];
                                int n;
                                while ((n = fin.read(buf)) > 0) bos.write(buf, 0, n);
                                data = bos.toByteArray();
                            } finally { try { fin.close(); } catch (Exception ignored2) {} }
                        } catch (Exception ignored3) { data = null; useCache = false; }
                    }
                    if (!useCache) {
                        try {
                            data = fetch(url);
                            try {
                                FileOutputStream fout = new FileOutputStream(cf);
                                try { fout.write(data); } finally { try { fout.close(); } catch (Exception ignored4) {} }
                            } catch (Exception ignored5) {}
                            // Expires dari isi file, fallback Harian
                            String txt = new String(data, "UTF-8");
                            String exp = "";
                            for (String line : txt.split("\r?\n", 200)) {
                                if (line.startsWith("!")) {
                                    String low = line.toLowerCase(Locale.US);
                                    if (low.contains("expires")) { exp = line; break; }
                                } else break;
                            }
                            long ttl = exp.isEmpty() ? 24L * 3600 * 1000 : parseExpiresToMs(exp);
                            sp.edit().putLong(key, now + ttl).apply();
                            changed = true;
                        } catch (Exception ignored6) {
                            // gagal -> pakai cache lama bila ada
                            if (cf.exists() && data == null) {
                                try {
                                    FileInputStream fin = new FileInputStream(cf);
                                    try {
                                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                                        byte[] buf = new byte[32768];
                                        int n;
                                        while ((n = fin.read(buf)) > 0) bos.write(buf, 0, n);
                                        data = bos.toByteArray();
                                    } finally { try { fin.close(); } catch (Exception ignored7) {} }
                                } catch (Exception ignored8) {}
                            }
                        }
                    }
                    if (data == null) continue;
                    if (engine.full()) break; // ember penuh: sisa sumber dilewati (hemat RAM)
                    engine.startSource(); // jatah adil per sumber mulai di sini
                    try {
                        String txt = new String(data, "UTF-8");
                        // parse per-baris tanpa split boros (hemat transient RAM)
                        int pos = 0, checked = 0;
                        int end = txt.length();
                        while (pos < end) {
                            int nl = txt.indexOf('\n', pos);
                            String line;
                            if (nl < 0) { line = txt.substring(pos); pos = end; }
                            else { line = txt.substring(pos, nl); pos = nl + 1; }
                            if (line.length() <= 4096) engine.addLine(line);
                            if ((++checked & 1023) == 0 && engine.full()) break;
                        }
                    } catch (Exception ignored9) {}
                }
            } catch (Exception ignored10) {
            } finally {
                if (onDone != null) {
                    try { onDone.run(); } catch (Exception ignored11) {}
                }
            }
        }).start();
    }
}
