package com.khalid.tarjem;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Downloads the on-device speech model once and keeps it in the app's storage. */
public class ModelStore {

    static final String HF = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/";

    /** id, file, Arabic label */
    static final String[][] MODELS = {
            {"base", "ggml-base-q5_1.bin", "سريع (60 ميجا)"},
            {"small", "ggml-small-q5_1.bin", "متوازن، أنصح فيه (190 ميجا)"},
            {"turbo", "ggml-large-v3-turbo-q5_0.bin", "الأدق (550 ميجا، أبطأ شوي)"},
    };

    interface Progress { void update(int percent); }

    static String fileFor(String id) {
        for (String[] m : MODELS) if (m[0].equals(id)) return m[1];
        return MODELS[1][1];
    }

    static File path(Context c, String id) {
        return new File(c.getFilesDir(), fileFor(id));
    }

    static boolean ready(Context c, String id) {
        File f = path(c, id);
        return f.exists() && f.length() > 10_000_000;
    }

    static void download(Context c, String id, Progress p) throws Exception {
        File out = path(c, id);
        File tmp = new File(out.getPath() + ".part");
        String url = HF + fileFor(id);
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                url = new URL(new URL(url), conn.getHeaderField("Location")).toString();
                conn.disconnect();
                continue;
            }
            if (code != 200) throw new Exception("HTTP " + code);
            long total = conn.getContentLengthLong();
            try (InputStream in = conn.getInputStream(); FileOutputStream fo = new FileOutputStream(tmp)) {
                byte[] buf = new byte[1 << 16];
                long got = 0;
                int n, last = -1;
                while ((n = in.read(buf)) > 0) {
                    fo.write(buf, 0, n);
                    got += n;
                    int pct = total > 0 ? (int) (got * 100 / total) : -1;
                    if (pct != last) { last = pct; p.update(pct); }
                }
            }
            conn.disconnect();
            if (!tmp.renameTo(out)) throw new Exception("save failed");
            return;
        }
        throw new Exception("too many redirects");
    }
}
