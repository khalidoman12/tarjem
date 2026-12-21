package com.khalid.tarjem;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.util.LinkedList;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

/** Captures the phone's media audio, sends it to Gemini, and shows Arabic subtitles in a floating bar. */
public class CaptureService extends Service {

    static final String ACTION_START = "start";
    static final String ACTION_STOP = "stop";
    static final String CHANNEL = "tarjem";
    static final int RATE = 16000;

    final Handler main = new Handler(Looper.getMainLooper());
    final LinkedBlockingDeque<byte[]> queue = new LinkedBlockingDeque<>();
    final LinkedList<String> history = new LinkedList<>();

    SharedPreferences prefs;
    MediaProjection projection;
    AudioRecord recorder;
    volatile boolean running = false;
    volatile boolean paused = false;
    boolean stopped = false;

    String key;
    volatile String model;
    java.util.List<String> candidates = new java.util.ArrayList<>();
    int failures = 0;
    final java.util.Map<String, Long> cooldownUntil = new java.util.HashMap<>();
    String groqKey = "";
    LocalEngine local;
    boolean smart;
    volatile int seq = 0;
    final java.util.concurrent.ExecutorService polisher = java.util.concurrent.Executors.newSingleThreadExecutor();
    volatile String lastEngine = "";
    volatile String lastError = "";
    int errorStreak = 0;
    int chunkSec;
    boolean dub;
    float textSize;

    WindowManager wm;
    FrameLayout overlay;
    WindowManager.LayoutParams lp;
    TextView subText, statusText, pauseBtn;

    TextToSpeech tts;
    volatile boolean ttsReady = false;

    final Runnable clearText = () -> {
        if (subText != null) subText.setVisibility(View.GONE);
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopAll();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            stopAll();
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;

        startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);

