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
    EditText keyInput;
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

        root.addView(label("طريقة الترجمة", 17, true));
        modeGroup = new RadioGroup(this);
        modeGroup.addView(radio("ترجمة مكتوبة فقط", 101));
        modeGroup.addView(radio("مكتوبة + دبلجة بصوت عربي", 102));
        modeGroup.check(prefs.getBoolean("dub", false) ? 102 : 101);
        root.addView(modeGroup);

        root.addView(label("السرعة أو الدقة", 17, true));
        speedGroup = new RadioGroup(this);
        speedGroup.addView(radio("أسرع (جمل قصيرة)", 4));
        speedGroup.addView(radio("متوازن", 6));
        speedGroup.addView(radio("أدق (أنصح فيه، تأخير أكثر شوي)", 9));
        speedGroup.check(prefs.getInt("chunk", 9));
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
                + "• بعض التطبيقات المحمية مثل نتفليكس تمنع التقاط صوتها.", 14, false);
        tips.setTextColor(0xFF4B5563);
        root.addView(tips);

        setContentView(scroll);
    }

    void saveSettings() {
        prefs.edit()
                .putString("key", keyInput.getText().toString().trim())
                .putBoolean("dub", modeGroup.getCheckedRadioButtonId() == 102)
                .putInt("chunk", speedGroup.getCheckedRadioButtonId() > 0 ? speedGroup.getCheckedRadioButtonId() : 9)
                .apply();
    }

    void startFlow() {
        saveSettings();
        if (prefs.getString("key", "").isEmpty()) {
            status.setText("حط مفتاح جيميناي أول.");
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

    void testKey() {
        saveSettings();
        String key = prefs.getString("key", "");
        if (key.isEmpty()) {
            status.setText("حط مفتاح جيميناي أول.");
            return;
        }
        status.setText("جاري الاختبار…");
        new Thread(() -> {
            String msg;
            try {
                String[] models = GeminiClient.pickModels(key).split(",");
                StringBuilder report = new StringBuilder();
                List<String> working = new ArrayList<>(), broken = new ArrayList<>();
                for (int i = 0; i < models.length && i < 6; i++) {
                    final String part = "جاري اختبار " + models[i] + "…";
                    runOnUiThread(() -> status.setText(part));
                    String err = GeminiClient.ping(key, models[i]);
                    if (err.isEmpty()) {
                        working.add(models[i]);
                        report.append("✓ ").append(models[i]).append("\n");
                    } else {
                        broken.add(models[i]);
                        report.append("✗ ").append(models[i]).append(" — ").append(err).append("\n");
                    }
                }
                for (int i = 6; i < models.length; i++) broken.add(models[i]);
                List<String> ordered = new ArrayList<>(working);
                ordered.addAll(broken);
                prefs.edit().putString("models", String.join(",", ordered)).apply();
                msg = (working.isEmpty()
                        ? "✗ ولا نموذج اشتغل. صوّر هالشاشة وأرسلها:\n"
                        : "✓ المفتاح شغّال، وبيستخدم: " + working.get(0) + "\n") + report;
            } catch (GeminiClient.ApiException e) {
                msg = "✗ " + e.arabic();
            } catch (Exception e) {
                msg = "✗ تأكد من الإنترنت";
            }
            final String m = msg;
            runOnUiThread(() -> status.setText(m));
        }).start();
    }
}
