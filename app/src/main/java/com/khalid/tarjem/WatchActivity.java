package com.khalid.tarjem;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Film mode": Gemini watches the YouTube video ahead of playback and writes timed Arabic
 * subtitles with the whole scene as context. The video plays here, and each line appears
 * exactly when it is spoken.
 */
public class WatchActivity extends Activity {

    static final String ORIGIN = "https://khalidoman12.github.io";

    static class Seg {
        final double start, end;
        volatile boolean done, busy;
        Seg(double s, double e) { start = s; end = e; }
    }

    final Handler main = new Handler(Looper.getMainLooper());
    final List<Seg> segs = new ArrayList<>();
    final JSONArray allCues = new JSONArray();
    SharedPreferences prefs;
    WebView web;
    String videoId, key;
    volatile double now = 0, duration = 0;
    volatile boolean pageReady = false, destroyed = false, started = false;
    List<String> models = new ArrayList<>();
    TextToSpeech tts;
    volatile boolean ttsReady = false;
    boolean dub;

    // 0 = deciding, 1 = using YouTube's transcript, 2 = Gemini watches the video
    volatile int mode = 0;
    volatile boolean pendingVideoMode = false, arabicTrack = false;
    volatile String captionUrl = null;
    java.util.Map<String, String> captionHeaders;

    boolean fullyCached() {
        return cachedSegs.contains(-1L);
    }

    void startVideoMode() {
        if (mode == 2 || destroyed) return;
        if (duration <= 0) { pendingVideoMode = true; return; }
        mode = 2;
        pendingVideoMode = false;
        js("hideCaps();hold()");
        planSegments();
        new Thread(this::translateLoop, "tarjem-film").start();
    }

    /** Download YouTube's timed transcript, group it into subtitle lines, translate in batches. */
    void transcriptLoop() {
        try {
            String u = captionUrl.replaceAll("([?&])fmt=[^&]*", "$1").replaceAll("&&", "&");
            u += (u.contains("?") ? "&" : "?") + "fmt=json3";
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(20000);
            if (captionHeaders != null) for (java.util.Map.Entry<String, String> h : captionHeaders.entrySet()) {
                c.setRequestProperty(h.getKey(), h.getValue());
            }
            c.setRequestProperty("User-Agent", userAgent);
            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            List<double[]> times = new ArrayList<>();
            List<String> lines = new ArrayList<>();
            Transcript.build(new JSONObject(bo.toString("UTF-8")), times, lines);
            if (lines.isEmpty()) throw new Exception("empty");
            js("hideCaps();hold()");
            translateLines(times, lines);
        } catch (Exception e) {
            main.post(() -> { mode = 0; startVideoMode(); });
        }
    }

    void translateLines(List<double[]> times, List<String> lines) {
        if (arabicTrack) {
            JSONArray all = new JSONArray();
            try {
                for (int i = 0; i < lines.size(); i++) {
                    all.put(new JSONObject().put("s", times.get(i)[0]).put("e", times.get(i)[1]).put("t", lines.get(i)));
                }
            } catch (Exception ignored) { }
            deliver(all, true);
            js("begin()");
            status("ترجمة عربية أصلية من صاحب المقطع ✓");
            return;
        }
        loadModels();
        status("أترجم النص بالمعنى… (" + lines.size() + " جملة)");
        int i = 0;
        boolean playing = false;
        while (i < lines.size() && !destroyed) {
            int size = playing ? 70 : 25;                // small first batch: start watching sooner
            int end = Math.min(lines.size(), i + size);
            try {
                JSONArray got = Transcript.translateBatch(this, key, models, lines, i, end, context());
                JSONArray cues = new JSONArray();
                for (int k = 0; k < got.length(); k++) {
                    JSONObject g = got.getJSONObject(k);
                    int idx = g.optInt("i", -1);
                    String t = g.optString("t", "").trim();
                    if (idx < i || idx >= end || t.isEmpty()) continue;
                    cues.put(new JSONObject().put("s", times.get(idx)[0]).put("e", times.get(idx)[1]).put("t", t));
                }
                deliver(cues, end >= lines.size());
                if (!playing) { playing = true; js("begin()"); }
                status(end < lines.size()
                        ? "مترجم " + minutes(times.get(end - 1)[1]) + "… أكمل الباقي"
                        : "✓ ترجمت المقطع كامل");
                if (end >= lines.size()) main.postDelayed(() -> status(""), 4000);
                i = end;
            } catch (Exception e) {
                status("الخدمة زحمة، أعيد المحاولة… " + shortErr(e));
                sleep(5000);
            }
        }
    }