        int code = intent.getIntExtra("code", 0);
        Intent data = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra("data", Intent.class)
                : intent.getParcelableExtra("data");
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        try {
            projection = mpm.getMediaProjection(code, data);
        } catch (Exception e) {
            projection = null;
        }
        if (projection == null) {
            stopAll();
            return START_NOT_STICKY;
        }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                main.post(CaptureService.this::stopAll);
            }
        }, main);

        prefs = getSharedPreferences("tarjem", MODE_PRIVATE);
        key = prefs.getString("key", "");
        groqKey = prefs.getString("groqKey", "");
        model = prefs.getString("model", "");
        chunkSec = prefs.getInt("chunk", 3);
        if (chunkSec > 6) chunkSec = 3;
        dub = prefs.getBoolean("dub", false);
        textSize = prefs.getFloat("subSize", 15f);

        setupOverlay();
        if (dub) setupTts();
        running = true;
        if (!startCapture()) return START_NOT_STICKY;
        new Thread(this::workerLoop, "tarjem-worker").start();
        return START_NOT_STICKY;
    }

    // ---------------------------------------------------------------- audio

    boolean startCapture() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showText("لازم تسمح للتطبيق بالصوت من الإعدادات");
            return false;
        }
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            recorder = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(min, 6400) * 4)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();
            recorder.startRecording();
        } catch (Exception e) {
            showText("ما قدرت ألتقط الصوت: " + e.getMessage());
            return false;
        }
        new Thread(this::captureLoop, "tarjem-capture").start();
        return true;
    }

    /** Reads 100 ms blocks and cuts clips at natural pauses, between chunkSec and chunkSec+4 seconds. */
    void captureLoop() {
        short[] buf = new short[RATE / 10];
        ByteArrayOutputStream clip = new ByteArrayOutputStream();
        int blocks = 0, quietRun = 0;
        boolean speech = false;
        int minBlocks = chunkSec * 10;
        int maxBlocks = (chunkSec + 3) * 10;
        while (running) {
            AudioRecord r = recorder;
            if (r == null) break;
            int n = r.read(buf, 0, buf.length);
            if (n <= 0) {
                try { Thread.sleep(20); } catch (InterruptedException ignored) { }
                continue;
            }
            if (paused) {
                clip.reset(); blocks = 0; quietRun = 0; speech = false;
                continue;
            }
            double sum = 0;
            for (int i = 0; i < n; i++) {
                short s = buf[i];
                sum += (double) s * s;
                clip.write(s & 0xff);
                clip.write((s >> 8) & 0xff);
            }
            double rms = Math.sqrt(sum / n);
            blocks++;
            if (rms > 250) { speech = true; quietRun = 0; } else { quietRun++; }

            boolean cut = (blocks >= minBlocks && quietRun >= 2) || blocks >= maxBlocks;
            if (cut) {
                if (speech) {
                    while (queue.size() >= 2) queue.pollFirst();
                    queue.offerLast(clip.toByteArray());
                }
                clip.reset(); blocks = 0; quietRun = 0; speech = false;
            }
        }
    }

    void loadModels(boolean refresh) {
        String list = prefs.getString("models", "");
        if (refresh || list.isEmpty()) {
            try {
                list = GeminiClient.pickModels(key);
            } catch (GeminiClient.ApiException e) {
                showText(e.arabic());
            } catch (Exception ignored) { }
            if (list == null || list.isEmpty()) list = GeminiClient.FALLBACK_MODEL;
            prefs.edit().putString("models", list).apply();
        }
        candidates = new java.util.ArrayList<>();
        for (String id : list.split(",")) {
            if (!id.isEmpty() && GeminiClient.score(id) >= 0 && !candidates.contains(id)) candidates.add(id);
        }
        if (candidates.isEmpty()) candidates.add(GeminiClient.FALLBACK_MODEL);
        model = candidates.get(0);
    }

    /** Best candidate that is not resting after a "busy" reply; null if all are resting. */
    String availableModel() {
        long now = System.currentTimeMillis();
        for (String m : candidates) {
            Long until = cooldownUntil.get(m);
            if (until == null || until < now) return m;
        }
        return null;
    }

    /** Busy or slow: rest this model for a minute and use the next one meanwhile. */
    void rest(String m, long ms) {
        cooldownUntil.put(m, System.currentTimeMillis() + ms);
    }

    /** Gone for good (404): drop it from the list and remember that. */
    void drop(String m) {
        if (candidates.size() <= 1) return;
        candidates.remove(m);
        prefs.edit().putString("models", String.join(",", candidates)).apply();
    }

    /** Gemini first (or Groq first if chosen); busy models rest and the next one takes over at once. */
    String translateClip(byte[] pcm) throws Exception {
        byte[] wav = wav(pcm);
        String ctx = String.join("\n", history);
        boolean groqFirst = "groq".equals(prefs.getString("engine", "local"));
        boolean hasGemini = !key.isEmpty(), hasGroq = !groqKey.isEmpty();
        Exception last = null;
        for (int round = 0; round < 2; round++) {
            boolean useGroq = (round == 0) == groqFirst;
            if (useGroq) {
                if (!hasGroq) continue;
                try {
                    String t = GroqClient.translate(groqKey, wav, ctx);
                    lastEngine = "Groq";
                    return t;
                } catch (Exception e) {
                    last = e;
                    lastError = "Groq: " + describe(e);
                }
                continue;
            }
            if (!hasGemini) continue;
            // Up to three Gemini models for this one clip, skipping busy ones.
            for (int attempt = 0; attempt < 3; attempt++) {
                String m = availableModel();
                if (m == null) break;
                try {
                    String t = GeminiClient.translate(key, m, wav, ctx);
                    model = m;
                    lastEngine = shortName(m);
                    return t;
                } catch (GeminiClient.ApiException e) {
                    last = e;
                    lastError = m + " " + e.code;
                    if (e.code == 404) drop(m);
                    else if (e.code == 503 || e.code == 500 || e.code == 502 || e.code == 504) rest(m, 60_000);
                    else if (e.code == 429) rest(m, 90_000);
                    else throw e;                       // key problems etc.: report, don't hop
                } catch (java.net.SocketTimeoutException e) {
                    last = e;
                    lastError = m + " بطيء";
                    rest(m, 45_000);
                }
            }
        }
        if (last == null) throw new IllegalStateException("no key");
        throw last;
    }

    static String shortName(String m) {
        return m.replace("gemini-", "").replace("-latest", "");
    }

    static String describe(Exception e) {
        if (e instanceof GeminiClient.ApiException) return String.valueOf(((GeminiClient.ApiException) e).code);
        return e.getClass().getSimpleName();
    }

    /** Fully on-device path: hear on the phone, translate on the phone, optionally polish with Gemini. */
    void localLoop() {
        String modelId = prefs.getString("localModel", "small");
        if (!ModelStore.ready(this, modelId)) {
            showText("نزّل نموذج الصوت من داخل «ترجم» أول");
            return;
        }
        setStatus("يحمّل النموذج…");
        try {
            local = new LocalEngine(this, modelId);
        } catch (Throwable t) {
            showText("ما قدرت أشغّل النموذج: " + t.getMessage());
            return;
        }
        if (!local.ok()) {
            showText("ملف النموذج خربان، نزّله مرة ثانية");
            return;
        }
        smart = prefs.getBoolean("smart", true) && !key.isEmpty();
        if (smart) loadModels(false);
        setStatus("يستمع… (داخل الجوال)");
        while (running) {
            byte[] pcm;
            try {
                pcm = queue.pollFirst(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }
            if (pcm == null || paused) continue;
            setStatus("يسمع…");
            try {
                String[] heard = local.hear(pcm);
                String lang = heard[0], said = heard[1];
                if (said.isEmpty()) { setStatus("يستمع… (داخل الجوال)"); continue; }
                String quick = local.translate(lang, said);
                final int my = ++seq;
                final String ctx = String.join("\n", history);
                if (running && !paused && !quick.isEmpty()) {
                    showText(quick);
                    if (!smart) speak(quick);
                }
                history.add(quick);
                while (history.size() > 3) history.removeFirst();
                if (smart) {
                    // A smarter wording replaces the quick one a moment later, if the service answers in time.
                    polisher.execute(() -> {
                        String m = availableModel();
                        String better = "";
                        if (m != null) {
                            try {
                                better = GeminiClient.translateText(key, m, lang, said, ctx);
                            } catch (GeminiClient.ApiException e) {
                                if (e.code == 404) drop(m);
                                else rest(m, e.code == 429 ? 90_000 : 60_000);
                            } catch (Exception e) {
                                rest(m, 30_000);
                            }
                        }
                        if (my == seq && running && !paused) {
                            if (!better.isEmpty()) {
                                showText(better);
                                try { history.set(history.size() - 1, better); } catch (Exception ignored) { }
                                speak(better);
                            } else {
                                speak(quick);
                            }
                        }
                    });
                }
                setStatus("يستمع… (داخل الجوال" + (smart ? " + جيميناي" : "") + ")");
            } catch (Exception e) {
                setStatus("خطأ بسيط، أكمل… " + e.getClass().getSimpleName());
            }
        }
    }

    void workerLoop() {
        if ("local".equals(prefs.getString("engine", "local"))) {
            localLoop();
            return;
        }
        setStatus("يجهّز…");
        if (!key.isEmpty()) loadModels(false);
        if (key.isEmpty() && groqKey.isEmpty()) {
            showText("حط مفتاح جيميناي أو Groq في التطبيق أول");
            return;
        }
        setStatus("يستمع…");
        while (running) {
            byte[] pcm;
            try {
                pcm = queue.pollFirst(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }
            if (pcm == null || paused) continue;
            setStatus("يترجم…");
            try {
                String text = translateClip(pcm);
                errorStreak = 0;
                if (!text.isEmpty() && running && !paused) {
                    history.add(text);
                    while (history.size() > 3) history.removeFirst();
                    showText(text);
                    speak(text);
                }
                if (running) setStatus(paused ? "متوقف مؤقتاً" : "يستمع… " + lastEngine);
            } catch (GeminiClient.ApiException e) {
                errorStreak++;
                if (e.code == 400 || e.code == 401 || e.code == 403) {
                    showText(e.arabic());                // real problem with the key: say it clearly
                } else {
                    setStatus("الخدمة زحمة، أحاول… " + lastError);
                    if (errorStreak >= 4) showText("جيميناي زحمة الحين… أكمل أول ما يرد");
                }
                if (e.code == 429 || availableModel() == null) {
                    try { Thread.sleep(4000); } catch (InterruptedException ignored) { }
                }
                queue.clear();                           // drop stale clips: stay in sync with the video
            } catch (Exception e) {
                errorStreak++;
                setStatus("الاتصال بطيء، أحاول… " + lastError);
                if (errorStreak >= 4) showText("الإنترنت بطيء… أكمل أول ما يرجع");
                queue.clear();
            }
        }
    }

    static String shortDetail(String body) {
        try {
            String m = new org.json.JSONObject(body).getJSONObject("error").optString("message");
            return m.length() > 120 ? m.substring(0, 120) : m;
        } catch (Exception e) {
            return "";
        }
    }

    static byte[] wav(byte[] pcm) {
        int len = pcm.length;
        byte[] out = new byte[44 + len];
        int byteRate = RATE * 2;
        writeStr(out, 0, "RIFF");
        writeInt(out, 4, 36 + len);
        writeStr(out, 8, "WAVE");
        writeStr(out, 12, "fmt ");
        writeInt(out, 16, 16);
        out[20] = 1; out[21] = 0;           // PCM
        out[22] = 1; out[23] = 0;           // mono
        writeInt(out, 24, RATE);
        writeInt(out, 28, byteRate);
        out[32] = 2; out[33] = 0;           // block align
        out[34] = 16; out[35] = 0;          // bits per sample
        writeStr(out, 36, "data");
        writeInt(out, 40, len);
        System.arraycopy(pcm, 0, out, 44, len);
        return out;
    }

    static void writeStr(byte[] b, int off, String s) {
        for (int i = 0; i < 4; i++) b[off + i] = (byte) s.charAt(i);
    }

    static void writeInt(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }

    // ---------------------------------------------------------------- dubbing

    void setupTts() {
        tts = new TextToSpeech(this, status -> {
            if (status != TextToSpeech.SUCCESS || tts == null) {
                showText("ما في محرك صوت للدبلجة على الجوال");
                return;
            }
            int r = tts.setLanguage(new Locale("ar"));
            // USAGE_ASSISTANT is not captured, so the dubbing is never translated again.
            tts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            tts.setSpeechRate(1.1f);
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                showText("نزّل الصوت العربي من إعدادات تحويل النص إلى كلام");
            } else {
                ttsReady = true;
            }
        });
    }

    void speak(String text) {
        if (dub && ttsReady && tts != null) {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u" + System.nanoTime());
        }
    }

    // ---------------------------------------------------------------- overlay

    int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    TextView button(String label) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAlpha(0.8f);
        b.setPadding(dp(7), dp(1), dp(7), dp(1));
        b.setClickable(true);
        return b;
    }

    void setupOverlay() {
        wm = getSystemService(WindowManager.class);

        overlay = new FrameLayout(this);
        int side = getResources().getDisplayMetrics().widthPixels / 10;
        overlay.setPadding(side, 0, side, 0);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x99000000);
        bg.setCornerRadius(dp(10));
        box.setBackground(bg);
        box.setPadding(dp(8), dp(2), dp(8), dp(4));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        statusText = new TextView(this);
        statusText.setText("● يجهّز…");
        statusText.setTextColor(0xFF9BE89B);
        statusText.setTextSize(10);
        bar.addView(statusText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        TextView smaller = button("A−");
        TextView bigger = button("A+");
        pauseBtn = button("⏸");
        TextView close = button("✕");
        bar.addView(smaller);
        bar.addView(bigger);
        bar.addView(pauseBtn);
        bar.addView(close);

        subText = new TextView(this);
        subText.setTextColor(Color.WHITE);
        subText.setTextSize(textSize);
        subText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        subText.setGravity(Gravity.CENTER);
        subText.setTextDirection(View.TEXT_DIRECTION_RTL);
        subText.setShadowLayer(4, 0, 2, Color.BLACK);
        subText.setLineSpacing(0, 1.05f);
        subText.setMaxLines(3);
        subText.setPadding(0, dp(2), 0, dp(2));
        subText.setText("جاهز… شغّل أي مقطع");

        box.addView(bar);
        box.addView(subText);
        overlay.addView(box, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        smaller.setOnClickListener(v -> changeSize(-1));
        bigger.setOnClickListener(v -> changeSize(1));
        pauseBtn.setOnClickListener(v -> togglePause());
        close.setOnClickListener(v -> stopAll());

        lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.y = prefs.getInt("overlayY", dp(140));

        // Drag the bar up or down to place it where it doesn't cover the video.
        overlay.setOnTouchListener(new View.OnTouchListener() {
            float downY;
            int startY;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY = e.getRawY();
                        startY = lp.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        lp.y = Math.max(0, startY - (int) (e.getRawY() - downY));
                        wm.updateViewLayout(overlay, lp);
                        return true;
                    case MotionEvent.ACTION_UP:
                        prefs.edit().putInt("overlayY", lp.y).apply();
                        return true;
                }
                return false;
            }
        });

        wm.addView(overlay, lp);
    }

    void changeSize(int delta) {
        textSize = Math.max(11, Math.min(30, textSize + delta));
        subText.setTextSize(textSize);
        prefs.edit().putFloat("subSize", textSize).apply();
    }

    void togglePause() {
        paused = !paused;
        queue.clear();
        if (paused && tts != null) tts.stop();
        pauseBtn.setText(paused ? "▶" : "⏸");
        setStatus(paused ? "متوقف مؤقتاً" : "يستمع…");
    }

    void setStatus(String s) {
        main.post(() -> {
            if (statusText != null) statusText.setText("● " + s);
        });
    }

    void showText(String t) {
        main.post(() -> {
            if (subText == null) return;
            subText.setText(t);
            subText.setVisibility(View.VISIBLE);
            main.removeCallbacks(clearText);
            main.postDelayed(clearText, 6000);
        });
    }

    // ---------------------------------------------------------------- lifecycle

    Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "الترجمة", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, CaptureService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("ترجم شغّال")
                .setContentText("يترجم صوت الفيديو إلى العربي")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                        "إيقاف", stop).build())
                .build();
    }

    void stopAll() {
        if (stopped) return;
        stopped = true;
        running = false;
        queue.clear();
        try {
            if (recorder != null) {
                recorder.stop();
                recorder.release();
            }
        } catch (Exception ignored) { }
        recorder = null;
        try {
            if (projection != null) projection.stop();
        } catch (Exception ignored) { }
        projection = null;
        main.removeCallbacks(clearText);
        try {
            if (overlay != null && wm != null) wm.removeView(overlay);
        } catch (Exception ignored) { }
        overlay = null;
        polisher.shutdownNow();
        final LocalEngine le = local;
        local = null;
        if (le != null) new Thread(() -> { try { Thread.sleep(1500); } catch (Exception ignored) { } le.close(); }).start();
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopAll();
        super.onDestroy();
    }
}
