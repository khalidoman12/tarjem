package com.khalid.tarjem;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Free second engine: Groq runs Whisper (speech to text, any language) and then a large
 * language model rewrites the transcript as natural Arabic subtitles.
 */
public class GroqClient {

    static final String BASE = "https://api.groq.com/openai/v1/";
    static final String WHISPER = "whisper-large-v3";
    static final String[] CHAT_PREFERENCE = {
            "openai/gpt-oss-120b", "moonshotai/kimi-k2-instruct", "llama-3.3-70b-versatile",
            "qwen/qwen3-32b", "meta-llama/llama-4-maverick-17b-128e-instruct", "openai/gpt-oss-20b",
            "llama-3.1-8b-instant"};

    static final String TRANSLATE_PROMPT =
            "You are a professional audiovisual translator who writes Arabic subtitles.\n"
            + "You receive the automatic transcript of a few seconds of speech from a video, "
            + "in any language or dialect. The transcript may contain recognition mistakes: "
            + "use the context to understand what was really meant.\n"
            + "Translate it into natural, fluent Arabic that carries the exact meaning, tone and intent. "
            + "Never translate word for word. Render idioms, slang, jokes and cultural references "
            + "by their true meaning, like a skilled human subtitler.\n"
            + "Keep names as pronounced, in Arabic letters. If it is already Arabic, write it clearly.\n"
            + "If the transcript is empty, only noise, or a typical recognition artifact with no real speech "
            + "(for example 'Thank you for watching', 'Subscribe', music notes), output exactly: -\n"
            + "Output only the Arabic subtitle, no quotes, no notes. At most two short lines.";

    static volatile String chatModel = null;

    /** Picks the best chat model this key can use. */
    static String pickChatModel(String key) throws Exception {
        String body = http("GET", BASE + "models", key, null, null);
        JSONArray data = new JSONObject(body).optJSONArray("data");
        if (data != null) {
            for (String want : CHAT_PREFERENCE) {
                for (int i = 0; i < data.length(); i++) {
                    if (want.equals(data.getJSONObject(i).optString("id"))) return want;
                }
            }
        }
        return "llama-3.3-70b-versatile";
    }

    /** Returns "" when the key works, or the error. */
    static String ping(String key) {
        try {
            chatModel = pickChatModel(key);
            return "";
        } catch (GeminiClient.ApiException e) {
            return e.code + " " + GeminiClient.detail(e.getMessage());
        } catch (Exception e) {
            return "network: " + e.getClass().getSimpleName();
        }
    }

    static String translate(String key, byte[] wav, String context) throws Exception {
        if (chatModel == null) chatModel = pickChatModel(key);

        // 1) Speech to text.
        String boundary = "----tarjem" + System.nanoTime();
        ByteArrayOutputStream form = new ByteArrayOutputStream();
        writePart(form, boundary, "model", WHISPER);
        writePart(form, boundary, "response_format", "json");
        writePart(form, boundary, "temperature", "0");
        form.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"clip.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        form.write(wav);
        form.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        String sttResp = http("POST", BASE + "audio/transcriptions", key, form.toByteArray(),
                "multipart/form-data; boundary=" + boundary);
        String transcript = new JSONObject(sttResp).optString("text", "").trim();
        if (transcript.isEmpty() || isArtifact(transcript)) return "";

        // 2) Natural Arabic translation.
        String user = (context.isEmpty() ? "" :
                "Previous subtitles, for context only (do not repeat them):\n" + context + "\n\n")
                + "Transcript to translate:\n" + transcript;
        JSONObject req = new JSONObject()
                .put("model", chatModel)
                .put("temperature", 0.3)
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", TRANSLATE_PROMPT))
                        .put(new JSONObject().put("role", "user").put("content", user)));
        if (chatModel.startsWith("openai/gpt-oss")) req.put("reasoning_effort", "low");
        String resp;
        try {
            resp = http("POST", BASE + "chat/completions", key,
                    req.toString().getBytes(StandardCharsets.UTF_8), "application/json");
        } catch (GeminiClient.ApiException e) {
            if (e.code == 404 || e.code == 400) chatModel = null;   // model gone: pick again next time
            throw e;
        }
        String out = new JSONObject(resp).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content", "");
        out = out.replaceAll("(?s)<think>.*?</think>", "").trim();
        if (out.length() >= 2 && (out.startsWith("\"") || out.startsWith("«")) && (out.endsWith("\"") || out.endsWith("»"))) {
            out = out.substring(1, out.length() - 1).trim();
        }
        if (out.equals("-") || out.equals("—")) return "";
        return out;
    }

    /** Whisper sometimes "hears" these phrases in music or silence. */
    static boolean isArtifact(String t) {
        String l = t.toLowerCase().replaceAll("[^a-z\\u0600-\\u06ff ]", "").trim();
        String[] bad = {"thank you for watching", "thanks for watching", "subscribe", "you", "thank you",
                "اشتركوا في القناة", "ترجمة نانسي قنقر", "شكرا للمشاهدة"};
        for (String b : bad) if (l.equals(b)) return true;
        return l.isEmpty();
    }

    static void writePart(ByteArrayOutputStream o, String boundary, String name, String value) throws Exception {
        o.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    static String http(String method, String url, String key, byte[] body, String type) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(15000);
        c.setReadTimeout(45000);
        c.setRequestProperty("Authorization", "Bearer " + key);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", type);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body);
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
        if (code >= 300) throw new GeminiClient.ApiException(code, text);
        return text;
    }
}
