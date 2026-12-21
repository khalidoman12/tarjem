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
    String groqKey = "";
    volatile String lastEngine = "";
    volatile String lastError = "";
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
        textSize = prefs.getFloat("textSize", 20f);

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
        candidates = new java.util.ArrayList<>(java.util.Arrays.asList(list.split(",")));
        if (candidates.isEmpty()) candidates.add(GeminiClient.FALLBACK_MODEL);
        model = candidates.get(0);
    }

    /** Moves to the next candidate model; returns false when every one has been tried. */
    boolean nextModel() {
        int i = candidates.indexOf(model);
        if (i < 0 || i + 1 >= candidates.size()) return false;
        model = candidates.get(i + 1);
        setStatus("يجرب " + model);
        return true;
    }

    /** Gemini first (or Groq first if chosen); whichever fails, the other one takes the clip. */
    String translateClip(byte[] pcm) throws Exception {
        byte[] wav = wav(pcm);
        String ctx = String.join("\n", history);
        boolean groqFirst = !"gemini".equals(prefs.getString("engine", "groq"));
        boolean hasGemini = !key.isEmpty(), hasGroq = !groqKey.isEmpty();
        Exception last = null;
        for (int round = 0; round < 2; round++) {
            boolean useGroq = (round == 0) == groqFirst;
            if (useGroq ? !hasGroq : !hasGemini) continue;
            try {
                if (useGroq) {
                    String t = GroqClient.translate(groqKey, wav, ctx);
                    lastEngine = "Groq";
                    return t;
                } else {
                    String t = GeminiClient.translate(key, model, wav, ctx);
                    lastEngine = "Gemini";
                    if (failures > 0) {
                        failures = 0;
                        java.util.List<String> reordered = new java.util.ArrayList<>(candidates);
                        reordered.remove(model);
                        reordered.add(0, model);
                        candidates = reordered;
                        prefs.edit().putString("models", String.join(",", reordered)).apply();
                    }
                    return t;
                }
            } catch (GeminiClient.ApiException e) {
                last = e;
                lastError = (useGroq ? "Groq" : model) + " " + e.code + ": " + GeminiClient.detail(e.getMessage());
                if (!useGroq && (e.code == 404 || e.code >= 500 || e.code == 429)) {
                    failures++;
                    if (!nextModel()) {
                        model = candidates.get(0);
                        failures = 0;
                    }
                }
            } catch (Exception e) {
                last = e;
                lastError = (useGroq ? "Groq" : "Gemini") + ": " + e.getClass().getSimpleName();
            }
        }
        if (last == null) throw new IllegalStateException("no key");
        throw last;
    }

    void workerLoop() {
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
                if (!text.isEmpty() && running && !paused) {
                    history.add(text);
                    while (history.size() > 3) history.removeFirst();
                    showText(text);
                    speak(text);
                }
                if (running) setStatus(paused ? "متوقف مؤقتاً" : "يستمع… (" + lastEngine + ")");
            } catch (GeminiClient.ApiException e) {
                showText(e.arabic() + "\n" + lastError);
                if (e.code == 429) {
                    try { Thread.sleep(5000); } catch (InterruptedException ignored) { }
                    queue.clear();
                }
                if (running) setStatus("يستمع…");
            } catch (Exception e) {
                showText("مشكلة في الاتصال بالإنترنت\n" + lastError);
                if (running) setStatus("يستمع…");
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
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(dp(10), dp(2), dp(10), dp(2));
        b.setClickable(true);
        return b;
    }

    void setupOverlay() {
        wm = getSystemService(WindowManager.class);

        overlay = new FrameLayout(this);
        overlay.setPadding(dp(12), 0, dp(12), 0);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xB3000000);
        bg.setCornerRadius(dp(16));
        box.setBackground(bg);
        box.setPadding(dp(10), dp(4), dp(10), dp(8));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        statusText = new TextView(this);
        statusText.setText("● يجهّز…");
        statusText.setTextColor(0xFF9BE89B);
        statusText.setTextSize(12);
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
        subText.setTypeface(Typeface.DEFAULT_BOLD);
        subText.setGravity(Gravity.CENTER);
        subText.setTextDirection(View.TEXT_DIRECTION_RTL);
        subText.setShadowLayer(4, 0, 2, Color.BLACK);
        subText.setLineSpacing(0, 1.15f);
        subText.setPadding(0, dp(2), 0, dp(2));
        subText.setText("جاهز… شغّل أي مقطع");

        box.addView(bar);
        box.addView(subText);
        overlay.addView(box, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        smaller.setOnClickListener(v -> changeSize(-2));
        bigger.setOnClickListener(v -> changeSize(2));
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
        textSize = Math.max(14, Math.min(36, textSize + delta));
        subText.setTextSize(textSize);
        prefs.edit().putFloat("textSize", textSize).apply();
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
