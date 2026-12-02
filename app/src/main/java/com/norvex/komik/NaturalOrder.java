package com.norvex.komik;

import java.io.File;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Urutan alami tepat untuk halaman komik: 1,2,10 (bukan 1,10,2). */
public class NaturalOrder {
    private static final Pattern CHUNK = Pattern.compile("(\\d+)|(\\D+)");
    public static int compareNames(String a, String b) {
        Matcher ma = CHUNK.matcher(a);
        Matcher mb = CHUNK.matcher(b);
        while (true) {
            boolean fa = ma.find(), fb = mb.find();
            if (!fa && !fb) return a.compareToIgnoreCase(b) == 0 ? 0 : a.compareToIgnoreCase(b);
            if (!fa) return -1;
            if (!fb) return 1;
            String sa = ma.group(), sb = mb.group();
            boolean da = Character.isDigit(sa.charAt(0));
            boolean db = Character.isDigit(sb.charAt(0));
            int cmp;
            if (da && db) {
                // bandingkan panjang dulu (hindari overflow), lalu leksikal
                String ta = sa.replaceFirst("^0+", "");
                String tb = sb.replaceFirst("^0+", "");
                if (ta.isEmpty()) ta = "0";
                if (tb.isEmpty()) tb = "0";
                if (ta.length() != tb.length()) cmp = Integer.compare(ta.length(), tb.length());
                else cmp = ta.compareTo(tb);
                if (cmp == 0) cmp = sa.compareTo(sb);
            } else {
                cmp = sa.compareToIgnoreCase(sb);
            }
            if (cmp != 0) return cmp;
        }
    }
    public static final Comparator<File> BY_NAME = (x, y) -> compareNames(x.getName(), y.getName());
}
