package com.khalid.tarjem;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns YouTube's timed transcript (json3) into subtitle lines with exact timing,
 * then translates the lines into Arabic in batches, with the surrounding lines as context.
 */
public class Transcript {

    /** Fills times ({start, end} seconds) and lines from a json3 caption document. */
    static void build(JSONObject doc, List<double[]> times, List<String> lines) throws Exception {
        JSONArray events = doc.optJSONArray("events");
        if (events == null) return;

        // Words with their own timestamps (auto captions) or whole lines (written captions).
        List<double[]> wt = new ArrayList<>();
        List<String> words = new ArrayList<>();
        boolean wordLevel = false;
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.getJSONObject(i);
            JSONArray segs = e.optJSONArray("segs");
            if (segs == null) continue;
            for (int k = 0; k < segs.length(); k++) if (segs.getJSONObject(k).has("tOffsetMs")) wordLevel = true;
        }

        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.getJSONObject(i);
            JSONArray segs = e.optJSONArray("segs");
            if (segs == null || e.optBoolean("aAppend", false)) continue;
            double t0 = e.optLong("tStartMs") / 1000.0;
            double dur = e.optLong("dDurationMs", 2000) / 1000.0;
            if (!wordLevel) {
                StringBuilder sb = new StringBuilder();
                for (int k = 0; k < segs.length(); k++) sb.append(segs.getJSONObject(k).optString("utf8"));
                String text = clean(sb.toString());
                if (text.isEmpty()) continue;
                times.add(new double[]{t0, t0 + dur});
                lines.add(text);
                continue;
            }
            for (int k = 0; k < segs.length(); k++) {
                JSONObject sg = segs.getJSONObject(k);
                String w = sg.optString("utf8").replace("\n", " ").trim();
                if (w.isEmpty()) continue;
                double ws = t0 + sg.optLong("tOffsetMs", 0) / 1000.0;
                wt.add(new double[]{ws, t0 + dur});
                words.add(w);
            }
        }
        if (!wordLevel) {
            fixOverlaps(times);
            return;
        }

        // A word ends when the next one starts (or a little after it began, before a pause).
        for (int i = 0; i < wt.size(); i++) {
            double next = i + 1 < wt.size() ? wt.get(i + 1)[0] : wt.get(i)[1];
            wt.get(i)[1] = Math.min(next, wt.get(i)[0] + 0.9);
        }

        // Group words into sentences: break at punctuation, at a pause, or when a line gets long.
        StringBuilder cur = new StringBuilder();
        double cs = -1, ce = 0;
        for (int i = 0; i < words.size(); i++) {
            String w = words.get(i);
            if (cs < 0) cs = wt.get(i)[0];
            if (cur.length() > 0) cur.append(' ');
            cur.append(w);
            ce = wt.get(i)[1];
            double gap = i + 1 < words.size() ? wt.get(i + 1)[0] - ce : 99;
            boolean endPunct = w.matches(".*[.?!。？！…]$");
            boolean tooLong = cur.length() > 84 || ce - cs > 6.5;
            boolean softBreak = w.matches(".*[,;:،]$") && cur.length() > 45;
            if (endPunct || gap > 0.7 || tooLong || softBreak || i == words.size() - 1) {
                String text = clean(cur.toString());
                if (!text.isEmpty()) {
                    times.add(new double[]{cs, Math.max(ce, cs + 0.8)});
                    lines.add(text);
                }
                cur.setLength(0);
                cs = -1;
            }
        }
        fixOverlaps(times);
    }

    static void fixOverlaps(List<double[]> times) {
        for (int i = 0; i + 1 < times.size(); i++) {
            double[] a = times.get(i), b = times.get(i + 1);
            if (a[1] > b[0] - 0.05) a[1] = Math.max(a[0] + 0.5, b[0] - 0.05);
        }
    }

    static String clean(String t) {
        return t.replace("\n", " ")
                .replaceAll("\\[[^\\]]*\\]", "")      // [Music], [Applause]
                .replaceAll("[♪♫]", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    // ---------------------------------------------------------------- translation

    static final String PROMPT =
            "You are a professional film and TV subtitler translating into Arabic.\n"
            + "Below are consecutive subtitle lines from ONE video, each with an id. They come from the video's "
            + "transcript, which may be automatic and contain recognition mistakes: use the context to understand "
            + "what was really said.\n"
            + "Translate every line into natural, fluent Arabic exactly like professional cinema subtitles: "
            + "meaning, tone and intent, never word for word. Render idioms, slang and jokes by their real meaning. "
            + "Keep names as pronounced, in Arabic letters. A sentence may continue from one line to the next: "
            + "keep each line's own part of the meaning in that line, so it matches what is being said at that moment.\n"
            + "Keep every line short and easy to read. Return ONLY a JSON array with one object per id, "
            + "like [{\"i\":0,\"t\":\"...\"}], with no other text.";

    static JSONArray translateBatch(WatchActivity a, String key, List<String> models, List<String> lines,
                                    int from, int to, String context) throws Exception {
        JSONArray in = new JSONArray();
        for (int i = from; i < to; i++) in.put(new JSONObject().put("i", i).put("o", lines.get(i)));
        // A few following lines help the end of the batch make sense.
        StringBuilder after = new StringBuilder();
        for (int i = to; i < Math.min(lines.size(), to + 3); i++) after.append(lines.get(i)).append('\n');
        String user = (context.isEmpty() ? "" : "Previous Arabic subtitles (context only):\n" + context + "\n")
                + (after.length() == 0 ? "" : "Lines that come right after (context only, do not translate):\n" + after + "\n")
                + "Lines to translate:\n" + in;

        Exception last = null;
        for (int round = 0; round < 3; round++) {
            for (String m : new ArrayList<>(models)) {
                try {
                    JSONObject req = new JSONObject()
                            .put("systemInstruction", new JSONObject().put("parts",
                                    new JSONArray().put(new JSONObject().put("text", PROMPT))))
                            .put("contents", new JSONArray().put(new JSONObject().put("role", "user")
                                    .put("parts", new JSONArray().put(new JSONObject().put("text", user)))));
                    if (a.configLevel < 2) {
                        JSONObject gc = new JSONObject().put("responseMimeType", "application/json");
                        if (a.configLevel == 0) gc.put("thinkingConfig", m.contains("2.5")
                                ? new JSONObject().put("thinkingBudget", 0)
                                : new JSONObject().put("thinkingLevel", "low"));
                        req.put("generationConfig", gc);
                    }
                    String resp = GeminiClient.http("POST", GeminiClient.BASE + "models/" + m + ":generateContent",
                            key, req.toString(), 90000);
                    JSONArray cands = new JSONObject(resp).optJSONArray("candidates");
                    if (cands == null || cands.length() == 0) throw new org.json.JSONException("no candidates");
                    JSONArray parts = cands.getJSONObject(0).getJSONObject("content").getJSONArray("parts");
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < parts.length(); i++) {
                        JSONObject p = parts.getJSONObject(i);
                        if (!p.optBoolean("thought", false)) sb.append(p.optString("text", ""));
                    }
                    String t = sb.toString();
                    int x = t.indexOf('['), y = t.lastIndexOf(']');
                    if (x < 0 || y < x) throw new org.json.JSONException("no array");
                    JSONArray out = new JSONArray(t.substring(x, y + 1));
                    models.remove(m);
                    models.add(0, m);
                    return out;
                } catch (GeminiClient.ApiException e) {
                    last = e;
                    String msg = String.valueOf(e.getMessage());
                    if (e.code == 404 && models.size() > 1) models.remove(m);
                    else if (e.code == 400 && a.configLevel < 2 && !msg.contains("API key")) a.configLevel++;
                    else if (e.code == 400 || e.code == 401 || e.code == 403) throw e;
                } catch (org.json.JSONException e) {
                    last = e;
                }
            }
            WatchActivity.sleep(3000);
        }
        throw last != null ? last : new Exception("no model");
    }
}