    void deliver(JSONArray cues, boolean complete) {
        synchronized (allCues) {
            for (int k = 0; k < cues.length(); k++) allCues.put(cues.opt(k));
        }
        if (pageReady) js("addCues(" + cues + ")");
        if (complete) cachedSegs.add(-1L);
        saveCacheFlat();
    }

    void saveCacheFlat() {
        try {
            JSONArray d = new JSONArray();
            for (Long x : cachedSegs) d.put(x);
            for (Seg sg : segs) if (sg.done) d.put((long) sg.start);
            JSONObject o;
            synchronized (allCues) { o = new JSONObject().put("cues", allCues).put("done", d); }
            try (FileOutputStream out = new FileOutputStream(cacheFile())) {
                out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
    }

    String userAgent = "";

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        prefs = getSharedPreferences("tarjem", MODE_PRIVATE);
        key = prefs.getString("key", "");
        dub = prefs.getBoolean("dub", false);

        videoId = findVideoId(getIntent());
        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        setContentView(web);
        if (videoId == null) {
            String link = BrowserActivity.findUrl(getIntent());
            if (link != null) {
                startActivity(new Intent(this, BrowserActivity.class).putExtra("url", link));
            } else {
                showMessage("ما لقيت رابط. شارك المقطع أو الصق رابط الموقع في «ترجم».");
                return;
            }
            finish();
            return;
        }
        if (key.isEmpty()) {
            showMessage("حط مفتاح جيميناي في «ترجم» أول، وبعدها ارجع شارك المقطع.");
            return;
        }

        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        userAgent = ws.getUserAgentString();
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new android.webkit.WebViewClient() {
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView v, android.webkit.WebResourceRequest r) {
                String u = r.getUrl().toString();
                if (mode == 1 && captionUrl == null && u.contains("/api/timedtext")) {
                    captionUrl = u;
                    captionHeaders = r.getRequestHeaders();
                    new Thread(WatchActivity.this::transcriptLoop, "tarjem-transcript").start();
                }
                return null;
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        web.loadDataWithBaseURL(ORIGIN + "/", page(videoId, prefs.getFloat("filmSize", 16f), prefs.getFloat("filmOffset", 0f)),
                "text/html", "utf-8", null);

        if (dub) {
            tts = new TextToSpeech(this, st -> {
                if (st == TextToSpeech.SUCCESS && tts != null) {
                    tts.setLanguage(new Locale("ar"));
                    tts.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                    tts.setSpeechRate(1.15f);
                    ttsReady = true;
                }
            });
        }
        loadCache();
    }

    // ---------------------------------------------------------------- link parsing

    static String findVideoId(Intent i) {
        String text = null;
        if (i != null) {
            if (Intent.ACTION_SEND.equals(i.getAction())) text = i.getStringExtra(Intent.EXTRA_TEXT);
            if (text == null && i.getData() != null) text = i.getData().toString();
            if (text == null) text = i.getStringExtra("url");
        }
        if (text == null) return null;
        Matcher m = Pattern.compile(
                "(?:youtu\\.be/|v=|/shorts/|/live/|/embed/)([A-Za-z0-9_-]{11})").matcher(text);
        return m.find() ? m.group(1) : null;
    }

    // ---------------------------------------------------------------- page

    static String page(String id, float size, float off) {
        return "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<meta name='referrer' content='strict-origin-when-cross-origin'><style>"
                + "html,body{margin:0;height:100%;background:#000;overflow:hidden}"
                + "#player{position:absolute;top:0;left:0;width:100%;height:100%}"
                + "#sub{position:absolute;left:0;right:0;bottom:7%;text-align:center;direction:rtl;pointer-events:none}"
                + "#sub span{display:inline-block;max-width:78%;background:rgba(0,0,0,.55);color:#fff;font-weight:600;"
                + "font-family:sans-serif;font-size:" + (int) size + "px;line-height:1.4;padding:2px 9px;border-radius:6px;"
                + "text-shadow:0 1px 2px #000}"
                + "#st{position:absolute;top:6px;right:10px;left:90px;color:#9be89b;font:12px sans-serif;"
                + "direction:rtl;text-align:right;pointer-events:none;text-shadow:0 1px 2px #000}"
                + "#ctl{position:absolute;top:4px;left:6px;display:flex;gap:6px;opacity:.75}"
                + "#ctl b{color:#fff;background:rgba(0,0,0,.5);font:bold 13px sans-serif;padding:3px 8px;border-radius:6px}"
                + "</style></head><body><div id='player'></div><div id='sub'></div><div id='st'>يجهّز…</div>"
                + "<div id='ctl'><b onclick='Android.size(-1)'>A−</b><b onclick='Android.size(1)'>A+</b>"
                + "<b onclick='Android.shift(-1)'>⏪</b><b onclick='Android.shift(1)'>⏩</b></div>"
                + "<script>"
                + "var cues=[],player,shown=-1,spoken=-1,durSent=false,off=" + off + ";"
                + "function onYouTubeIframeAPIReady(){player=new YT.Player('player',{videoId:'" + id + "',"
                + "playerVars:{playsinline:1,fs:0,rel:0,cc_load_policy:0,iv_load_policy:3,origin:'" + ORIGIN + "'},"
                + "events:{onReady:function(){Android.ready();},onStateChange:function(e){if(e.data==1&&!capTried){capTried=true;setTimeout(tryCaps,600);}},"
                + "onError:function(e){Android.error(e.data);}}});}"
                + "var capTried=false;"
                + "function warm(){player.mute();player.playVideo();}"
                + "function tryCaps(){try{player.loadModule('captions');}catch(x){}var n=0;var iv=setInterval(function(){n++;var tl=[];"
                + "try{tl=player.getOption('captions','tracklist')||[];}catch(x){}if(tl.length||n>25){clearInterval(iv);Android.tracks(JSON.stringify(tl));}},300);}"
                + "function useTrack(i){try{var tl=player.getOption('captions','tracklist');player.setOption('captions','track',tl[i]);}catch(x){}}"
                + "function hideCaps(){try{player.setOption('captions','track',{});}catch(x){}try{player.unloadModule('captions');}catch(x){}}"
                + "function hold(){try{player.pauseVideo();player.seekTo(0,true);}catch(x){}}"
                + "function begin(){try{player.seekTo(0,true);player.unMute();player.playVideo();}catch(x){}}"
                + "function addCues(a){cues=cues.concat(a);cues.sort(function(x,y){return x.s-y.s});shown=-2;}"
                + "function fs(px){var r=document.styleSheets[0].cssRules;for(var i=0;i<r.length;i++){if(r[i].selectorText=='#sub span')r[i].style.fontSize=px+'px';}}"
                + "function st(t){document.getElementById('st').textContent=t;}"
                + "function play(){if(player&&player.playVideo)player.playVideo();}"
                + "setInterval(function(){if(!player||!player.getCurrentTime)return;var t=player.getCurrentTime()||0;"
                + "Android.time(t);t=t-off;if(!durSent&&player.getDuration&&player.getDuration()>0){durSent=true;Android.duration(player.getDuration());}"
                + "var idx=-1;for(var i=0;i<cues.length;i++){if(cues[i].s<=t+0.1&&t<cues[i].e)idx=i;}"
                + "if(idx!==shown){shown=idx;var el=document.getElementById('sub');el.innerHTML='';"
                + "if(idx>=0){var sp=document.createElement('span');sp.textContent=cues[idx].t;el.appendChild(sp);"
                + "if(idx!==spoken){spoken=idx;Android.cue(cues[idx].t);}}}},100);"
                + "</script><script src='https://www.youtube.com/iframe_api'></script></body></html>";
    }

    void js(String code) {
        main.post(() -> { if (!destroyed) web.evaluateJavascript(code, null); });
    }

    void status(String s) {
        js("st(" + JSONObject.quote(s) + ")");
    }

    void showMessage(String s) {
        web.loadDataWithBaseURL(null, "<html><body style='background:#000;color:#fff;font:18px sans-serif;"
                + "direction:rtl;padding:30px;line-height:1.7'>" + s + "</body></html>", "text/html", "utf-8", null);
    }

    class Bridge {
        @JavascriptInterface public void time(double t) { now = t; }

        @JavascriptInterface public void ready() {
            pageReady = true;
            if (fullyCached()) {
                status("الترجمة جاهزة من قبل ✓");
                js("begin()");
            } else {
                synchronized (allCues) {                // old or partial cache: start clean
                    while (allCues.length() > 0) allCues.remove(0);
                }
                cachedSegs.clear();
                status("أجيب نص المقطع من يوتيوب…");
                js("warm()");
                // If YouTube shows no transcript in time, fall back to letting Gemini watch the video.
                main.postDelayed(() -> { if (mode == 0) startVideoMode(); }, 15000);
            }
            synchronized (allCues) {
                if (allCues.length() > 0) js("addCues(" + allCues + ")");
            }
        }

        @JavascriptInterface public void duration(double d) {
            duration = d;
            if (pendingVideoMode) startVideoMode();
        }

        @JavascriptInterface public void error(int code) {
            if (code == 101 || code == 150 || code == 152 || code == 153) {
                status("صاحب المقطع منع تشغيله خارج يوتيوب، ما أقدر أشغّله هنا ✗");
            } else {
                status("يوتيوب رفض تشغيل المقطع (" + code + ")");
            }
        }

        /** YouTube's own caption tracks for this video: pick the best one to translate. */
        @JavascriptInterface public void tracks(String json) {
            if (mode != 0) return;
            int pick = -1;
            try {
                JSONArray tl = new JSONArray(json);
                int manual = -1, asr = -1;
                for (int i = 0; i < tl.length(); i++) {
                    JSONObject t = tl.getJSONObject(i);
                    String lang = t.optString("languageCode", "");
                    boolean auto = "asr".equals(t.optString("kind")) || t.optString("vss_id").startsWith("a.");
                    if (!auto && lang.startsWith("ar")) { arabicTrack = true; pick = i; break; }
                    if (auto && asr < 0) asr = i;
                    if (!auto && manual < 0) manual = i;
                }
                if (pick < 0) pick = manual >= 0 ? manual : asr;
            } catch (Exception ignored) { }
            if (pick < 0) {
                main.post(WatchActivity.this::startVideoMode);
                return;
            }
            mode = 1;
            final int choice = pick;
            js("useTrack(" + choice + ")");
            main.postDelayed(() -> { if (mode == 1 && captionUrl == null) startVideoMode(); }, 9000);
        }

        @JavascriptInterface public void size(int delta) {
            float v = Math.max(11f, Math.min(28f, prefs.getFloat("filmSize", 16f) + delta * 1.5f));
            prefs.edit().putFloat("filmSize", v).apply();
            js("fs(" + (int) v + ")");
        }

        /** Nudge all subtitles earlier/later by a quarter second, if a video's timing feels off. */
        @JavascriptInterface public void shift(int dir) {
            float v = prefs.getFloat("filmOffset", 0f) + dir * 0.25f;
            v = Math.max(-3f, Math.min(3f, v));
            prefs.edit().putFloat("filmOffset", v).apply();
            js("off=" + v + ";shown=-2;st(" + JSONObject.quote(v == 0 ? "التوقيت الأصلي" :
                    (v < 0 ? "الترجمة أبكر " : "الترجمة أبطأ ") + Math.abs(v) + " ثانية") + ")");
        }

        @JavascriptInterface public void cue(String text) {
            if (dub && ttsReady && tts != null) {
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "c" + System.nanoTime());
            }
        }
    }

    // ---------------------------------------------------------------- segments

    /** Short first part so playback can start soon, then longer parts. */
    void planSegments() {
        double t = 0;
        boolean first = true;
        while (t < duration - 0.5) {
            double len = first ? 90 : 300;
            double e = Math.min(duration, t + len);
            if (duration - e < 30) e = duration;      // don't leave a tiny tail
            Seg s = new Seg(t, e);
            if (cachedSegs.contains((long) t)) s.done = true;
            segs.add(s);
            t = e;
            first = false;
        }
    }

    /** The part under the playhead first, then whatever comes next. */
    Seg nextSeg() {
        Seg ahead = null;
        for (Seg s : segs) {
            if (s.done || s.busy) continue;
            if (now >= s.start - 1 && now < s.end) return s;
            if (s.start >= now && (ahead == null || s.start < ahead.start)) ahead = s;
        }
        if (ahead != null) return ahead;
        for (Seg s : segs) if (!s.done && !s.busy) return s;
        return null;
    }

    int doneCount() {
        int n = 0;
        for (Seg s : segs) if (s.done) n++;
        return n;
    }

    void translateLoop() {
        loadModels();
        boolean playing = doneCount() > 0;
        if (playing) status("الترجمة جاهزة من قبل ✓");
        else status("جيميناي يشوف المقطع ويترجمه… (أول دقيقة ونص)");
        while (!destroyed) {
            Seg s = nextSeg();
            if (s == null) {
                cachedSegs.add(-1L);
                saveCacheFlat();
                status("✓ ترجمت المقطع كامل");
                main.postDelayed(() -> status(""), 4000);
                return;
            }
            s.busy = true;
            try {
                JSONArray cues = translate(s);
                synchronized (allCues) {
                    for (int i = 0; i < cues.length(); i++) allCues.put(cues.get(i));
                }
                if (pageReady) js("addCues(" + cues + ")");
                s.done = true;
                saveCacheFlat();
                if (!playing) {
                    playing = true;
                    js("begin()");
                }
                int d = doneCount();
                status(d < segs.size()
                        ? "مترجم " + minutes(doneEnd()) + " من " + minutes(duration) + "… أكمل الباقي"
                        : "✓ ترجمت المقطع كامل");
            } catch (Exception e) {
                status("الخدمة زحمة، أعيد المحاولة… " + shortErr(e));
                sleep(6000);
            } finally {
                s.busy = false;
            }
        }
    }

    double doneEnd() {
        double end = 0;
        for (Seg s : segs) { if (s.done) end = s.end; else break; }
        return end;
    }

    static String minutes(double sec) {
        int m = (int) (sec / 60), s = (int) (sec % 60);
        return m + ":" + (s < 10 ? "0" : "") + s;
    }

    static String shortErr(Exception e) {
        if (e instanceof GeminiClient.ApiException) return "(" + ((GeminiClient.ApiException) e).code + ")";
        return "";
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    // ---------------------------------------------------------------- Gemini

    void loadModels() {
        String list = prefs.getString("models", "");
        if (list.isEmpty()) {
            try {
                list = GeminiClient.pickModels(key);
                prefs.edit().putString("models", list).apply();
            } catch (Exception e) {
                list = GeminiClient.FALLBACK_MODEL;
            }
        }
        models = new ArrayList<>();
        for (String m : list.split(",")) {
            if (!m.isEmpty() && GeminiClient.score(m) >= 0 && !models.contains(m)) models.add(m);
        }
        if (models.isEmpty()) models.add(GeminiClient.FALLBACK_MODEL);
    }

    String context() {
        StringBuilder sb = new StringBuilder();
        synchronized (allCues) {
            int from = Math.max(0, allCues.length() - 6);
            for (int i = from; i < allCues.length(); i++) {
                sb.append(allCues.optJSONObject(i).optString("t")).append('\n');
            }
        }
        return sb.toString();
    }

    String prompt(Seg s) {
        String ctx = context();
        return "You are a professional film and TV subtitler translating into Arabic.\n"
                + "Watch and listen to this part of the YouTube video, from " + (int) s.start + "s to " + (int) s.end
                + "s of the full video.\n"
                + "Write Arabic subtitles for ALL the speech in this part, whatever the spoken language or dialect.\n"
                + "Rules:\n"
                + "- Translate the meaning, tone and intent into natural, fluent Arabic, exactly like professional cinema "
                + "subtitles. Never word for word. Use what you see on screen and the surrounding dialogue to resolve meaning.\n"
                + "- Render idioms, slang, jokes and cultural references by their real meaning.\n"
                + "- Keep names as pronounced, in Arabic letters.\n"
                + "- One subtitle = one short sentence or phrase, split at the speaker's natural pauses: "
                + "at most 2 lines of about 38 characters, normally 1 to 5 seconds, never more than 6.\n"
                + "- Timing must match the speaker's mouth exactly: \"s\" is the instant the FIRST word is heard, "
                + "\"e\" is the instant the LAST word ends. Never start early, never run into silence after the speech. "
                + "Use ABSOLUTE seconds from the start of the full video (not from the start of this part), to 0.1 s.\n"
                + "- Put the exact original words in \"o\" first, then the Arabic subtitle in \"t\"; time the line by the original words.\n"
                + "- Do not subtitle music, sound effects or silence. If nobody speaks, return [].\n"
                + (ctx.isEmpty() ? "" : "- Previous subtitles, for continuity only (do not repeat them):\n" + ctx)
                + "Return ONLY a JSON array like [{\"s\":12.3,\"e\":15.8,\"o\":\"original words\",\"t\":\"النص\"}].";
    }

    int configLevel = 0;   // 0 = full config, 1 = JSON only, 2 = nothing (for models that reject options)

    JSONArray translate(Seg s) throws Exception {
        Exception last = null;
        for (int round = 0; round < 2; round++) {
            for (String m : new ArrayList<>(models)) {
                try {
                    String text = call(m, s);
                    JSONArray cues = parse(text, s);
                    // Remember the model that worked, first in line next time.
                    models.remove(m);
                    models.add(0, m);
                    prefs.edit().putString("models", String.join(",", models)).apply();
                    return cues;
                } catch (GeminiClient.ApiException e) {
                    last = e;
                    String msg = String.valueOf(e.getMessage());
                    if (e.code == 404 && models.size() > 1) {
                        models.remove(m);
                    } else if (e.code == 400 && configLevel < 2 && !msg.contains("API key")
                            && !msg.toLowerCase().contains("video")) {
                        configLevel++;
                        return translate(s);
                    } else if (e.code == 400 || e.code == 401 || e.code == 403) {
                        throw e;
                    }
                    // 429 / 5xx: try the next model right away
                } catch (org.json.JSONException e) {
                    last = e;                       // odd reply: try another model
                }
            }
            sleep(4000);
        }
        throw last != null ? last : new Exception("no model");
    }

    String call(String model, Seg s) throws Exception {
        JSONObject video = new JSONObject()
                .put("fileData", new JSONObject().put("fileUri", "https://www.youtube.com/watch?v=" + videoId))
                .put("videoMetadata", new JSONObject()
                        .put("startOffset", (int) s.start + "s")
                        .put("endOffset", (int) Math.ceil(s.end) + "s"));
        JSONObject req = new JSONObject().put("contents", new JSONArray().put(new JSONObject()
                .put("role", "user")
                .put("parts", new JSONArray().put(video).put(new JSONObject().put("text", prompt(s))))));
        if (configLevel < 2) {
            JSONObject gc = new JSONObject().put("responseMimeType", "application/json");
            if (configLevel == 0) {
                gc.put("mediaResolution", "MEDIA_RESOLUTION_LOW");
                gc.put("thinkingConfig", model.contains("2.5")
                        ? new JSONObject().put("thinkingBudget", 0)
                        : new JSONObject().put("thinkingLevel", "low"));
            }
            req.put("generationConfig", gc);
        }
        String resp = GeminiClient.httpLong("POST", GeminiClient.BASE + "models/" + model + ":generateContent",
                key, req.toString());
        JSONArray cands = new JSONObject(resp).optJSONArray("candidates");
        if (cands == null || cands.length() == 0) return "[]";
        JSONObject content = cands.getJSONObject(0).optJSONObject("content");
        if (content == null) return "[]";
        JSONArray parts = content.optJSONArray("parts");
        StringBuilder sb = new StringBuilder();
        if (parts != null) {
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.getJSONObject(i);
                if (!p.optBoolean("thought", false)) sb.append(p.optString("text", ""));
            }
        }
        return sb.toString();
    }

    static JSONArray parse(String text, Seg s) throws Exception {
        String t = text.trim();
        int a = t.indexOf('['), b = t.lastIndexOf(']');
        if (a < 0 || b < a) return new JSONArray();
        JSONArray in = new JSONArray(t.substring(a, b + 1));
        // If the model counted from the start of the part instead of the video, shift it.
        double maxS = 0;
        for (int i = 0; i < in.length(); i++) maxS = Math.max(maxS, in.getJSONObject(i).optDouble("s", 0));
        double shift = (s.start > 20 && maxS <= (s.end - s.start) + 3) ? s.start : 0;
        JSONArray out = new JSONArray();
        for (int i = 0; i < in.length(); i++) {
            JSONObject c = in.getJSONObject(i);
            String line = c.optString("t", "").trim();
            if (line.isEmpty() || line.equals("-")) continue;
            double st = c.optDouble("s", -1) + shift, en = c.optDouble("e", -1) + shift;
            if (st < 0) continue;
            if (en <= st) en = st + Math.min(6, 1.2 + line.length() * 0.07);
            if (en - st > 8) en = st + 8;
            out.put(new JSONObject().put("s", st).put("e", en).put("t", line));
        }
        // Sort, and make each line give way to the next one: no overlaps, no lingering.
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < out.length(); i++) list.add(out.getJSONObject(i));
        list.sort((x, y) -> Double.compare(x.optDouble("s"), y.optDouble("s")));
        for (int i = 0; i < list.size(); i++) {
            JSONObject c = list.get(i);
            double st = c.getDouble("s"), en = c.getDouble("e");
            if (en - st < 0.8) en = st + 0.8;
            if (i + 1 < list.size()) en = Math.min(en, list.get(i + 1).getDouble("s") - 0.05);
            if (en <= st) en = st + 0.5;
            c.put("e", en);
        }
        return new JSONArray(list);
    }

