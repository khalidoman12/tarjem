package com.khalid.tarjem;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Talks to the Gemini API: picks a model and translates short audio clips into Arabic. */
public class GeminiClient {

    static final String BASE = "https://generativelanguage.googleapis.com/v1beta/";
    static final String FALLBACK_MODEL = "gemini-flash-latest";

    static final String SYSTEM_PROMPT =
            "You are a professional audiovisual translator who writes Arabic subtitles.\n"
            + "You receive a short audio clip captured from a video playing on a phone.\n"
            + "Detect the spoken language automatically (any language, accent or dialect).\n"
            + "Translate what is said into natural, fluent Arabic that carries the exact meaning, "
            + "tone and intent of the speaker. Never translate word for word.\n"
            + "Render idioms, slang, jokes and cultural references by their true meaning, "
            + "the way a skilled human subtitler would.\n"
            + "Keep personal names and brand names as they are pronounced, written in Arabic letters.\n"
            + "The clip may start or end in the middle of a sentence: translate the fragment naturally.\n"
            + "If the speech is already Arabic, write it out clearly in Arabic.\n"
            + "If there are song lyrics, translate their meaning.\n"
            + "If there is no intelligible speech (only music, noise or silence), output exactly: -\n"
            + "Output only the Arabic subtitle text: no quotes, no notes, no explanations, "
            + "no transliteration. Keep it short and easy to read (at most two lines).";

    /** Some models reject thinkingConfig; after one rejection we stop sending it. */
    static volatile boolean sendGenerationConfig = true;

    public static class ApiException extends Exception {
        final int code;

        ApiException(int code, String body) {
            super(body);
            this.code = code;
        }

        String arabic() {
            String m = String.valueOf(getMessage());
            if (m.contains("API key not valid") || m.contains("API_KEY_INVALID")) return "مفتاح جيميناي غير صحيح";
            switch (code) {
                case 401:
                case 403: return "المفتاح غير صحيح أو غير مفعّل";
                case 404: return "النموذج غير متوفر، جاري اختيار غيره…";
                case 429: return "وصلت للحد المجاني مؤقتاً… انتظر دقيقة";
                default:
                    if (code >= 500) return "خدمة جيميناي مشغولة (" + code + ")… أجرّب نموذج ثاني";
                    return "خطأ من جيميناي (" + code + ")";
            }
        }
    }

