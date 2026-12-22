package com.khalid.tarjem;

import android.content.Context;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Everything on the phone: whisper.cpp hears the speech, Google's offline translator
 * turns it into Arabic. No servers, so nothing can be "busy".
 */
public class LocalEngine {

    long ctx;
    final int threads;
    final Map<String, Translator> translators = new HashMap<>();
    String stickyLang = null;     // once a language is heard clearly, keep it (short clips misdetect)
    int langVotes = 0;

    LocalEngine(Context c, String modelId) {
        ctx = Whisper.init(ModelStore.path(c, modelId).getPath());
        threads = Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors() - 2));
    }

    boolean ok() { return ctx != 0; }

    /** Returns {language, original text}; text is "" when nothing intelligible was said. */
    String[] hear(byte[] pcm16) { return hear(pcm16, ""); }

    /** Same, with the previous sentence as a hint so names and spelling stay consistent. */
    String[] hear(byte[] pcm16, String prompt) {
        int n = pcm16.length / 2;
        float[] f = new float[n];
        for (int i = 0; i < n; i++) {
            short s = (short) ((pcm16[2 * i] & 0xff) | (pcm16[2 * i + 1] << 8));
            f[i] = s / 32768f;
        }
        String lang = stickyLang != null && langVotes >= 3 ? stickyLang : "auto";
        String hint = prompt == null ? "" : prompt.trim();
        if (hint.length() > 200) hint = hint.substring(hint.length() - 200);
        String out = Whisper.transcribe(ctx, f, threads, lang, hint);
        int tab = out.indexOf('\t');
        String detected = tab > 0 ? out.substring(0, tab) : "";
        String text = tab >= 0 ? out.substring(tab + 1).trim() : out.trim();
        if (!detected.isEmpty()) {
            if (detected.equals(stickyLang)) langVotes++;
            else if (langVotes <= 1) { stickyLang = detected; langVotes = 1; }
            else langVotes--;
        }
        text = text.replaceAll("\\[[^\\]]*\\]|\\([^)]*\\)|♪", "").trim();
        if (GroqClient.isArtifact(text)) text = "";
        // Whisper sometimes just repeats the hint when it hears nothing new.
        if (!hint.isEmpty() && (text.equalsIgnoreCase(hint) || (text.length() > 12 && hint.endsWith(text)))) text = "";
        return new String[]{detected.isEmpty() ? (stickyLang == null ? "en" : stickyLang) : detected, text};
    }

    /** Offline translation to Arabic; downloads the small language pack the first time. */
    String translate(String lang, String text) throws Exception {
        if (lang.equals("ar")) return text;
        String src = TranslateLanguage.fromLanguageTag(lang);
        if (src == null) return null;          // the offline translator has no pack for this language
        Translator t = translators.get(src);
        if (t == null) {
            t = Translation.getClient(new TranslatorOptions.Builder()
                    .setSourceLanguage(src).setTargetLanguage(TranslateLanguage.ARABIC).build());
            Tasks.await(t.downloadModelIfNeeded(), 3, TimeUnit.MINUTES);
            translators.put(src, t);
        }
        return Tasks.await(t.translate(text), 10, TimeUnit.SECONDS);
    }

    void close() {
        for (Translator t : translators.values()) t.close();
        translators.clear();
        if (ctx != 0) Whisper.free(ctx);
        ctx = 0;
    }
}
