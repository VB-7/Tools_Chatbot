package com.norvex.komik;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mesin AdBlock tepat (bukan hemat):
 * - 4 ember terpisah: host, network rule, whitelist, cosmetic.
 * - Urutan cek: whitelist dulu, baru host/rule (cegah false-positive).
 * - Hormat komentar, header list, hosts-file, domain polos, ABP penuh termasuk $options.
 * - Cosmetic scoped per-domain + global, siap injeksi.
 */
public class AdBlockEngine {

    public static class NetworkRule {
        public final String raw;
        public final String host;      // host inti ("" bila regex murni)
        public final String pattern;   // pola sebelum $
        public final String options;   // sesudah $
        public final Set<String> domains = new HashSet<>();
        public final Set<String> notDomains = new HashSet<>();
        public boolean thirdParty = false;
        public boolean notThirdParty = false;
        transient java.util.regex.Pattern compiled = null; // cache regex, dibuat sekali

        NetworkRule(String raw, String host, String pattern, String options) {
            this.raw = raw;
            this.host = host;
            this.pattern = pattern;
            this.options = options;
        }
    }

    public static class Cosmetic {
        public final String raw;
        public final String domain;    // "" = global
        public final String selector;
        public final boolean exception; // #@# (jangan sembunyikan)

        Cosmetic(String raw, String domain, String selector, boolean exception) {
            this.raw = raw;
            this.domain = domain;
            this.selector = selector;
            this.exception = exception;
        }
    }

    public final Set<String> hosts = new HashSet<>();
    public final List<NetworkRule> rules = new ArrayList<>();
    public final List<NetworkRule> whitelist = new ArrayList<>();
    public final List<Cosmetic> cosmetics = new ArrayList<>();
    public String expiresHeader = "";

    private static final Pattern HOSTS_FILE = Pattern.compile("^\\s*(0\\.0\\.0\\.0|127\\.0\\.0\\.1|::1)\\s+([^\\s#]+)");
    private static final Pattern PLAIN_DOMAIN = Pattern.compile("^[a-z0-9]([a-z0-9\\-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9\\-]*[a-z0-9])?)+$");

    // Batas anti-OOM: ratusan ribu baris di HP kentang.
    private static final int MAX_RULES = 60000;
    private static final int MAX_HOSTS = 40000;
    private static final int MAX_COSMETICS = 6000;
    private static final int MAX_SELECTORS_PER_PAGE = 1200; // selaras injeksi 6 chunk x 200
    // Jatah adil per sumber: raksasa (EasyList 54k, OISD 212k) tidak boleh
    // menelan seluruh ember sampai sumber lain (ABPindo, hosts, unbreak)
    // tak kebagian (pelajaran 2026-12-03: dulu hanya EasyList yg ke-load).
    private static final int PER_SOURCE_RULES = 8000; // rules + whitelist
    private static final int PER_SOURCE_HOSTS = 20000;
    private static final int PER_SOURCE_COSMETIC = 400;