    // ---------------------------------------------------------------- cache

    final List<Long> cachedSegs = new ArrayList<>();

    File cacheFile() {
        File dir = new File(getFilesDir(), "subs");
        dir.mkdirs();
        return new File(dir, videoId + ".json");
    }

    void loadCache() {
        try (FileInputStream in = new FileInputStream(cacheFile())) {
            byte[] data = new byte[(int) cacheFile().length()];
            int n = in.read(data);
            JSONObject o = new JSONObject(new String(data, 0, n, StandardCharsets.UTF_8));
            JSONArray c = o.getJSONArray("cues"), d = o.getJSONArray("done");
            synchronized (allCues) {
                for (int i = 0; i < c.length(); i++) allCues.put(c.get(i));
            }
            for (int i = 0; i < d.length(); i++) cachedSegs.add(d.getLong(i));
        } catch (Exception ignored) { }
    }

    void saveCache() {
        try {
            JSONArray d = new JSONArray();
            for (Seg s : segs) if (s.done) d.put((long) s.start);
            JSONObject o;
            synchronized (allCues) {
                o = new JSONObject().put("cues", allCues).put("done", d);
            }
            try (FileOutputStream out = new FileOutputStream(cacheFile())) {
                out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (tts != null) { tts.stop(); tts.shutdown(); tts = null; }
        web.destroy();
        super.onDestroy();
    }
}
