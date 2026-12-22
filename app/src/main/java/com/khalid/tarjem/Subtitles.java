package com.khalid.tarjem;

import java.util.ArrayList;
import java.util.List;

/** Lays a sentence out like film subtitles: at most two lines per screen, long sentences over several screens. */
public class Subtitles {

    static final int LINE = 42;

    /** Splits text into screens of one or two lines, breaking only between words. */
    static List<String> pages(String text) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String w : text.trim().split("\\s+")) {
            if (w.isEmpty()) continue;
            if (line.length() > 0 && line.length() + 1 + w.length() > LINE) {
                lines.add(line.toString());
                line.setLength(0);
            }
            if (line.length() > 0) line.append(' ');
            line.append(w);
        }
        if (line.length() > 0) lines.add(line.toString());

        List<String> pages = new ArrayList<>();
        for (int i = 0; i < lines.size(); i += 2) {
            pages.add(i + 1 < lines.size() ? balance(lines.get(i) + " " + lines.get(i + 1)) : lines.get(i));
        }
        if (pages.isEmpty()) pages.add("");
        return pages;
    }

    /** Two lines of similar length read better than a long line over a short one. */
    static String balance(String two) {
        String[] w = two.split(" ");
        int best = -1, bestDiff = Integer.MAX_VALUE, left = 0, total = two.length();
        for (int i = 0; i < w.length - 1; i++) {
            left += w[i].length() + (i > 0 ? 1 : 0);
            int right = total - left - 1;
            if (left > LINE || right > LINE) continue;
            int diff = Math.abs(left - right);
            if (diff < bestDiff) { bestDiff = diff; best = i; }
        }
        if (best < 0) return two;
        StringBuilder a = new StringBuilder(), b = new StringBuilder();
        for (int i = 0; i < w.length; i++) {
            StringBuilder t = i <= best ? a : b;
            if (t.length() > 0) t.append(' ');
            t.append(w[i]);
        }
        return a + "\n" + b;
    }

    /** How long a screen stays up: enough time to read it, like a film subtitle. */
    static long readMs(String page) {
        return Math.max(1500, Math.min(6000, page.length() * 70L));
    }
}