    // Indeks host agar cek per-request tidak muter 60rb rule (berat di halaman gambar).
    private final Map<String, List<NetworkRule>> rulesByHost = new HashMap<>();
    private final List<NetworkRule> genericRules = new ArrayList<>();
    private final Map<String, List<NetworkRule>> whiteByHost = new HashMap<>();
    private final List<NetworkRule> genericWhite = new ArrayList<>();
    // Cache vonis per URL+host (ngulang gambar yang sama = hash lookup, bukan scan).
    private final Map<String, Boolean> verdictCache = new LinkedHashMap<String, Boolean>(512, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 2000; }
    };

    public synchronized boolean full() {
        return rules.size() + whitelist.size() >= MAX_RULES
                || hosts.size() >= MAX_HOSTS
                || cosmetics.size() >= MAX_COSMETICS;
    }

    // Jatah sumber sedang berjalan (di-reset tiap ganti sumber via startSource).
    private int srcRules = 0;
    private int srcHosts = 0;
    private int srcCosmetic = 0;

    /** Panggil tiap ganti sumber agar jatah adil per sumber berlaku. */
    public synchronized void startSource() {
        srcRules = 0;
        srcHosts = 0;
        srcCosmetic = 0;
    }

    public synchronized void clear() {
        hosts.clear();
        rules.clear();
        whitelist.clear();
        cosmetics.clear();
        rulesByHost.clear();
        genericRules.clear();
        whiteByHost.clear();
        genericWhite.clear();
        verdictCache.clear();
        srcRules = 0;
        srcHosts = 0;
        srcCosmetic = 0;
        expiresHeader = "";
    }

    private void indexRule(NetworkRule r, boolean isWhite) {
        if (r.host.isEmpty()) {
            if (isWhite) genericWhite.add(r); else genericRules.add(r);
        } else {
            Map<String, List<NetworkRule>> idx = isWhite ? whiteByHost : rulesByHost;
            List<NetworkRule> l = idx.get(r.host);
            if (l == null) { l = new ArrayList<>(); idx.put(r.host, l); }
            l.add(r);
        }
    }

    public void addDefaults() {
        // Bawaan kecil agar jalan offline; update penuh dari URL menyusul.
        addLine("doubleclick.net");
        addLine("googlesyndication.com");
        addLine("googleadservices.com");
        addLine("||doubleclick.net^");
        addLine("||googlesyndication.com^");
        addLine("||googleadservices.com^");
        addLine("example.com##.ad-banner");
        addLine("example.com##.advertisement");
        addLine("###adCtn");
        addLine("##.popup-ad");
    }

    public synchronized void addLine(String line) {
        if (line == null) return;
        if (full()) return; // ember penuh: sisa baris dilewati (urutan sumber = prioritas)
        String s = line.trim();
        if (s.isEmpty()) return;
        // Komentar + Expires (dipakai mode Auto)
        if (s.startsWith("!")) {
            String low = s.toLowerCase(Locale.US);
            int e = low.indexOf("expires:");
            if (e >= 0 && expiresHeader.isEmpty()) {
                expiresHeader = s.substring(e + 8).trim();
            }
            return;
        }
        if (s.startsWith("#")) return; // komentar # tanpa domain
        if (s.startsWith("[Adblock")) return; // header list

        // Cosmetic exception: domain#@#selector
        int atIdx = s.indexOf("#@#");
        if (atIdx >= 0) {
            String dom = s.substring(0, atIdx).trim().toLowerCase(Locale.US);
            String sel = s.substring(atIdx + 3).trim();
            if (sel.startsWith("+js(")) return; // scriptlet, bukan CSS
            if (!sel.isEmpty()) {
                if (srcCosmetic >= PER_SOURCE_COSMETIC) return;
                cosmetics.add(new Cosmetic(s, dom, sel, true));
                srcCosmetic++;
            }
            return;
        }
        // Cosmetic: domain##selector / ##selector global / domain#?# / domain#.# (extended -> sederhanakan jadi cosmetic)
        int hashIdx = s.indexOf("##");
        if (hashIdx >= 0) {
            String dom = s.substring(0, hashIdx).trim().toLowerCase(Locale.US);
            String sel = s.substring(hashIdx + 2).trim();
            if (sel.startsWith("+js(")) return; // scriptlet (ribuan baris di uBO/AdGuard), bukan CSS
            // buang $options kosmetik bila ada? simpan mentah, injeksi hanya selector murni
            int dol = sel.indexOf(" $");
            if (dol > 0) sel = sel.substring(0, dol).trim();
            if (!sel.isEmpty()) {
                if (srcCosmetic >= PER_SOURCE_COSMETIC) return;
                cosmetics.add(new Cosmetic(s, dom, sel, false));
                srcCosmetic++;
            }
            return;
        }
        // Extended cosmetic kasar (#?#, #.#, ##+js) -> ambil selector setelahnya bila masih CSS
        if (s.contains("#?#") || s.contains("#.#")) {
            String[] parts = s.split("#[?.]#[+ ]?", 2);
            if (parts.length == 2 && !parts[1].trim().isEmpty()) {
                if (parts[1].trim().startsWith("+js(")) return; // scriptlet
                if (srcCosmetic >= PER_SOURCE_COSMETIC) return;
                cosmetics.add(new Cosmetic(s, parts[0].trim().toLowerCase(Locale.US), parts[1].trim(), false));
                srcCosmetic++;
                return;
            }
            return; // +js / scriptlet murni bukan CSS -> abaikan di ember cosmetic
        }
        if (s.contains("+js(")) return; // scriptlet, bukan tugas engine ini
        if (s.contains("#$#")) return; // snippet ABP (butuh eksekusi JS) -> bukan tugas engine.
            // JANGAN dibiarkan jadi network rule: host-nya cocok lalu seluruh domain diblokir (false-positive).

        boolean isWhite = s.startsWith("@@");
        String body = isWhite ? s.substring(2) : s;

        // Pisahkan $options (hormat, bukan buang)
        String pattern = body;
        String options = "";
        int dol = body.lastIndexOf("$");
        // $ hanya options bila sesudah koma/pattern valid dan tidak ada spasi aneh; heuristik ABP: ambil $ terakhir
        if (dol > 0 && !body.substring(dol).contains(" ")) {
            // pastikan bukan bagian URL ($ di tengah path tanpa koma tetap options di ABP)
            pattern = body.substring(0, dol);
            options = body.substring(dol + 1);
        }

        // Hosts-file: "0.0.0.0 domain"
        Matcher hm = HOSTS_FILE.matcher(pattern);
        if (hm.find()) {
            String h = hm.group(2).trim().toLowerCase(Locale.US);
            if (!h.isEmpty() && !h.equals("localhost") && !h.contains(" ")) {
                if (isWhite) {
                    if (srcRules >= PER_SOURCE_RULES) return;
                    whitelist.add(new NetworkRule(s, h, h, options));
                    srcRules++;
                } else {
                    if (srcHosts >= PER_SOURCE_HOSTS) return;
                    hosts.add(h);
                    srcHosts++;
                }
            }
            return;
        }

        // Domain polos "a,b,c" tidak dipakai di sini (dipisah di level input);
        // di sini satu baris = satu domain bila cocok.
        String low = pattern.toLowerCase(Locale.US);
        if (!low.contains("/") && !low.contains("*") && !low.contains("^") && !low.contains("|")
                && PLAIN_DOMAIN.matcher(low).matches()) {
            if (isWhite) {
                if (srcRules >= PER_SOURCE_RULES) return;
                whitelist.add(new NetworkRule(s, low, low, options));
                srcRules++;
            } else {
                if (srcHosts >= PER_SOURCE_HOSTS) return;
                hosts.add(low);
                srcHosts++;
            }
            return;
        }

        // Network rule ABP (||domain^, |url|, /regex/, domain/path, * wildcard)
        String host = extractHost(pattern);
        // Jaring pengaman format asing: pola tanpa host + tanpa penanda ABP
        // (mis. "*.css", "banner" dari list non-ABP) diabaikan. Tanpa ini satu
        // baris liar bisa memblokir SEMUA css/gambar situs (situs rusak total).
        if (host.isEmpty() && !looksLikeAbpNetworkRule(pattern)) return;
        if (srcRules >= PER_SOURCE_RULES) return;
        NetworkRule r = new NetworkRule(s, host, pattern, options);
        parseOptions(r, options);
        if (isWhite) whitelist.add(r);
        else rules.add(r);
        srcRules++;
        indexRule(r, isWhite);
        verdictCache.clear();
    }

    private void parseOptions(NetworkRule r, String options) {
        if (options == null || options.isEmpty()) return;
        for (String o : options.split(",")) {
            String t = o.trim().toLowerCase(Locale.US);
            if (t.equals("third-party")) r.thirdParty = true;
            else if (t.equals("~third-party") || t.equals("first-party")) r.notThirdParty = true;
            else if (t.startsWith("domain=")) {
                for (String d : t.substring(7).split("\\|")) {
                    d = d.trim();
                    if (d.startsWith("~")) r.notDomains.add(d.substring(1));
                    else if (!d.isEmpty()) r.domains.add(d);
                }
            }
        }
    }

    /** Pola network tanpa host wajib punya penanda ABP (| / ^ $ : ? #) agar baris asing tidak jadi rule liar. */
    private static boolean looksLikeAbpNetworkRule(String pattern) {
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '/' || c == '|' || c == '^' || c == '$' || c == ':' || c == '?' || c == '#') return true;
        }
        return false;
    }

    public static String extractHost(String pattern) {
        try {
            String p = pattern.trim();
            if (p.startsWith("@@")) p = p.substring(2);
            if (p.startsWith("||")) {
                p = p.substring(2);
                int end = p.length();
                for (int i = 0; i < p.length(); i++) {
                    char c = p.charAt(i);
                    if (c == '^' || c == '/' || c == '?' || c == '#' || c == '*' || c == ':') { end = i; break; }
                }
                return p.substring(0, end).toLowerCase(Locale.US);
            }
            if (p.startsWith("|")) p = p.substring(1);
            // buang skema
            int scheme = p.indexOf("://");
            if (scheme >= 0) p = p.substring(scheme + 3);
            int end = p.length();
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c == '/' || c == '?' || c == '#' || c == '*' || c == '^' || c == ':') { end = i; break; }
            }
            String h = p.substring(0, end).toLowerCase(Locale.US);
            // wildcard atau regex murni -> host kosong
            if (h.contains("*") || h.isEmpty()) return "";
            return h;
        } catch (Exception e) {
            return "";
        }
    }

    public static String hostOfUrl(String url) {
        try {
            String u = url.trim();
            int s = u.indexOf("://");
            if (s >= 0) u = u.substring(s + 3);
            int end = u.length();
            for (int i = 0; i < u.length(); i++) {
                char c = u.charAt(i);
                if (c == '/' || c == '?' || c == '#' || c == ':') { end = i; break; }
            }
            return u.substring(0, end).toLowerCase(Locale.US);
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean domainMatch(String host, String ruleHost) {
        if (ruleHost == null || ruleHost.isEmpty()) return false;
        return host.equals(ruleHost) || host.endsWith("." + ruleHost);
    }

    private boolean optionsAllow(NetworkRule r, String pageHost, boolean isThirdParty) {
        if (r.thirdParty && !isThirdParty) return false;
        if (r.notThirdParty && isThirdParty) return false;
        if (!r.domains.isEmpty()) {
            boolean ok = false;
            String ph = pageHost == null ? "" : pageHost.toLowerCase(Locale.US);
            for (String d : r.domains) {
                if (ph.equals(d) || ph.endsWith("." + d)) { ok = true; break; }
            }
            if (!ok) return false;
        }
        if (!r.notDomains.isEmpty() && pageHost != null) {
            String ph = pageHost.toLowerCase(Locale.US);
            for (String d : r.notDomains) {
                if (ph.equals(d) || ph.endsWith("." + d)) return false;
            }
        }
        return true;
    }

    private boolean ruleHitsUrl(NetworkRule r, String url, String reqHost) {
        String p = r.pattern;
        if (p == null || p.isEmpty()) return false;
        // Jalur cepat: cocok host inti
        if (!r.host.isEmpty() && domainMatch(reqHost, r.host)) return true;
        if (p.length() > 512) return false; // pola raksasa: lewati (cegah ReDoS hang)
        if (url.length() > 8192) return false; // URL raksasa: lewati regex (cegah hang)
        // Pola ABP penuh: compile sekali lalu pakai ulang (sebelumnya compile per-request = berat)
        try {
            java.util.regex.Pattern rx = r.compiled;
            if (rx == null) {
                String t = p;
                boolean leftAnchor = t.startsWith("|");
                if (leftAnchor) t = t.substring(1);
                if (t.endsWith("|")) t = t.substring(0, t.length() - 1);
                if (t.startsWith("||")) t = t.substring(2);
                // ^ = separator, * = wildcard
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < t.length(); i++) {
                    char c = t.charAt(i);
                    if (c == '*') sb.append(".*");
                    else if (c == '^') sb.append("(?:[^a-zA-Z0-9_.%-]|$)");
                    else if ("\\.[]{}()+-?$|".indexOf(c) >= 0) { sb.append('\\'); sb.append(c); }
                    else sb.append(c);
                }
                String regex = sb.toString();
                if (leftAnchor) regex = "^" + regex;
                // tanpa anchor: contains
                rx = Pattern.compile(regex);
                r.compiled = rx;
            }
            return rx.matcher(url).find();
        } catch (Exception e) {
            return false;
        }
    }

    /** Cek tepat: whitelist -> host -> rule. pageHost boleh null (dianggap first-party). */
    private boolean hostBlocked(String reqHost) {
        if (hosts.contains(reqHost)) return true;
        int dot = reqHost.indexOf('.');
        while (dot >= 0 && dot + 1 < reqHost.length()) {
            if (hosts.contains(reqHost.substring(dot + 1))) return true;
            dot = reqHost.indexOf('.', dot + 1);
        }
        return false;
    }

    public synchronized boolean isBlocked(String url, String pageHost) {
        try {
        if (url == null) return false;
        // data:/blob:/about:/file: jangan disentuh (bukan http, bukan iklan jaringan)
        if (!url.regionMatches(true, 0, "http", 0, 4)) return false;
        String ph = pageHost == null ? "" : pageHost.toLowerCase(Locale.US);
        String key = ph + "\n" + url;
        Boolean cached = verdictCache.get(key);
        if (cached != null) return cached.booleanValue();
        boolean res = isBlockedNoCache(url, ph);
        verdictCache.put(key, res);
        return res;
        } catch (Exception e) {
            return false; // AdBlock tidak boleh meledak: gagal = lolos
        }
    }

    /** Inti cek tanpa cache: whitelist terindeks -> host -> rule terindeks + generik. */
    private boolean isBlockedNoCache(String url, String ph) {
        String reqHost = hostOfUrl(url);
        if (reqHost.isEmpty()) return false;
        boolean isThird = false;
        if (!ph.isEmpty()) {
            isThird = !(reqHost.equals(ph) || reqHost.endsWith("." + ph) || ph.endsWith("." + reqHost));
        }
        // 1) whitelist dulu
        if (ruleListHits(whiteByHost, genericWhite, url, reqHost, ph, isThird)) return false;
        // 2) host: jalan suffix (O(kedalaman), bukan O(isi ember))
        if (hostBlocked(reqHost)) return true;
        // 3) rule
        return ruleListHits(rulesByHost, genericRules, url, reqHost, ph, isThird);
    }

    /** Cek rule se-host (semua suffix) + generik saja, bukan seluruh ember. */
    private boolean ruleListHits(Map<String, List<NetworkRule>> idx, List<NetworkRule> generic,
            String url, String reqHost, String ph, boolean isThird) {
        String suffix = reqHost;
        while (true) {
            List<NetworkRule> l = idx.get(suffix);
            if (l != null) {
                for (NetworkRule r : l) {
                    if (!optionsAllow(r, ph, isThird)) continue;
                    if (domainMatch(reqHost, r.host)) return true;
                }
            }
            int dot = suffix.indexOf('.');
            if (dot < 0) break;
            suffix = suffix.substring(dot + 1);
        }
        for (NetworkRule r : generic) {
            if (!optionsAllow(r, ph, isThird)) continue;
            if (ruleHitsUrl(r, url, reqHost)) return true;
        }
        return false;
    }

    public boolean isBlocked(String url) {
        return isBlocked(url, null);
    }

    /** Selector kosmetik yang berlaku untuk pageHost (global + domain + subdomain). */
    public synchronized List<String> cosmeticsFor(String pageUrlOrHost) {
        List<String> out = new ArrayList<>();
        try {
            Set<String> exc = new HashSet<>();
            String host = pageUrlOrHost != null && pageUrlOrHost.contains("://")
                    ? hostOfUrl(pageUrlOrHost) : String.valueOf(pageUrlOrHost).toLowerCase(Locale.US);
            for (Cosmetic c : cosmetics) {
                if (c.exception) {
                    if (c.domain.isEmpty() || host.equals(c.domain) || host.endsWith("." + c.domain)) {
                        exc.add(c.selector);
                    }
                    continue;
                }
                boolean applies = c.domain.isEmpty()
                        || host.equals(c.domain) || host.endsWith("." + c.domain);
                if (applies) {
                    out.add(c.selector);
                    if (out.size() >= MAX_SELECTORS_PER_PAGE) break;
                }
            }
            if (!exc.isEmpty()) {
                List<String> filtered = new ArrayList<>();
                for (String s : out) if (!exc.contains(s)) filtered.add(s);
                return filtered;
            }
        } catch (Exception e) {}
        return out;
    }

    /** Bagi input separator fleksibel (",", newline, ";") -> baris rules; dipakai Set* massal. */
    public static List<String> splitFlexible(String input) {
        List<String> out = new ArrayList<>();
        if (input == null) return out;
        String[] parts = input.split("[,\n;\r]+");
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }
}
