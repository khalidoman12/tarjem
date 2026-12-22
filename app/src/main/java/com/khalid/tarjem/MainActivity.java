package com.khalid.tarjem;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {

    static final int REQ_PERMS = 1;
    static final int REQ_CAPTURE = 2;

    SharedPreferences prefs;
    EditText keyInput, groqInput;
    RadioGroup engineGroup, localModelGroup;
    android.widget.CheckBox smartBox;
    TextView modelStatus;
    RadioGroup modeGroup, speedGroup;
    TextView status;

    int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    TextView label(String text, float size, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(0xFF1F2937);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(14), 0, dp(6));
        return t;
    }

    Button bigButton(String text, int color) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(17);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(14));
        b.setBackground(bg);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56));
        p.topMargin = dp(12);
        b.setLayoutParams(p);
        return b;
    }

    RadioButton radio(String text, int id) {
        RadioButton r = new RadioButton(this);
        r.setText(text);
        r.setTextSize(15);
        r.setId(id);
        return r;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("tarjem", MODE_PRIVATE);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFFF7F8FA);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setPadding(dp(22), dp(36), dp(22), dp(36));
        scroll.addView(root);

        TextView title = label("ترجم", 34, true);
        title.setTextColor(0xFF2563EB);
        root.addView(title);
        TextView sub = label("ترجمة عربية فورية فوق أي فيديو، في اليوتيوب وأي تطبيق ثاني.", 15, false);
        sub.setTextColor(0xFF4B5563);
        root.addView(sub);
        TextView ver = label("النسخة 5.0: ترجمة بالجمل الكاملة بدون إنترنت، مع قياس التأخير", 13, false);
        ver.setTextColor(0xFF6B7280);
        root.addView(ver);

        root.addView(label("مفتاح جيميناي", 17, true));
        keyInput = new EditText(this);
        keyInput.setHint("الصق المفتاح هنا");
        keyInput.setSingleLine(true);
        keyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        keyInput.setText(prefs.getString("key", ""));
        root.addView(keyInput);
        TextView getKey = label("ما عندك مفتاح؟ اضغط هنا وخذه مجاناً من Google AI Studio", 14, false);
        getKey.setTextColor(0xFF2563EB);
        getKey.setOnClickListener(v -> startActivity(new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://aistudio.google.com/apikey"))));
        root.addView(getKey);

        root.addView(label("🎬 شاهد مع ترجمة داخل التطبيق", 17, true));
        TextView filmHint = label("الصق رابط يوتيوب (ترجمة كاملة دقيقة) أو رابط أي موقع فيه فيديو (ترجمة مباشرة):", 14, false);
        filmHint.setTextColor(0xFF4B5563);
        root.addView(filmHint);
        EditText linkInput = new EditText(this);
        linkInput.setHint("رابط المقطع");
        linkInput.setSingleLine(true);
        root.addView(linkInput);
        Button film = bigButton("🎬  افتح الرابط مع ترجمة", 0xFFDC2626);
        film.setOnClickListener(v -> {
            saveSettings();
            String link = linkInput.getText().toString().trim();
            if (link.isEmpty()) {
                android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
                if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence c = cm.getPrimaryClip().getItemAt(0).getText();
                    if (c != null) link = c.toString();
                }
            }
            Intent watch = new Intent(this, WatchActivity.class).putExtra("url", link);
            boolean yt = WatchActivity.findVideoId(watch) != null;
            startActivity(yt ? watch : new Intent(this, BrowserActivity.class).putExtra("url", link));
        });
        root.addView(film);

        root.addView(label("مفتاح Groq (مجاني، الأسرع)", 17, true));
        groqInput = new EditText(this);
        groqInput.setHint("الصق مفتاح Groq هنا");
        groqInput.setSingleLine(true);
        groqInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        groqInput.setText(prefs.getString("groqKey", ""));
        root.addView(groqInput);
        TextView getGroq = label("خذ مفتاح Groq مجاناً بدون بطاقة من هنا", 14, false);
        getGroq.setTextColor(0xFF2563EB);
        getGroq.setOnClickListener(v -> startActivity(new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://console.groq.com/keys"))));
        root.addView(getGroq);

        root.addView(label("المحرك", 17, true));
        engineGroup = new RadioGroup(this);
        engineGroup.addView(radio("داخل الجوال (بدون زحمة ولا تقطيع، أنصح فيه)", 203));
        engineGroup.addView(radio("جيميناي من الإنترنت", 201));
        engineGroup.addView(radio("Groq من الإنترنت", 202));
        String eng = prefs.getString("engine", "local");
        engineGroup.check(eng.equals("gemini") ? 201 : eng.equals("groq") ? 202 : 203);
        root.addView(engineGroup);

        root.addView(label("نموذج الصوت داخل الجوال", 17, true));
        localModelGroup = new RadioGroup(this);
        for (int i = 0; i < ModelStore.MODELS.length; i++) {
            localModelGroup.addView(radio(ModelStore.MODELS[i][2], 300 + i));
        }
        String lm = prefs.getString("localModel", "small");
        for (int i = 0; i < ModelStore.MODELS.length; i++) {
            if (ModelStore.MODELS[i][0].equals(lm)) localModelGroup.check(300 + i);
        }
        localModelGroup.setOnCheckedChangeListener((g, id) -> { saveSettings(); refreshModelStatus(); });
        root.addView(localModelGroup);
        modelStatus = label("", 14, false);
        root.addView(modelStatus);
        Button dl = bigButton("⬇  تنزيل نموذج الصوت (مرة وحدة)", 0xFF7C3AED);
        dl.setOnClickListener(v -> downloadModel());
        root.addView(dl);
        smartBox = new android.widget.CheckBox(this);
        smartBox.setText("صياغة أذكى بجيميناي لما يكون متاح (الترجمة تطلع فوراً، وتتحسن بعد لحظة)");
        smartBox.setTextSize(14);
        smartBox.setChecked(prefs.getBoolean("smart", true));
        root.addView(smartBox);
        refreshModelStatus();

        root.addView(label("طريقة الترجمة", 17, true));
        modeGroup = new RadioGroup(this);
        modeGroup.addView(radio("ترجمة مكتوبة فقط", 101));
        modeGroup.addView(radio("مكتوبة + دبلجة بصوت عربي", 102));
        modeGroup.check(prefs.getBoolean("dub", false) ? 102 : 101);
        root.addView(modeGroup);

        root.addView(label("متى تطلع الترجمة", 17, true));
        speedGroup = new RadioGroup(this);
        speedGroup.addView(radio("فوري: عند أقصر وقفة في الكلام", 2));
        speedGroup.addView(radio("جمل كاملة (أنصح فيه)", 3));
        speedGroup.addView(radio("جمل طويلة: أدق، وتأخير أكثر", 6));
        int chunk = prefs.getInt("chunk", 3);
        if (chunk != 2 && chunk != 3 && chunk != 6) chunk = 3;
        speedGroup.check(chunk);
        root.addView(speedGroup);

        Button start = bigButton("▶  تشغيل الترجمة العائمة", 0xFF2563EB);
        start.setOnClickListener(v -> startFlow());
        root.addView(start);

        Button stop = bigButton("■  إيقاف", 0xFF6B7280);
        stop.setOnClickListener(v -> {
            startService(new Intent(this, CaptureService.class).setAction(CaptureService.ACTION_STOP));
            status.setText("توقفت الترجمة.");
        });
        root.addView(stop);

        Button test = bigButton("اختبار المفتاح", 0xFF10B981);
        test.setOnClickListener(v -> testKey());
        root.addView(test);

        status = label("", 15, false);
        status.setGravity(Gravity.CENTER);
        root.addView(status);

        TextView tips = label("نصائح:\n"
                + "• لما يطلب منك مشاركة الشاشة، اختر «الشاشة بأكملها».\n"
                + "• اسحب شريط الترجمة لفوق أو تحت عشان ما يغطي الفيديو.\n"
                + "• في الدبلجة، نزّل صوت الفيديو شوي عشان تسمع الصوت العربي.\n"
                + "• الكلام الرمادي هو اللي سمعه التطبيق، وبعد لحظة تطلع ترجمته بالعربي.\n"
                + "• «تأخير» في الشريط = الوقت من نهاية الجملة لين تطلع ترجمتها.\n"
                + "• بعض التطبيقات المحمية مثل نتفليكس تمنع التقاط صوتها، والشريط بيقولك إذا ما وصله صوت.", 14, false);
        tips.setTextColor(0xFF4B5563);
        root.addView(tips);

        setContentView(scroll);
    }

    void saveSettings() {
        prefs.edit()
                .putString("key", keyInput.getText().toString().trim())
                .putString("groqKey", groqInput.getText().toString().trim())
                .putString("engine", engineGroup.getCheckedRadioButtonId() == 202 ? "groq"
                        : engineGroup.getCheckedRadioButtonId() == 201 ? "gemini" : "local")
                .putString("localModel", ModelStore.MODELS[Math.max(0, Math.min(ModelStore.MODELS.length - 1,
                        localModelGroup.getCheckedRadioButtonId() - 300))][0])
                .putBoolean("smart", smartBox.isChecked())
                .putBoolean("dub", modeGroup.getCheckedRadioButtonId() == 102)
                .putInt("chunk", speedGroup.getCheckedRadioButtonId() > 0 ? speedGroup.getCheckedRadioButtonId() : 3)
                .apply();
    }

    void startFlow() {
        saveSettings();
        boolean isLocal = "local".equals(prefs.getString("engine", "local"));
        if (isLocal && !ModelStore.ready(this, prefs.getString("localModel", "small"))) {
            status.setText("نزّل نموذج الصوت أول من الزر البنفسجي.");
            return;
        }
        if (!isLocal && prefs.getString("key", "").isEmpty() && prefs.getString("groqKey", "").isEmpty()) {
            status.setText("حط مفتاح جيميناي أو Groq أول.");
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            status.setText("فعّل «الظهور فوق التطبيقات» لترجم، وبعدها ارجع واضغط تشغيل.");
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        List<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMS);
            return;
        }
        requestCapture();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_PERMS) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestCapture();
        } else {
            status.setText("لازم تسمح بالصوت عشان أقدر أسمع الفيديو وأترجمه.");
        }
    }

    void requestCapture() {
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        Intent i = Build.VERSION.SDK_INT >= 34
                ? mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : mpm.createScreenCaptureIntent();
        startActivityForResult(i, REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) {
            status.setText("لازم توافق على المشاركة عشان أسمع صوت الفيديو.");
            return;
        }
        Intent s = new Intent(this, CaptureService.class)
                .setAction(CaptureService.ACTION_START)
                .putExtra("code", resultCode)
                .putExtra("data", data);
        startForegroundService(s);
        status.setText("شغّال! افتح اليوتيوب أو أي تطبيق فيديو.");
        moveTaskToBack(true);
    }

    void refreshModelStatus() {
        if (modelStatus == null) return;
        String id = prefs.getString("localModel", "small");
        modelStatus.setText(ModelStore.ready(this, id) ? "✓ النموذج جاهز على جوالك" : "النموذج ما نزل للحين");
    }

    volatile boolean downloading = false;

    void downloadModel() {
        saveSettings();
        if (downloading) return;
        String id = prefs.getString("localModel", "small");
        if (ModelStore.ready(this, id)) { refreshModelStatus(); return; }
        downloading = true;
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        modelStatus.setText("جاري التنزيل… خلّ التطبيق مفتوح");
        new Thread(() -> {
            String msg;
            try {
                ModelStore.download(this, id, pct -> runOnUiThread(() ->
                        modelStatus.setText(pct >= 0 ? "جاري التنزيل… " + pct + "%" : "جاري التنزيل…")));
                msg = "✓ النموذج جاهز على جوالك. اختر «داخل الجوال» واضغط تشغيل.";
            } catch (Exception e) {
                msg = "✗ ما كمل التنزيل (" + e.getMessage() + ")، تأكد من الإنترنت وجرّب مرة ثانية";
            }
            downloading = false;
            final String m = msg;
            runOnUiThread(() -> {
                modelStatus.setText(m);
                getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }).start();
    }

    void testKey() {
        saveSettings();
        String key = prefs.getString("key", "");
        String groq = prefs.getString("groqKey", "");
        if (key.isEmpty() && groq.isEmpty()) {
            status.setText("حط مفتاح جيميناي أو Groq أول.");
            return;
        }
        status.setText("جاري الاختبار…");
        new Thread(() -> {
            StringBuilder report = new StringBuilder();
            if (!key.isEmpty()) {
                try {
                    String[] models = GeminiClient.pickModels(key).split(",");
                    List<String> working = new ArrayList<>(), broken = new ArrayList<>();
                    for (int i = 0; i < models.length && i < 6; i++) {
                        final String part = "جاري اختبار " + models[i] + "…";
                        runOnUiThread(() -> status.setText(part));
                        String err = GeminiClient.ping(key, models[i]);
                        if (err.isEmpty()) {
                            working.add(models[i]);
                            report.append("✓ ").append(models[i]).append("\n");
                        } else {
                            if (!err.startsWith("404")) broken.add(models[i]);
                            report.append("✗ ").append(models[i]).append(" — ").append(err).append("\n");
                        }
                    }
                    for (int i = 6; i < models.length; i++) broken.add(models[i]);
                    List<String> ordered = new ArrayList<>(working);
                    ordered.addAll(broken);
                    prefs.edit().putString("models", String.join(",", ordered)).apply();
                    report.insert(0, working.isEmpty() ? "جيميناي: ولا نموذج اشتغل\n" : "جيميناي شغّال ✓\n");
                } catch (GeminiClient.ApiException e) {
                    report.append("جيميناي ✗ ").append(e.arabic()).append("\n");
                } catch (Exception e) {
                    report.append("جيميناي ✗ تأكد من الإنترنت\n");
                }
            }
            if (!groq.isEmpty()) {
                runOnUiThread(() -> status.setText("جاري اختبار Groq…"));
                String err = GroqClient.ping(groq);
                report.append(err.isEmpty()
                        ? "\nGroq شغّال ✓ (" + GroqClient.chatModel + ")\n"
                        : "\nGroq ✗ " + err + "\n");
            }
            final String m = report.toString();
            runOnUiThread(() -> status.setText(m));
        }).start();
    }
}
