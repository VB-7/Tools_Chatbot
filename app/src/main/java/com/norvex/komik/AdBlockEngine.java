package com.norvex.komik;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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

    public void clear() {
        hosts.clear();
        rules.clear();
        whitelist.clear();
        cosmetics.clear();
        expiresHeader = "";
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

    public void addLine(String line) {
        if (line == null) return;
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
            if (!sel.isEmpty()) cosmetics.add(new Cosmetic(s, dom, sel, true));
            return;
        }
        // Cosmetic: domain##selector / ##selector global / domain#?# / domain#.# (extended -> sederhanakan jadi cosmetic)
        int hashIdx = s.indexOf("##");
        if (hashIdx >= 0) {
            String dom = s.substring(0, hashIdx).trim().toLowerCase(Locale.US);
            String sel = s.substring(hashIdx + 2).trim();
            // buang $options kosmetik bila ada? simpan mentah, injeksi hanya selector murni
            int dol = sel.indexOf(" $");
            if (dol > 0) sel = sel.substring(0, dol).trim();
            if (!sel.isEmpty()) cosmetics.add(new Cosmetic(s, dom, sel, false));
            return;
        }
        // Extended cosmetic kasar (#?#, #.#, ##+js) -> ambil selector setelahnya bila masih CSS
        if (s.contains("#?#") || s.contains("#.#")) {
            String[] parts = s.split("#[?.]#[+ ]?", 2);
            if (parts.length == 2 && !parts[1].trim().isEmpty()) {
                cosmetics.add(new Cosmetic(s, parts[0].trim().toLowerCase(Locale.US), parts[1].trim(), false));
                return;
            }
            return; // +js / scriptlet murni bukan CSS -> abaikan di ember cosmetic
        }
        if (s.contains("+js(")) return; // scriptlet, bukan tugas engine ini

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
                if (isWhite) whitelist.add(new NetworkRule(s, h, h, options));
                else hosts.add(h);
            }
            return;
        }

        // Domain polos "a,b,c" tidak dipakai di sini (dipisah di level input);
        // di sini satu baris = satu domain bila cocok.
        String low = pattern.toLowerCase(Locale.US);
        if (!low.contains("/") && !low.contains("*") && !low.contains("^") && !low.contains("|")
                && PLAIN_DOMAIN.matcher(low).matches()) {
            if (isWhite) whitelist.add(new NetworkRule(s, low, low, options));
            else hosts.add(low);
            return;
        }

        // Network rule ABP (||domain^, |url|, /regex/, domain/path, * wildcard)
        String host = extractHost(pattern);
        NetworkRule r = new NetworkRule(s, host, pattern, options);
        parseOptions(r, options);
        if (isWhite) whitelist.add(r);
        else rules.add(r);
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
        // Pola ABP penuh: sederhanakan wildcard secara tepat
        try {
            String t = p;
            boolean leftAnchor = t.startsWith("|");
            boolean rightAnchor = t.endsWith("|");
            if (leftAnchor) t = t.substring(1);
            if (rightAnchor) t = t.substring(0, t.length() - 1);
            if (t.startsWith("||")) t = t.substring(2);
            // ^ = separator, * = wildcard
            StringBuilder rx = new StringBuilder();
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                if (c == '*') rx.append(".*");
                else if (c == '^') rx.append("(?:[^a-zA-Z0-9_.%-]|$)");
                else if ("\\.[]{}()+-?$|".indexOf(c) >= 0) { rx.append('\\'); rx.append(c); }
                else rx.append(c);
            }
            String regex = rx.toString();
            if (leftAnchor) regex = "^" + regex;
            // tanpa anchor: contains
            return Pattern.compile(regex).matcher(url).find();
        } catch (Exception e) {
            return false;
        }
    }

    /** Cek tepat: whitelist -> host -> rule. pageHost boleh null (dianggap first-party). */
    public boolean isBlocked(String url, String pageHost) {
        if (url == null) return false;
        String reqHost = hostOfUrl(url);
        if (reqHost.isEmpty()) return false;
        boolean isThird = false;
        if (pageHost != null && !pageHost.isEmpty()) {
            String ph = pageHost.toLowerCase(Locale.US);
            isThird = !(reqHost.equals(ph) || reqHost.endsWith("." + ph) || ph.endsWith("." + reqHost));
        }
        // 1) whitelist dulu
        for (NetworkRule w : whitelist) {
            if (!w.host.isEmpty()) {
                if (domainMatch(reqHost, w.host) && optionsAllow(w, pageHost, isThird)) return false;
            } else if (ruleHitsUrl(w, url, reqHost) && optionsAllow(w, pageHost, isThird)) {
                return false;
            }
        }
        // 1b) whitelist host polos "@@||host^" tanpa pola kompleks sudah di atas (host terisi)
        // 2) host
        if (hosts.contains(reqHost)) return true;
        for (String h : hosts) {
            if (reqHost.endsWith("." + h)) return true;
        }
        // 3) rule
        for (NetworkRule r : rules) {
            if (!optionsAllow(r, pageHost, isThird)) continue;
            if (!r.host.isEmpty()) {
                if (domainMatch(reqHost, r.host)) return true;
            } else if (ruleHitsUrl(r, url, reqHost)) {
                return true;
            }
        }
        return false;
    }

    public boolean isBlocked(String url) {
        return isBlocked(url, null);
    }

    /** Selector kosmetik yang berlaku untuk pageHost (global + domain + subdomain). */
    public List<String> cosmeticsFor(String pageUrlOrHost) {
        List<String> out = new ArrayList<>();
        Set<String> exc = new HashSet<>();
        String host = pageUrlOrHost != null && pageUrlOrHost.contains("://")
                ? hostOfUrl(pageUrlOrHost) : String.valueOf(pageUrlOrHost).toLowerCase(Locale.US);
        Map<String, List<Cosmetic>> bySel = new HashMap<>();
        for (Cosmetic c : cosmetics) {
            if (c.exception) {
                if (c.domain.isEmpty() || host.equals(c.domain) || host.endsWith("." + c.domain)) {
                    exc.add(c.selector);
                }
                continue;
            }
            boolean applies = c.domain.isEmpty()
                    || host.equals(c.domain) || host.endsWith("." + c.domain)
                    || (!c.domain.isEmpty() && c.domain.startsWith("."));
            if (applies) {
                // domain tanpa titik di depan tapi subdomain cocok sudah di atas
                out.add(c.selector);
                bySel.put(c.selector, null);
            }
        }
        if (!exc.isEmpty()) {
            List<String> filtered = new ArrayList<>();
            for (String s : out) if (!exc.contains(s)) filtered.add(s);
            return filtered;
        }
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