    /** Lists the models this key can use, best first: a ranked comma-separated list of candidates. */
    public static String pickModels(String key) throws Exception {
        String body = http("GET", BASE + "models?pageSize=1000", key, null);
        JSONArray models = new JSONObject(body).optJSONArray("models");
        java.util.List<String> ids = new java.util.ArrayList<>();
        if (models != null) {
            for (int i = 0; i < models.length(); i++) {
                JSONObject m = models.getJSONObject(i);
                String id = m.optString("name").replace("models/", "");
                JSONArray methods = m.optJSONArray("supportedGenerationMethods");
                boolean ok = false;
                if (methods != null) {
                    for (int j = 0; j < methods.length(); j++) {
                        if ("generateContent".equals(methods.optString(j))) ok = true;
                    }
                }
                if (ok && score(id) >= 0) ids.add(id);
            }
        }
        ids.sort((a, b) -> Double.compare(score(b), score(a)));
        // Stable, widely available models as a safety net, after the best ones.
        String[] backups = {"gemini-flash-latest", "gemini-flash-lite-latest"};
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String id : ids) if (!out.contains(id)) out.add(id);
        for (String b : backups) if (!out.contains(b) && (ids.isEmpty() || hasModel(models, b))) out.add(b);
        if (out.isEmpty()) out.add(FALLBACK_MODEL);
        return String.join(",", out);
    }

    static boolean hasModel(JSONArray models, String id) {
        if (models == null) return false;
        for (int i = 0; i < models.length(); i++) {
            if (("models/" + id).equals(models.optJSONObject(i).optString("name"))) return true;
        }
        return false;
    }

    static double score(String id) {
        String l = id.toLowerCase();
        if (!l.startsWith("gemini") || !l.contains("flash")) return -1;
        if (l.startsWith("gemini-1") || l.startsWith("gemini-2")) return -1;   // retired for new keys
        String[] skip = {"live", "image", "tts", "audio", "embed", "robotics", "omni", "thinking", "learnlm", "8b"};
        for (String s : skip) if (l.contains(s)) return -1;
        double v;
        Matcher m = Pattern.compile("gemini-(\\d+(?:\\.\\d+)?)").matcher(l);
        if (m.find()) v = Double.parseDouble(m.group(1)) * 10;
        else if (l.equals("gemini-flash-latest")) v = 24;
        else if (l.equals("gemini-flash-lite-latest")) v = 4;
        else return -1;
        if (l.contains("lite")) v -= 4;   // a bit below its full sibling, above older versions
        if (l.contains("preview") || l.contains("exp")) v -= 3;
        return v;
    }

    /** Sends one WAV clip and returns the Arabic subtitle, or "" when there was no speech. */
    public static String translate(String key, String model, byte[] wav, String context) throws Exception {
        JSONObject req = new JSONObject();
        req.put("systemInstruction", new JSONObject()
                .put("parts", new JSONArray().put(new JSONObject().put("text", SYSTEM_PROMPT))));

        String userText = context.isEmpty()
                ? "Translate this clip into Arabic subtitles."
                : "Previous subtitles, for context only (do not repeat them):\n" + context
                  + "\n\nTranslate this new clip into Arabic subtitles.";
        JSONArray parts = new JSONArray()
                .put(new JSONObject().put("text", userText))
                .put(new JSONObject().put("inlineData", new JSONObject()
                        .put("mimeType", "audio/wav")
                        .put("data", Base64.encodeToString(wav, Base64.NO_WRAP))));
        req.put("contents", new JSONArray().put(new JSONObject().put("role", "user").put("parts", parts)));

        boolean withConfig = sendGenerationConfig;
        if (withConfig) {
            JSONObject thinking = model.contains("2.5")
                    ? new JSONObject().put("thinkingBudget", 0)
                    : new JSONObject().put("thinkingLevel", "low");
            req.put("generationConfig", new JSONObject().put("thinkingConfig", thinking));
        }

        String resp;
        try {
            resp = http("POST", BASE + "models/" + model + ":generateContent", key, req.toString());
        } catch (ApiException e) {
            if ((e.code == 400 || e.code >= 500) && withConfig && !e.getMessage().contains("API key")) {
                sendGenerationConfig = false;
                return translate(key, model, wav, context);
            }
            throw e;
        }

        JSONArray cands = new JSONObject(resp).optJSONArray("candidates");
        if (cands == null || cands.length() == 0) return "";
        JSONObject content = cands.getJSONObject(0).optJSONObject("content");
        if (content == null) return "";
        JSONArray outParts = content.optJSONArray("parts");
        if (outParts == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < outParts.length(); i++) {
            JSONObject p = outParts.getJSONObject(i);
            if (p.optBoolean("thought", false)) continue;
            sb.append(p.optString("text", ""));
        }
        String t = sb.toString().trim();
        if (t.length() >= 2 && (t.startsWith("\"") || t.startsWith("«")) && (t.endsWith("\"") || t.endsWith("»"))) {
            t = t.substring(1, t.length() - 1).trim();
        }
        if (t.equals("-") || t.equals("—") || t.isEmpty()) return "";
        return t;
    }

    /** Text-only polish: turns a heard sentence into natural Arabic. Small and fast. */
    public static String translateText(String key, String model, String lang, String text, String context) throws Exception {
        String user = (context.isEmpty() ? "" :
                "Previous subtitles, for context only (do not repeat them):\n" + context + "\n\n")
                + "Transcript (" + lang + ") to translate:\n" + text;
        JSONObject req = new JSONObject()
                .put("systemInstruction", new JSONObject().put("parts",
                        new JSONArray().put(new JSONObject().put("text", GroqClient.TRANSLATE_PROMPT))))
                .put("contents", new JSONArray().put(new JSONObject().put("role", "user")
                        .put("parts", new JSONArray().put(new JSONObject().put("text", user)))));
        if (sendGenerationConfig) {
            JSONObject thinking = model.contains("2.5")
                    ? new JSONObject().put("thinkingBudget", 0)
                    : new JSONObject().put("thinkingLevel", "low");
            req.put("generationConfig", new JSONObject().put("thinkingConfig", thinking));
        }
        String resp;
        try {
            resp = http("POST", BASE + "models/" + model + ":generateContent", key, req.toString());
        } catch (ApiException e) {
            if (e.code == 400 && sendGenerationConfig && !String.valueOf(e.getMessage()).contains("API key")) {
                sendGenerationConfig = false;
                return translateText(key, model, lang, text, context);
            }
            throw e;
        }
        JSONArray cands = new JSONObject(resp).optJSONArray("candidates");
        if (cands == null || cands.length() == 0) return "";
        JSONArray parts = cands.getJSONObject(0).optJSONObject("content") == null ? null
                : cands.getJSONObject(0).getJSONObject("content").optJSONArray("parts");
        if (parts == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject pt = parts.getJSONObject(i);
            if (!pt.optBoolean("thought", false)) sb.append(pt.optString("text", ""));
        }
        String t = sb.toString().trim();
        return t.equals("-") ? "" : t;
    }

    /** Sends a tiny text request to one model; returns "" when it works, or the error. */
    public static String ping(String key, String model) {
        try {
            JSONObject req = new JSONObject().put("contents", new JSONArray().put(new JSONObject()
                    .put("role", "user")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", "Reply with the single word: ok")))));
            http("POST", BASE + "models/" + model + ":generateContent", key, req.toString());
            return "";
        } catch (ApiException e) {
            return e.code + " " + detail(e.getMessage());
        } catch (Exception e) {
            return "network: " + e.getClass().getSimpleName();
        }
    }

    static String detail(String body) {
        try {
            String m = new JSONObject(body).getJSONObject("error").optString("message");
            return m.length() > 140 ? m.substring(0, 140) : m;
        } catch (Exception e) {
            return body == null ? "" : (body.length() > 140 ? body.substring(0, 140) : body);
        }
    }

    /** Same as http() but waits long enough for Gemini to watch a few minutes of video. */
    static String httpLong(String method, String url, String key, String body) throws Exception {
        return http(method, url, key, body, 180000);
    }

    static String http(String method, String url, String key, String body) throws Exception {
        return http(method, url, key, body, body != null && body.length() > 2000 ? 15000 : 20000);
    }

    static String http(String method, String url, String key, String body, int readTimeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(8000);
        c.setReadTimeout(readTimeout);
        c.setRequestProperty("x-goog-api-key", key);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = c.getResponseCode();
        InputStream in = code < 300 ? c.getInputStream() : c.getErrorStream();
        String text = "";
        if (in != null) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            text = bo.toString("UTF-8");
        }
        c.disconnect();
        if (code >= 300) throw new ApiException(code, text);
        return text;
    }
}
