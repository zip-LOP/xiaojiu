package com.jiujiu.assistant;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.TextUtils;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.graphics.drawable.Drawable;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Locale;

public class MainActivity extends Activity {

    static final String DEF_HOST = ""; // 自部署版：不预置地址，收件人在设置里填自己的模型服务器
    static final String DEF_MODEL = ""; // 自部署版：不预置模型名，收件人填自己服务器上的模型

    SharedPreferences sp;
    ArrayList<JSONObject> convs = new ArrayList<>();
    long curId;
    static boolean busy = false;
    boolean rendering = false;
    /** 批量重建聊天区时为 true：抑制逐条 scrollBottom 与入场动画，避免 O(n²) 布局。 */
    boolean bulkRender = false;
    /** 当前会话的渲染起点（-1 = 默认只渲染最近 PAGE_MSGS 条）。 */
    int renderFrom = -1;
    static final int PAGE_MSGS = 50;
    boolean night = false;
    String pendingImg = null;
    Bitmap avatar;
    /** 每会话头像缓存：convId -> 圆形 Bitmap（2026-12-28 每会话头像）。 */
    final java.util.HashMap<Long, Bitmap> convAvatars = new java.util.HashMap<>();
    /** 待设置头像的会话（选图回调用）；null=全局头像。 */
    Long pendingConvAvatarId;
    int panelW;
    String searchQuery = "";
    TextToSpeech tts;

    int BG, HEAD, BAR, CARD, BUB_A, BUB_U, TXT, TXT_U, DIM, LINE, ACCENT, GOOD, BAD, HINT, SEL;

    FrameLayout rootLayout, drawerLayer;
    View scrimView;
    LinearLayout panel, msgBox, listBox;
    ScrollView scroll;
    EditText input;
    TextView titleTop, statusText, themeBtn, sendBtn;
    TextView ttsBtn;
    boolean ttsSpeaking = false;
    View barDiv;
    FrameLayout emojiLayer;
    LinearLayout emojiGrid;
    LinearLayout emojiGridHolder;

    int userAvColor = 0xFF4C4C4C;

    EditText fHost, fModel, fKey, fSys, fServe, fKb, fHHost, fHKey;
    CheckBox fWeb, fTime;

    // 设置页三档分组：只显示当前线路用得到的字段，别让人面对一堆空白框。
    LinearLayout sgLocal, sgRemote, sgHermes;
    TextView[] sgTabs;

    final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences("jiu", MODE_PRIVATE);
        night = resolveNight();
        applyTheme();
        loadAvatarField();
        loadConvs();
        initTts();
        buildUi();
        renderChat();
        renderList();
        if (engine().equals("local")) bootLocal();
        // 前台常驻服务：退后台/划掉后进程仍在前台优先级，
        // 在途的流式回复不被系统冻结或杀掉（见 KeepAliveService）。
        try {
            Intent si = new Intent(this, KeepAliveService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(si);
            else startService(si);
        } catch (Throwable ignore) { }
        // Android 13+：通知权限只影响常驻通知是否可见，服务本身照常工作。
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(
                    new String[] { "android.permission.POST_NOTIFICATIONS" }, 91); }
            catch (Throwable ignore) { }
        }
        // 2026-12-27 自部署版：全新安装的首启引导（老用户有 convs 数据，不弹）。
        if (!sp.contains("convs")) {
            new AlertDialog.Builder(this)
                    .setTitle("欢迎使用小九（自部署版）")
                    .setMessage("本版本不内置模型，需要你自己部署，两种方式任选：\n\n"
                            + "① 连自己的模型服务器（推荐）：\n"
                            + "点输入框右侧 ＋ → 设置 → 填写服务器地址，"
                            + "支持任何 OpenAI 兼容接口（ollama、LM Studio、vLLM、云端 API 等）\n\n"
                            + "② 在手机里跑模型：\n"
                            + "下载 GGUF 模型文件，重命名为 model.gguf，放进 "
                            + "Android/data/com.jiujiu.assistant/files/ 目录，"
                            + "再切「手机本地」线路。\n\n"
                            + "配好任意一种后即可开始对话。")
                    .setPositiveButton("知道了", null)
                    .show();
        }
    }

    // ---------- engine lines: pc / local / hermes ----------

    String engine() {
        if (sp.contains("engine")) return sp.getString("engine", "pc");
        // 2026-12-27 自部署版：无内置模型，全新安装与老用户一律默认「我的电脑」线路，
        // 收件人在设置里填自己的模型服务器地址（或放 GGUF 后切「手机本地」）。
        return "pc";
    }

    void bootLocal() {
        if (LocalEngine.isReady()) return;
        LocalEngine.clearError();
        if (statusText != null) {
            statusText.setText("● 本地模型启动中…");
            statusText.setTextColor(HINT);
        }
        LocalEngine.boot(this, new Runnable() {
            public void run() {
                main.post(new Runnable() {
                    public void run() {
                        if (statusText != null && engine().equals("local")) {
                            statusText.setText("●");
                            statusText.setTextColor(GOOD);
                        }
                    }
                });
            }
        });
    }

    void showEngineMenu() {
        final String cur = engine();
        String curName = cur.equals("local") ? "手机本地"
                : cur.equals("hermes") ? "Hermes 网关" : "自己填地址";
        new AlertDialog.Builder(this)
                .setTitle("模型线路（当前：" + curName + "）")
                .setItems(new String[] {
                        "📱 手机本地（需先放 GGUF，离线）",
                        "🌐 自己填地址（云端 API 或局域网电脑）",
                        "🤖 Hermes 网关（带工具与记忆）" },
                        new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface d, int which) {
                                String e = which == 0 ? "local" : which == 1 ? "pc" : "hermes";
                                sp.edit().putString("engine", e).apply();
                                if (e.equals("local")) bootLocal();
                                Toast.makeText(MainActivity.this,
                                        "已切换：" + (which == 0 ? "手机本地" :
                                        which == 1 ? "自己填地址" : "Hermes 网关"),
                                        Toast.LENGTH_SHORT).show();
                            }
                        })
                .show();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyTheme();
        if (msgBox != null && msgBox.getChildCount() > 0) {
            for (int i = 0; i < msgBox.getChildCount(); i++) {
                View row = msgBox.getChildAt(i);
                if (row instanceof LinearLayout && ((LinearLayout) row).getChildCount() > 1) {
                    View last = ((LinearLayout) row).getChildAt(
                            ((LinearLayout) row).getChildCount() - 1);
                    if (last instanceof TextView) {
                        int sw = getResources().getDisplayMetrics().widthPixels;
                        ((TextView) last).setMaxWidth((int) (sw * 0.68f));
                    }
                }
            }
        }
        renderChat();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 退后台/锁屏瞬间把已收到的流式内容落盘，进程稍后被杀也不丢。
        // 流在 ChatEngine 里跑，它自己知道进度；这里只是加一道保险（内部走磁盘读-改-写）。
        ChatEngine current = ChatEngine.current();
        if (current != null) current.persistNow();
        JjApp app = JjApp.get(this);
        if (app != null) app.unsubscribe();
    }

    @Override
    protected void onResume() {
        super.onResume();
        JjApp app = JjApp.get(this);
        if (app != null) app.subscribe(this);
        // 引擎可能还在跑（Activity 重建/回前台）：先恢复 busy 并重新订阅，
        // 再按会话数据重绘——已经收到的半截内容会从磁盘补渲染出来。
        busy = ChatEngine.running();
        ChatEngine ce0 = ChatEngine.current();
        if (ce0 != null) ce0.setSink(streamSink);
        updateSendBtn();
        if (msgBox != null) renderChat();
        // 划掉最近任务/进程被杀后重启：把半截的 live 消息收尾或自动重发（见方法注释）。
        recoverInterrupted();
    }

    /**
     * 恢复被中断的流式回复。
     *
     * 场景：回复正在流式接收时用户划掉最近任务（或进程被荣耀补杀），
     * ChatThread 随进程死亡，会话数据里留下一条 live=true 的半截消息。
     * 重新打开 app 时：
     *  - 若线程还活着（busy/streaming，进程没死）：什么都不做，回前台继续显示；
     *  - 当前会话有 live 消息：删掉半截占位，自动重发最后一条用户消息续生成
     *    （服务端按完整历史重新生成，半截内容不会污染上下文）；
     *  - 非当前会话的 live 消息：直接定稿为「已收到部分 +（已中断）」，
     *    用户切到那个会话时能看到中断前的内容。
     * 重发若再失败，ChatThread 的 catch 会把 live 定稿为网络错误，不会循环。
     */
    void recoverInterrupted() {
        if (busy) return;
        JjApp app = JjApp.get(this);
        if (ChatEngine.running()) return; // 进程没死、引擎还在跑（Activity 重建不影响它）
        // 1) 非当前会话的 live 消息：定稿收尾。
        for (JSONObject c : convs) {
            if (c.optLong("id") == curId) continue;
            JSONArray ms = c.optJSONArray("msgs");
            if (ms == null) continue;
            for (int i = ms.length() - 1; i >= 0; i--) {
                JSONObject m = ms.optJSONObject(i);
                if (m == null || !m.optBoolean("live", false)) continue;
                String part = m.optString("content", "");
                try {
                    m.put("content", part.isEmpty() ? "(已中断)" : part + "\n\n（已中断）");
                    m.remove("live");
                } catch (Exception e) {}
            }
        }
        saveConvs();
        // 2) 当前会话的 live 消息：自动重发续生成。
        JSONObject conv = curConv();
        if (conv == null) return;
        JSONArray msgs = conv.optJSONArray("msgs");
        if (msgs == null) return;
        int li = -1;
        for (int i = msgs.length() - 1; i >= 0; i--) {
            JSONObject m = msgs.optJSONObject(i);
            if (m != null && m.optBoolean("live", false)) { li = i; break; }
        }
        if (li < 0) return;
        String lastUser = null;
        for (int i = msgs.length() - 1; i >= 0; i--) {
            JSONObject m = msgs.optJSONObject(i);
            if (m != null && m.optString("role", "").equals("user")) {
                lastUser = m.optString("content", "");
                break;
            }
        }
        try { msgs.remove(li); } catch (Exception e) {}
        saveConvs();
        renderChat();
        if (lastUser == null || lastUser.isEmpty()) return; // 没有可重发的用户消息
        busy = true;
        if (statusText != null) {
            statusText.setText("● 思考中…");
            statusText.setTextColor(GOOD);
        }
        TextView bubble = addAssistant("…");
        bubble.setTextColor(DIM);
        startChat(conv, bubble);
    }

    @Override
    protected void onDestroy() {
        ChatEngine current = ChatEngine.current();
        if (current != null) current.persistNow();
        main.removeCallbacksAndMessages(null);
        if (tts != null) tts.shutdown();
        super.onDestroy();
    }

    // ---------- theme ----------

    boolean resolveNight() {
        String t = sp.getString("theme", "auto");
        if (t.equals("night")) return true;
        if (t.equals("day")) return false;
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    void applyTheme() {
        if (night) {
            BG = 0xFF111111; HEAD = 0xFF1A1A1A; BAR = 0xFF1A1A1A; CARD = 0xFF262626;
            BUB_A = 0xFF2A2A2A; TXT = 0xFFE6E6E6; TXT_U = 0xFFE6E6E6;
            // 2026-12-31 简约化：用户气泡不再用绿色，改浅灰透明(20%白)，与深色背景和谐且区别于对方气泡
            BUB_U = 0x33FFFFFF;
            DIM = 0xFF8A8A8A; LINE = 0xFF262626; ACCENT = 0xFF07C160; GOOD = 0xFF4ADE80;
            BAD = 0xFFF87171; HINT = 0xFF777777; SEL = 0xFF1F1F1F;
        } else {
            BG = 0xFFEDEDED; HEAD = 0xFFEDEDED; BAR = 0xFFF7F7F7; CARD = 0xFFFFFFFF;
            BUB_A = 0xFFFFFFFF; TXT = 0xFF111111; TXT_U = 0xFF111111;
            // 2026-12-31 简约化：用户气泡改浅灰透明(10%黑)，与浅色背景和谐；对方气泡仍是白卡片以便区分
            BUB_U = 0x1A000000;
            DIM = 0xFF9A9A9A; LINE = 0xFFDCDCDC; ACCENT = 0xFF07C160; GOOD = 0xFF07C160;
            BAD = 0xFFE64340; HINT = 0xFFB0B0B0; SEL = 0xFFE3E3E3;
        }
        getWindow().setStatusBarColor(HEAD);
        getWindow().setNavigationBarColor(BAR);
    }

    void cycleTheme() {
        String t = sp.getString("theme", "auto");
        String next = t.equals("auto") ? "day" : t.equals("day") ? "night" : "auto";
        sp.edit().putString("theme", next).apply();
        recreate();
    }

    String themeName() {
        String t = sp.getString("theme", "auto");
        return t.equals("day") ? "日间" : t.equals("night") ? "夜间" : "跟随系统";
    }

    // ---------- helpers ----------

    int dp(float f) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, f,
                getResources().getDisplayMetrics());
    }

    GradientDrawable card(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius((float) dp(radiusDp));
        return g;
    }

    /**
     * 2026-12-31 界面翻新：给整行/按钮加主题涟漪反馈。
     * selectableItemBackgroundBorderless 是 theme attr 不是 R.drawable 常量，
     * 所以走 obtainStyledAttributes 解析，失败就静默跳过（不影响功能）。
     */
    void ripple(View v) {
        try {
            android.content.res.TypedArray ta = obtainStyledAttributes(
                    new int[] { android.R.attr.selectableItemBackgroundBorderless });
            Drawable d = ta.getDrawable(0);
            ta.recycle();
            if (d != null) v.setBackground(d);
        } catch (Throwable ignore) { }
    }

    // Custom bubble drawable: rounded rect + tail triangle, correct size.
    static class BubbleDrawable extends android.graphics.drawable.Drawable {
        final int color; final float radius, tailW, tailH; final boolean rightSide;
        BubbleDrawable(int color, float radius, float tailW, float tailH, boolean rightSide) {
            this.color = color; this.radius = radius; this.tailW = tailW;
            this.tailH = tailH; this.rightSide = rightSide;
        }
        @Override public void setAlpha(int a) {}
        @Override public void setColorFilter(android.graphics.ColorFilter cf) {}
        // getOpacity() 被 SDK 标记过时，但仍是 Drawable 的抽象方法且无替代 API，
        // 直接继承 Drawable 就必须实现它，故单独抑制警告。
        @SuppressWarnings("deprecation")
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
        @Override public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float w = b.width(), h = b.height();
            if (w <= 0 || h <= 0) return;
            float r = radius;
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(color);
            // body rounded rect, leaving room for tail on the tail side
            float bodyLeft, bodyRight;
            if (rightSide) {
                bodyLeft = b.left;
                bodyRight = b.right - tailW;   // tail on right edge
            } else {
                bodyLeft = b.left + tailW;     // tail on left edge
                bodyRight = b.right;
            }
            android.graphics.RectF body = new android.graphics.RectF(bodyLeft, b.top, bodyRight, b.bottom);
            canvas.drawRoundRect(body, r, r, p);
            // tail triangle
            float ty = b.top + h * 0.22f;
            android.graphics.Path path = new android.graphics.Path();
            if (rightSide) {
                // tail points right, attached to right edge of body
                float tx = bodyRight;
                path.moveTo(tx, ty);
                path.lineTo(tx + tailW, ty + tailH * 0.5f);
                path.lineTo(tx, ty + tailH);
            } else {
                // tail points left, attached to left edge of body
                float tx = bodyLeft;
                path.moveTo(tx, ty);
                path.lineTo(tx - tailW, ty + tailH * 0.5f);
                path.lineTo(tx, ty + tailH);
            }
            path.close();
            canvas.drawPath(path, p);
        }
    }

    Bitmap circle(Bitmap src) {
        Bitmap out = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Bitmap scaled = Bitmap.createScaledBitmap(src, 256, 256, true);
        p.setShader(new BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        c.drawCircle(128f, 128f, 128f, p);
        return out;
    }

    Bitmap defaultAvatar() {
        Bitmap b = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(b);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColors(new int[] { 0xFF8B5CF6, 0xFF5B8DEF });
        g.setOrientation(GradientDrawable.Orientation.TL_BR);
        g.setBounds(0, 0, 256, 256);
        g.draw(canvas);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTextSize(120f);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextAlign(Paint.Align.CENTER);
        float y = 128f - (p.descent() + p.ascent()) / 2f + 2f;
        canvas.drawText("九", 128f, y, p);
        return b;
    }

    ImageView mkAvatar(float sizeDp) {
        ImageView iv = new ImageView(this);
        iv.setImageBitmap(avatar);
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return iv;
    }

    File avatarFile() {
        return new File(getFilesDir(), "avatar.png");
    }

    void loadAvatarField() {
        File f = avatarFile();
        if (f.exists()) {
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (b != null) { avatar = circle(b); return; }
        }
        avatar = defaultAvatar();
    }

    // ---------- 每会话头像（2026-12-28） ----------

    /** 某会话头像文件：filesDir/conv-<id>.png。 */
    File convAvatarFile(long convId) {
        return new File(getFilesDir(), "conv-" + convId + ".png");
    }

    /** 取某会话的头像 Bitmap：有专属用专属，没有回退全局 avatar。带缓存。 */
    Bitmap avatarFor(JSONObject conv) {
        if (conv == null) return avatar;
        long id = conv.optLong("id");
        Bitmap cached = convAvatars.get(id);
        if (cached != null) return cached;
        File f = convAvatarFile(id);
        if (f.exists()) {
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (b != null) {
                Bitmap c = circle(b);
                convAvatars.put(id, c);
                return c;
            }
        }
        return avatar; // 回退全局
    }

    /** 设置某会话头像（选图回调后调用）。 */
    void setConvAvatar(long convId, Bitmap raw) {
        Bitmap c = circle(raw);
        convAvatars.put(convId, c);
        try {
            FileOutputStream fo = new FileOutputStream(convAvatarFile(convId));
            c.compress(Bitmap.CompressFormat.PNG, 100, fo);
            fo.close();
        } catch (Exception e) {
            Toast.makeText(this, "保存头像失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
        // 清掉该会话数据里的头像标记（如果有的话，保持数据干净）
        JSONObject cv = findConv(convId);
        if (cv != null) {
            try { cv.remove("avatarFile"); } catch (Exception e) {}
            saveConvs();
        }
        renderChat();
        renderList();
    }

    /** 清除某会话头像（回退全局）。 */
    void clearConvAvatar(long convId) {
        convAvatars.remove(convId);
        File f = convAvatarFile(convId);
        if (f.exists()) f.delete();
        renderChat();
        renderList();
    }

    /** 启动选图流程，目标是指定会话（pendingConvAvatarId 非 null）。 */
    void pickConvAvatar(final long convId) {
        pendingConvAvatarId = convId;
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("image/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(Intent.createChooser(i, "选会话头像"), 1002);
        } catch (Exception e) {
            Toast.makeText(this, "打不开相册", Toast.LENGTH_SHORT).show();
        }
    }

    void popIn(View v) {
        if (bulkRender) return; // 批量重建聊天记录时不做入场动画
        v.setAlpha(0f);
        v.setTranslationY(dp(16));
        v.animate().alpha(1f).translationY(0f).setDuration(200)
                .setInterpolator(new DecelerateInterpolator()).start();
    }

    boolean isNearBottom() {
        if (scroll == null || msgBox == null) return true;
        int remain = msgBox.getHeight() - scroll.getHeight() - scroll.getScrollY();
        return remain < dp(120);
    }

    void scrollBottom() {
        if (bulkRender) return; // 批量重建期间不逐条滚动，渲染完统一滚一次
        if (scroll == null) return;
        scroll.post(new Runnable() {
            public void run() {
                if (msgBox != null) scroll.smoothScrollTo(0, msgBox.getHeight());
            }
        });
    }

    void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null && input != null)
            imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
    }

    // ---------- data ----------

    JSONObject findConv(long id) {
        for (JSONObject c : convs) if (c.optLong("id") == id) return c;
        return null;
    }

    JSONObject curConv() {
        JSONObject c = findConv(curId);
        if (c == null && !convs.isEmpty()) {
            c = convs.get(0);
            curId = c.optLong("id");
        }
        return c;
    }

    JSONArray curMsgs() {
        JSONObject c = curConv();
        JSONArray m = c == null ? null : c.optJSONArray("msgs");
        if (m == null) {
            m = new JSONArray();
            if (c != null) { try { c.put("msgs", m); } catch (Exception e) {} }
        }
        return m;
    }

    JSONObject newConv() {
        JSONObject o = new JSONObject();
        long now = System.currentTimeMillis();
        try {
            o.put("id", now);
            o.put("title", "新对话");
            o.put("t", now);
            o.put("sys", sp.getString("sys", ""));
            o.put("msgs", new JSONArray());
        } catch (Exception e) {}
        return o;
    }

    void loadConvs() {
        convs = new ArrayList<>();
        curId = sp.getLong("cur", 0L);
        String s = sp.getString("convs", "");
        if (s != null && s.length() > 0) {
            try {
                JSONArray a = new JSONArray(s);
                String defSys = sp.getString("sys", "");
                for (int i = 0; i < a.length(); i++) {
                    JSONObject c = a.optJSONObject(i);
                    if (c == null) continue;
                    if (!c.has("sys")) { try { c.put("sys", defSys); } catch (Exception e) {} }
                    convs.add(c);
                }
            } catch (Exception e) {}
        }
        if (convs.isEmpty()) {
            JSONObject c = newConv();
            convs.add(c);
            curId = c.optLong("id");
        } else if (findConv(curId) == null) {
            curId = convs.get(0).optLong("id");
        }
    }

    void saveConvs() {
        // 流式在跑时，引擎可能已经把更新的增量写进磁盘；这里先把它合并进内存，
        // 否则这次全量保存会把引擎写的新内容顶掉（旧版"先有半截、然后全没了"的机制之一）。
        if (ChatEngine.running()) {
            try {
                for (JSONObject c : convs) {
                    JSONArray ms = c.optJSONArray("msgs");
                    if (ms == null) continue;
                    String disk = JjApp.liveText(this, c.optLong("id"));
                    if (disk == null || disk.isEmpty()) continue;
                    for (int i = ms.length() - 1; i >= 0; i--) {
                        JSONObject m = ms.optJSONObject(i);
                        if (m != null && m.optBoolean("live", false)) {
                            if (m.optString("content", "").length() < disk.length()) {
                                m.put("content", disk);
                            }
                            break;
                        }
                    }
                }
            } catch (Throwable ignore) { }
        }
        JSONArray a = new JSONArray();
        for (JSONObject c : convs) a.put(c);
        sp.edit().putString("convs", a.toString()).putLong("cur", curId).apply();
    }

    void newAndOpen() {
        JSONObject c = newConv();
        convs.add(0, c);
        curId = c.optLong("id");
        saveConvs();
        renderList();
        renderChat();
    }

    void appendMsg(String role, String content) {
        JSONArray msgs = curMsgs();
        try {
            JSONObject m = new JSONObject();
            m.put("role", role);
            m.put("content", content);
            m.put("t", System.currentTimeMillis());
            msgs.put(m);
        } catch (Exception e) {}
        JSONObject conv = curConv();
        try {
            if (role.equals("user") && conv.optString("title", "新对话").equals("新对话")) {
                String t = content.replaceAll("\\s*\n\\s*", " ").trim();
                if (t.length() > 16) t = t.substring(0, 16) + "…";
                conv.put("title", t);
            }
        } catch (Exception e) {}
    }

    void appendMsgImg(String text, String dataUrl) {
        try {
            JSONObject t = new JSONObject();
            t.put("type", "text");
            t.put("text", text);
            JSONObject iu = new JSONObject();
            iu.put("url", dataUrl);
            JSONObject img = new JSONObject();
            img.put("type", "image_url");
            img.put("image_url", iu);
            JSONArray arr = new JSONArray();
            arr.put(t);
            arr.put(img);
            JSONArray msgs = curMsgs();
            JSONObject m = new JSONObject();
            m.put("role", "user");
            m.put("content", arr);
            m.put("t", System.currentTimeMillis());
            msgs.put(m);
            JSONObject conv = curConv();
            if (conv.optString("title", "新对话").equals("新对话")) {
                String tt = text.replaceAll("\\s*\n\\s*", " ").trim();
                if (tt.length() > 16) tt = tt.substring(0, 16) + "…";
                conv.put("title", tt);
            }
        } catch (Exception e) {}
    }

    // ---------- UI: main screen ----------

    void buildUi() {
        int sw = getResources().getDisplayMetrics().widthPixels;
        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(BG);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(BG);
        rootLayout.addView(col, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // header (WeChat style: title centered)
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setBackgroundColor(HEAD);
        head.setPadding(dp(4), dp(4), dp(4), dp(4));
        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextColor(TXT);
        back.setTextSize(26);
        back.setGravity(Gravity.CENTER);
        back.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
        // 2026-12-31 界面翻新：顶栏按钮加涟漪反馈
        ripple(back);
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openDrawer(); }
        });
        head.addView(back);
        titleTop = new TextView(this);
        titleTop.setText("小九");
        titleTop.setTextColor(TXT);
        titleTop.setTextSize(17);
        titleTop.setTypeface(Typeface.DEFAULT_BOLD);
        titleTop.setGravity(Gravity.CENTER);
        titleTop.setSingleLine(true);
        titleTop.setEllipsize(TextUtils.TruncateAt.END);
        titleTop.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        head.addView(titleTop);
        TextView more = new TextView(this);
        more.setText("•••");
        more.setTextColor(TXT);
        more.setTextSize(15);
        more.setGravity(Gravity.CENTER);
        more.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
        ripple(more);
        more.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showConvMenu(curConv()); }
        });
        head.addView(more);
        // 2027-01-01: AI 朗读键移到右上角；点一次开始朗读，再点一次停止
        ttsBtn = new TextView(this);
        ttsBtn.setText("\u266a");
        ttsBtn.setTextColor(TXT);
        ttsBtn.setTextSize(20);
        ttsBtn.setGravity(Gravity.CENTER);
        ttsBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
        ripple(ttsBtn);
        ttsBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleSpeak(); }
        });
        head.addView(ttsBtn);
        col.addView(head, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // divider
        View div = new View(this);
        div.setBackgroundColor(LINE);
        col.addView(div, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

        // message area
        scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));
        msgBox = new LinearLayout(this);
        msgBox.setOrientation(LinearLayout.VERTICAL);
        msgBox.setPadding(dp(6), dp(12), dp(6), dp(12));
        scroll.addView(msgBox, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        col.addView(scroll);

        // input bar (WeChat style: rounded input | smiley | plus | send) — 朗读键已移至右上角
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(BAR);
        barDiv = new View(this);
        barDiv.setBackgroundColor(LINE);
        bar.addView(barDiv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(6), dp(8), dp(6));
        // 2027-01-01: 朗读键已移至右上角（head 里的 ttsBtn），输入栏左侧直接以输入框开始
        input = new EditText(this);
        input.setHint("发消息…");
        input.setHintTextColor(HINT);
        input.setTextColor(TXT);
        input.setTextSize(15);
        input.setBackground(card(CARD, 20.0f));
        input.setPadding(dp(14), dp(9), dp(14), dp(9));
        input.setMaxLines(4);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEND
                        || (actionId == EditorInfo.IME_NULL && event != null
                            && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                            && !event.isShiftPressed())) {
                    sendMsg();
                    return true;
                }
                return false;
            }
        });
        input.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                // tapping the input field while the emoji panel is open
                // closes the panel so the keyboard takes over (WeChat style)
                hideEmojiPanel();
            }
        });
        row.addView(input);
        TextView emojiBtn = new TextView(this);
        // 2027-01-01: 纯线条单色——VS15 强制文字呈现为单色描边笑脸（去掉实底圆钮），点击功能不变
        emojiBtn.setText("\u263a\ufe0e");
        emojiBtn.setTextColor(DIM);
        emojiBtn.setTextSize(20);
        emojiBtn.setGravity(Gravity.CENTER);
        emojiBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        ripple(emojiBtn);
        emojiBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showEmojiPanel(); }
        });
        row.addView(emojiBtn);
        TextView plusBtn = new TextView(this);
        plusBtn.setText("＋");
        // 2026-12-31 简约化：三个辅助键统一灰调，视觉降噪
        plusBtn.setTextColor(DIM);
        plusBtn.setTextSize(22);
        plusBtn.setGravity(Gravity.CENTER);
        plusBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        ripple(plusBtn);
        plusBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPlusPanel(); }
        });
        row.addView(plusBtn);
        // send button: hidden until there is text
        sendBtn = new TextView(this);
        sendBtn.setText("↑");
        sendBtn.setTextColor(Color.WHITE);
        sendBtn.setTextSize(18);
        sendBtn.setTypeface(Typeface.DEFAULT_BOLD);
        sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setBackground(card(ACCENT, 20.0f));
        LinearLayout.LayoutParams slp2 = new LinearLayout.LayoutParams(dp(40), dp(40));
        slp2.leftMargin = dp(6);
        sendBtn.setLayoutParams(slp2);
        sendBtn.setVisibility(View.GONE);
        sendBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { sendMsg(); }
        });
        row.addView(sendBtn);
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable e) {
                updateSendBtn();
            }
        });
        bar.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        col.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // emoji panel: QQ/WeChat style — lives inside the vertical column
        // directly above the input bar, so it is always anchored to the
        // bottom of the screen and the input bar stays visible.
        emojiLayer = new FrameLayout(this);
        emojiLayer.setVisibility(View.GONE);
        emojiGrid = new LinearLayout(this);
        emojiGrid.setOrientation(LinearLayout.VERTICAL);
        // QQ-style bottom sheet: rounded top corners + drag handle
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(BAR);
        sheetBg.setCornerRadii(new float[] { dp(18), dp(18), dp(18), dp(18), 0, 0, 0, 0 });
        emojiGrid.setBackground(sheetBg);
        emojiGrid.setPadding(dp(12), dp(6), dp(12), dp(12));
        // drag handle (small rounded bar at top center)
        View handle = new View(this);
        handle.setBackgroundColor(DIM);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(44), dp(4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.topMargin = dp(8);
        hlp.bottomMargin = dp(8);
        handle.setAlpha(0.6f);
        emojiGrid.addView(handle, hlp);
        emojiGridHolder = emojiGrid;
        emojiLayer.addView(emojiGrid, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        buildEmojiGrid();
        // insert the panel into the column just above the input bar
        int emojiSlot = col.indexOfChild(bar);
        col.addView(emojiLayer, emojiSlot, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // drawer
        panelW = (int) (sw * 0.8f);
        drawerLayer = new FrameLayout(this);
        drawerLayer.setVisibility(View.GONE);
        rootLayout.addView(drawerLayer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        scrimView = new View(this);
        scrimView.setBackgroundColor(0x88000000);
        scrimView.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { closeDrawer(); }
        });
        drawerLayer.addView(scrimView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(CARD);
        LinearLayout ptop = new LinearLayout(this);
        ptop.setOrientation(LinearLayout.HORIZONTAL);
        ptop.setGravity(Gravity.CENTER_VERTICAL);
        ptop.setPadding(dp(14), dp(10), dp(14), dp(10));
        TextView pIcon = new TextView(this);
        pIcon.setText(night ? "☾" : "☀");
        pIcon.setTextColor(TXT);
        pIcon.setTextSize(20);
        ptop.addView(pIcon);
        statusText = new TextView(this);
        statusText.setText("●");
        statusText.setTextColor(GOOD);
        statusText.setTextSize(11);
        statusText.setPadding(dp(2), dp(6), dp(2), dp(6));
        ptop.addView(statusText);
        panel.addView(ptop, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        View pd = new View(this);
        pd.setBackgroundColor(LINE);
        panel.addView(pd, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
        // 2026-12-31 界面翻新：新对话=圆形强调色按钮+文字，替代裸大＋号
        LinearLayout plusRow = new LinearLayout(this);
        plusRow.setOrientation(LinearLayout.HORIZONTAL);
        plusRow.setGravity(Gravity.CENTER_VERTICAL);
        plusRow.setPadding(dp(16), dp(10), dp(16), dp(10));
        TextView plusIcon = new TextView(this);
        plusIcon.setText("＋");
        plusIcon.setTextColor(Color.WHITE);
        plusIcon.setTextSize(18);
        plusIcon.setTypeface(Typeface.DEFAULT_BOLD);
        plusIcon.setGravity(Gravity.CENTER);
        plusIcon.setBackground(card(ACCENT, 18.0f));
        plusIcon.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(36)));
        plusRow.addView(plusIcon);
        TextView plusText = new TextView(this);
        plusText.setText("  新对话");
        plusText.setTextColor(TXT);
        plusText.setTextSize(15);
        plusRow.addView(plusText);
        ripple(plusRow);
        plusRow.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { newAndOpen(); closeDrawer(); }
        });
        panel.addView(plusRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        TextView lbl = new TextView(this);
        lbl.setText("  对话");
        lbl.setTextColor(DIM);
        lbl.setTextSize(12);
        lbl.setPadding(dp(10), dp(8), dp(10), dp(6));
        panel.addView(lbl, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        // search field (D: conversation search)
        final EditText searchInput = new EditText(this);
        searchInput.setHint("搜索对话…");
        searchInput.setHintTextColor(HINT);
        searchInput.setTextColor(TXT);
        searchInput.setTextSize(13);
        searchInput.setBackground(card(BG, 8.0f));
        searchInput.setPadding(dp(12), dp(9), dp(12), dp(9));
        searchInput.setSingleLine(true);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(10);
        slp.rightMargin = dp(10);
        slp.bottomMargin = dp(6);
        searchInput.setLayoutParams(slp);
        searchInput.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable e) {
                searchQuery = e.toString().trim().toLowerCase();
                renderList();
            }
        });
        panel.addView(searchInput);
        ScrollView lscroll = new ScrollView(this);
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        lscroll.addView(listBox, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        panel.addView(lscroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));
        View pd2 = new View(this);
        pd2.setBackgroundColor(LINE);
        panel.addView(pd2, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
        // appearance row
        LinearLayout arow = new LinearLayout(this);
        arow.setOrientation(LinearLayout.HORIZONTAL);
        arow.setGravity(Gravity.CENTER_VERTICAL);
        arow.setPadding(dp(20), dp(14), dp(20), dp(14));
        TextView aIcon = new TextView(this);
        aIcon.setText(night ? "☾" : "☀");
        aIcon.setTextColor(DIM);
        aIcon.setTextSize(16);
        arow.addView(aIcon);
        TextView aText = new TextView(this);
        aText.setText("  外观 · " + themeName() + "（点一下切换）");
        aText.setTextColor(DIM);
        aText.setTextSize(15);
        arow.addView(aText);
        // 2026-12-31 界面翻新：右侧箭头+整行涟漪反馈
        TextView aChev = new TextView(this);
        aChev.setText("›");
        aChev.setTextColor(DIM);
        aChev.setTextSize(16);
        aChev.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        aChev.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        arow.addView(aChev);
        ripple(arow);
        arow.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { cycleTheme(); }
        });
        panel.addView(arow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        // settings row
        LinearLayout srow = new LinearLayout(this);
        srow.setOrientation(LinearLayout.HORIZONTAL);
        srow.setGravity(Gravity.CENTER_VERTICAL);
        srow.setPadding(dp(20), dp(14), dp(20), dp(14));
        TextView g1 = new TextView(this);
        g1.setText("⚙");
        g1.setTextColor(DIM);
        g1.setTextSize(17);
        srow.addView(g1);
        TextView g2 = new TextView(this);
        g2.setText("  设置");
        g2.setTextColor(TXT);
        g2.setTextSize(15);
        srow.addView(g2);
        TextView sChev = new TextView(this);
        sChev.setText("›");
        sChev.setTextColor(DIM);
        sChev.setTextSize(16);
        sChev.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        sChev.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        srow.addView(sChev);
        ripple(srow);
        srow.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showSettings(); }
        });
        panel.addView(srow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        drawerLayer.addView(panel, new FrameLayout.LayoutParams(panelW,
                FrameLayout.LayoutParams.MATCH_PARENT));
        panel.setTranslationX(-panelW);

        setContentView(rootLayout);
    }

    TextView makeBarButton(String text, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(TXT);
        b.setTextSize(18);
        b.setGravity(Gravity.CENTER);
        b.setBackground(card(CARD, 20.0f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(40), dp(40));
        lp.leftMargin = dp(8);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    void updateSendBtn() {
        if (sendBtn == null || input == null) return;
        boolean hasText = input.getText().toString().trim().length() > 0 || pendingImg != null;
        sendBtn.setVisibility(hasText ? View.VISIBLE : View.GONE);
    }

    static final String[] EMOJIS = {
        "😂", "😅", "😊", "🙂", "😉", "😍", "😘", "🤗", "🤔", "😏",
        "😭", "😤", "😢", "😥", "😱", "😴", "🤤", "😋", "🙄", "😬",
        "👍", "👎", "👌", "🙏", "👏", "💪", "✌️", "🤝", "❤️", "💔",
        "🎉", "🎊", "🔥", "⭐", "🌙", "☀️", "🌈", "🍀", "🐱", "🐶",
    };

    void buildEmojiGrid() {
        emojiGrid.removeAllViews();
        final int cols = 8;
        int gridW = getResources().getDisplayMetrics().widthPixels - dp(24);
        int cellSize = gridW / cols;
        // QQ layout: delete key sits in its own slot at the END of the grid.
        // Reserve one extra slot beyond the emojis so the delete key always renders
        // (40 emojis / 8 cols = exactly 5 full rows, so delSlot must be 40, not 39).
        int totalSlots = ((EMOJIS.length + cols - 1) / cols) * cols + 1;
        int delSlot = EMOJIS.length; // the slot right after the last emoji
        for (int i = 0; i < totalSlots; i++) {
            if (i % cols == 0) {
                LinearLayout r = new LinearLayout(MainActivity.this);
                r.setOrientation(LinearLayout.HORIZONTAL);
                emojiGrid.addView(r, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
            }
            LinearLayout row = (LinearLayout) emojiGrid.getChildAt(emojiGrid.getChildCount() - 1);
            if (i < EMOJIS.length) {
                final String em = EMOJIS[i];
                TextView cell = new TextView(MainActivity.this);
                cell.setText(em);
                cell.setTextSize(24);
                cell.setGravity(Gravity.CENTER);
                cell.setLayoutParams(new LinearLayout.LayoutParams(cellSize, cellSize));
                cell.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        input.append(em);
                        input.requestFocus();
                        hideEmojiPanel();
                    }
                });
                row.addView(cell);
            } else if (i == delSlot) {
                // delete/backspace key (QQ style, inline at grid end):
                // tap removes last char, long-press clears all.
                TextView del = new TextView(MainActivity.this);
                del.setText("⌫");
                del.setTextColor(DIM);
                del.setTextSize(24);
                del.setGravity(Gravity.CENTER);
                del.setLayoutParams(new LinearLayout.LayoutParams(cellSize, cellSize));
                del.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        CharSequence t = input.getText();
                        int end = t.length();
                        if (end > 0) {
                            int cp = Character.codePointBefore(t, end);
                            input.setText(t.subSequence(0, end - Character.charCount(cp)));
                        }
                        input.requestFocus();
                    }
                });
                del.setOnLongClickListener(new View.OnLongClickListener() {
                    public boolean onLongClick(View v) {
                        input.setText("");
                        input.requestFocus();
                        return true;
                    }
                });
                row.addView(del);
            } else {
                // empty filler cell to keep the grid aligned
                View filler = new View(MainActivity.this);
                filler.setLayoutParams(new LinearLayout.LayoutParams(cellSize, cellSize));
                row.addView(filler);
            }
        }
    }

    void showEmojiPanel() {
        if (emojiLayer == null) return;
        boolean showing = emojiLayer.getVisibility() == View.VISIBLE;
        if (showing) { hideEmojiPanel(); return; }
        hideKeyboard();
        emojiLayer.setVisibility(View.VISIBLE);
        emojiLayer.setAlpha(0.99f);
    }

    void hideEmojiPanel() {
        if (emojiLayer != null) emojiLayer.setVisibility(View.GONE);
    }

    void showPlusPanel() {
        new AlertDialog.Builder(this)
                .setItems(new String[] { "🖼 发送图片", "🔀 切换模型线路", "🌙 切换外观", "⚙ 设置" },
                        new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface d, int which) {
                                if (which == 0) pickChatImg();
                                else if (which == 1) showEngineMenu();
                                else if (which == 2) cycleTheme();
                                else showSettings();
                            }
                        })
                .show();
    }

    // ---------- chat rendering ----------

    void renderChat() {
        if (msgBox == null) return;
        rendering = true;
        bulkRender = true;
        msgBox.removeAllViews();
        JSONObject conv = curConv();
        if (conv != null) titleTop.setText(conv.optString("title", "新对话"));
        JSONArray msgs = curMsgs();
        if (msgs.length() == 0) {
            // 2026-12-31 返回上一步（简约风格）：去掉欢迎卡片，恢复纯文字空状态
            TextView empty = new TextView(this);
            empty.setText("开始聊天吧\n（左上 ‹ 是会话列表，••• 里能改性格）");
            empty.setTextColor(DIM);
            empty.setTextSize(12);
            empty.setLineSpacing(dp(4.0f), 1.0f);
            empty.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            elp.topMargin = dp(70);
            elp.leftMargin = dp(10);
            elp.rightMargin = dp(10);
            msgBox.addView(empty, elp);
            bulkRender = false;
            rendering = false;
            return;
        }
        // 长会话只渲染最近一页，其余靠顶部"加载更早"按钮翻上去，避免一次性布局 O(n²)
        int from = renderFrom >= 0 ? renderFrom : Math.max(0, msgs.length() - PAGE_MSGS);
        if (from >= msgs.length()) from = Math.max(0, msgs.length() - PAGE_MSGS);
        if (from < 0) from = 0;
        if (from > 0) addLoadEarlier(from);
        long prevT = 0;
        for (int i = from; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            long t = m.optLong("t", 0);
            if (prevT != 0 && t - prevT > 300000) addTimeSep(dayStr(t));
            prevT = t;
            String role = m.optString("role", "");
            Object content = m.opt("content");
            String text;
            if (content instanceof JSONArray) {
                StringBuilder sb = new StringBuilder();
                JSONArray a = (JSONArray) content;
                for (int j = 0; j < a.length(); j++) {
                    JSONObject part = a.optJSONObject(j);
                    if (part != null) sb.append(part.optString("text", ""));
                }
                text = sb.toString() + " 🖼";
                if (role.equals("user")) addUser(text);
                else if (role.equals("assistant")) addAssistant(text);
            } else {
                text = content == null ? "" : content.toString();
                if (role.equals("user")) addUser(text);
                else if (role.equals("assistant")) {
                    boolean isLive = m.optBoolean("live", false);
                    TextView b = addAssistant(isLive && text.isEmpty() ? "…" : text);
                    if (isLive) {
                        streamBubble = b;
                        ChatEngine ce = ChatEngine.current();
                        if (ce != null) ce.setSink(streamSink);
                    }
                }
            }
        }
        rendering = false;
        bulkRender = false;
        scrollBottom();
    }

    /** 长会话顶部"加载更早的消息"入口。 */
    void addLoadEarlier(final int from) {
        TextView btn = new TextView(this);
        btn.setText("↑ 加载更早的 " + Math.min(PAGE_MSGS, from) + " 条消息");
        btn.setTextColor(DIM);
        btn.setTextSize(12);
        btn.setGravity(Gravity.CENTER);
        // 2026-12-31 界面翻新：胶囊样式按钮
        btn.setBackground(card(CARD, 14.0f));
        btn.setPadding(dp(14), dp(8), dp(14), dp(8));
        btn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                renderFrom = Math.max(0, from - PAGE_MSGS);
                renderChat();
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = dp(24);
        blp.rightMargin = dp(24);
        blp.topMargin = dp(4);
        blp.bottomMargin = dp(8);
        msgBox.addView(btn, blp);
    }

    TextView addAssistant(String text) {
        LinearLayout rowL = new LinearLayout(this);
        rowL.setOrientation(LinearLayout.HORIZONTAL);
        rowL.setGravity(Gravity.LEFT | Gravity.TOP);
        rowL.setPadding(dp(8), dp(6), dp(46), dp(6));
        ImageView av = mkAvatar(38.0f);
        rowL.addView(av);
        TextView bubble = new TextView(this);
        bubble.setText(MdMath.render(text));
        bubble.setTextColor(TXT);
        bubble.setTextSize(15);
        bubble.setLineSpacing(dp(3.0f), 1.0f);
        bubble.setTextIsSelectable(true);
        bubble.setBackground(new BubbleDrawable(BUB_A, dp(12), dp(9), dp(11), false)); // 2026-12-31 界面翻新：大圆角更现代
        bubble.setPadding(dp(12), dp(10), dp(14), dp(10));
        int sw = getResources().getDisplayMetrics().widthPixels;
        bubble.setMaxWidth((int) (sw * 0.68f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(10);
        lp.topMargin = dp(2);
        bubble.setLayoutParams(lp);
        rowL.addView(bubble, lp);
        msgBox.addView(rowL, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        popIn(rowL);
        scrollBottom();
        return bubble;
    }

    void addUser(String text) {
        LinearLayout rowL = new LinearLayout(this);
        rowL.setOrientation(LinearLayout.HORIZONTAL);
        rowL.setGravity(Gravity.RIGHT | Gravity.TOP);
        rowL.setPadding(dp(46), dp(6), dp(8), dp(6));
        TextView bubble = new TextView(this);
        bubble.setText(text);
        bubble.setTextColor(TXT_U);
        bubble.setTextSize(15);
        bubble.setLineSpacing(dp(3.0f), 1.0f);
        bubble.setTextIsSelectable(true);
        bubble.setBackground(new BubbleDrawable(BUB_U, dp(12), dp(9), dp(11), true));
        bubble.setPadding(dp(14), dp(10), dp(12), dp(10));
        int sw = getResources().getDisplayMetrics().widthPixels;
        bubble.setMaxWidth((int) (sw * 0.68f));
        rowL.addView(bubble, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        msgBox.addView(rowL, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        popIn(rowL);
        scrollBottom();
    }

    void addTimeSep(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(DIM);
        tv.setTextSize(11.5f);
        tv.setGravity(Gravity.CENTER);
        // 2026-12-31 界面翻新：时间戳加浅色胶囊底、居中收窄
        tv.setBackground(card(CARD, 9.0f));
        tv.setPadding(dp(12), dp(4), dp(12), dp(4));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.CENTER_HORIZONTAL;
        tlp.topMargin = dp(12);
        tlp.bottomMargin = dp(6);
        msgBox.addView(tv, tlp);
    }

    String timeStr(long t) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(t);
        int h = cal.get(Calendar.HOUR_OF_DAY);
        int m = cal.get(Calendar.MINUTE);
        return (h < 10 ? "0" : "") + h + ":" + (m < 10 ? "0" : "") + m;
    }

    String dayStr(long t) {
        Calendar now = Calendar.getInstance();
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(t);
        if (now.get(Calendar.YEAR) == cal.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR))
            return timeStr(t);
        return (cal.get(Calendar.MONTH) + 1) + "月" + cal.get(Calendar.DAY_OF_MONTH) + "日 " + timeStr(t);
    }

    // ---------- conversation list ----------

    void renderList() {
        if (listBox == null) return;
        listBox.removeAllViews();
        String q = searchQuery;
        int shown = 0;
        for (JSONObject c : convs) {
            if (!q.isEmpty()) {
                boolean hit = c.optString("title", "").toLowerCase().contains(q);
                if (!hit) {
                    JSONArray ms = c.optJSONArray("msgs");
                    if (ms != null) {
                        for (int i = 0; i < ms.length(); i++) {
                            JSONObject m = ms.optJSONObject(i);
                            if (m == null) continue;
                            Object ct = m.opt("content");
                            String s = ct == null ? "" : ct.toString();
                            if (s.toLowerCase().contains(q)) { hit = true; break; }
                        }
                    }
                }
                if (!hit) continue;
            }
            listBox.addView(convRow(c));
            shown++;
        }
        if (shown == 0) {
            TextView e = new TextView(this);
            e.setText(q.isEmpty() ? "还没有对话" : "没有找到对话");
            e.setTextColor(DIM);
            e.setTextSize(12);
            e.setGravity(Gravity.CENTER);
            e.setPadding(0, dp(30), 0, dp(30));
            listBox.addView(e, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
    }

    View convRow(JSONObject c) {
        final long id = c.optLong("id");
        boolean sel = id == curId;
        LinearLayout rowL = new LinearLayout(this);
        rowL.setOrientation(LinearLayout.HORIZONTAL);
        rowL.setGravity(Gravity.CENTER_VERTICAL);
        rowL.setPadding(dp(14), dp(11), dp(14), dp(11));
        // 2026-12-31 界面翻新：选中会话用圆角内嵌高亮，替代整条通栏色块
        if (sel) rowL.setBackground(card(SEL, 12.0f));
        // square-ish avatar (WeChat list avatars are rounded squares)
        ImageView av = new ImageView(this);
        av.setImageBitmap(avatarFor(c));
        av.setScaleType(ImageView.ScaleType.CENTER_CROP);
        av.setClipToOutline(true);
        av.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(android.view.View v, android.graphics.Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(6));
            }
        });
        av.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
        rowL.addView(av);
        // text column: title + preview
        LinearLayout txtCol = new LinearLayout(this);
        txtCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tclp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
        tclp.leftMargin = dp(11);
        tclp.rightMargin = dp(8);
        txtCol.setLayoutParams(tclp);
        TextView title = new TextView(this);
        title.setText(c.optString("title", "新对话"));
        title.setTextColor(TXT);
        title.setTextSize(15.5f);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        txtCol.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        // preview: last message text
        TextView preview = new TextView(this);
        String pv = "";
        JSONArray ms = c.optJSONArray("msgs");
        if (ms != null && ms.length() > 0) {
            JSONObject last = ms.optJSONObject(ms.length() - 1);
            if (last != null) {
                Object ct = last.opt("content");
                String s = ct == null ? "" : ct.toString();
                if (ct instanceof JSONArray) {
                    StringBuilder sb = new StringBuilder();
                    JSONArray a = (JSONArray) ct;
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject part = a.optJSONObject(i);
                        if (part != null) sb.append(part.optString("text", ""));
                    }
                    s = sb.toString();
                }
                s = s.replaceAll("\\s+", " ").trim();
                if (s.length() > 22) s = s.substring(0, 22) + "…";
                pv = s.isEmpty() ? "[图片]" : s;
            }
        }
        preview.setText(pv);
        preview.setTextColor(DIM);
        preview.setTextSize(12.5f);
        preview.setSingleLine(true);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        txtCol.addView(preview, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        rowL.addView(txtCol);
        // time + unread-style column
        TextView t = new TextView(this);
        t.setText(timeStr(c.optLong("t")));
        t.setTextColor(DIM);
        t.setTextSize(11);
        rowL.addView(t);
        rowL.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                curId = id;
                renderFrom = -1; // 切会话重置为只渲染最近一页
                closeDrawer();
                renderChat();
                renderList();
            }
        });
        rowL.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) { showConvMenu(c); return true; }
        });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.leftMargin = dp(6);
        rlp.rightMargin = dp(6);
        rlp.topMargin = dp(2);
        rlp.bottomMargin = dp(2);
        rowL.setLayoutParams(rlp);
        return rowL;
    }

    void showConvMenu(final JSONObject conv) {
        final long cid = conv.optLong("id");
        final boolean hasConvAvatar = convAvatarFile(cid).exists();
        new AlertDialog.Builder(this)
                .setItems(new String[] { "设置这个对话的头像",
                        hasConvAvatar ? "清除这个对话的头像" : "（清除头像——当前用全局头像）",
                        "清空这个对话的消息", "删除这个对话", "改这个对话的性格" },
                        new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface d, int which) {
                                if (which == 0) {
                                    pickConvAvatar(cid);
                                } else if (which == 1) {
                                    clearConvAvatar(cid);
                                    Toast.makeText(MainActivity.this, "已清除，恢复全局头像",
                                            Toast.LENGTH_SHORT).show();
                                } else if (which == 2) {
                                    try { conv.put("msgs", new JSONArray()); } catch (Exception e) {}
                                    saveConvs();
                                    renderChat();
                                    renderList();
                                } else if (which == 3) {
                                    confirmDelete(conv);
                                } else {
                                    final EditText e = field("这个对话的性格",
                                            conv.optString("sys", ""), true);
                                    new AlertDialog.Builder(MainActivity.this)
                                            .setTitle("改这个对话的性格")
                                            .setView(e)
                                            .setPositiveButton("保存",
                                                    new android.content.DialogInterface.OnClickListener() {
                                                        public void onClick(android.content.DialogInterface d2, int w2) {
                                                            try {
                                                                conv.put("sys", e.getText().toString().trim());
                                                            } catch (Exception ex) {}
                                                            saveConvs();
                                                            renderList();
                                                        }
                                                    })
                                            .setNegativeButton("取消", null)
                                            .show();
                                }
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    void confirmDelete(final JSONObject conv) {
        new AlertDialog.Builder(this)
                .setMessage("删除这个对话？")
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        convs.remove(conv);
                        if (convs.isEmpty()) {
                            JSONObject c = newConv();
                            convs.add(c);
                            curId = c.optLong("id");
                        } else if (conv.optLong("id") == curId) {
                            curId = convs.get(0).optLong("id");
                        }
                        saveConvs();
                        renderChat();
                        renderList();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- drawer ----------

    void openDrawer() {
        renderList();
        drawerLayer.setVisibility(View.VISIBLE);
        panel.setTranslationX(-panelW);
        scrimView.setAlpha(0f);
        panel.animate().translationX(0f).setDuration(260)
                .setInterpolator(new DecelerateInterpolator(1.8f)).start();
        scrimView.animate().alpha(1f).setDuration(260).start();
    }

    void closeDrawer() {
        panel.animate().translationX(-panelW).setDuration(220)
                .setInterpolator(new AccelerateInterpolator(1.6f))
                .withEndAction(new Runnable() {
                    public void run() { drawerLayer.setVisibility(View.GONE); }
                }).start();
        scrimView.animate().alpha(0f).setDuration(220).start();
    }

    // ---------- 流式展示（订阅引擎，不再自己开线程） ----------

    /** 当前流对应的气泡；Activity 重建后由 renderChat 重新绑定。 */
    TextView streamBubble;

    // ---- 流式节流：token 先进缓冲，最长每 80ms 才重绘一次（O(L²) -> O(L)） ----
    final StringBuilder streamBuf = new StringBuilder();
    boolean streamPumpPending = false;
    long streamLastPump = 0;
    static final int PUMP_MS = 80;
    final Runnable streamPump = new Runnable() {
        public void run() {
            streamPumpPending = false;
            streamLastPump = System.currentTimeMillis();
            try {
                if (streamBubble == null) return;
                streamBubble.setText(MdMath.render(streamBuf.toString()));
                if (isNearBottom()) scrollBottom();
            } catch (Throwable ignore) { }
        }
    };

    /** 引擎回调：只在主线程跑，任何异常都不让 App 崩。 */
    final ChatEngine.Sink streamSink = new ChatEngine.Sink() {
        public void onDelta(String snap) {
            try {
                streamBuf.setLength(0);
                if (snap != null) streamBuf.append(snap);
                long wait = PUMP_MS - (System.currentTimeMillis() - streamLastPump);
                if (wait <= 0) {
                    main.removeCallbacks(streamPump);
                    streamPump.run();
                } else if (!streamPumpPending) {
                    streamPumpPending = true;
                    main.postDelayed(streamPump, wait);
                }
            } catch (Throwable ignore) { }
        }
        public void onDone(String text) {
            main.removeCallbacks(streamPump);
            streamPumpPending = false;
            try { loadConvs(); } catch (Throwable ignore) { }   // 以磁盘为准：定稿内容由引擎写好了
            busy = false;
            try { updateSendBtn(); } catch (Throwable ignore) { }
            try {
                if (statusText != null) { statusText.setText("\u25cf"); statusText.setTextColor(GOOD); }
                renderList();
                renderChat();
            } catch (Throwable ignore) { }
        }
        public void onError(String msg) {
            main.removeCallbacks(streamPump);
            streamPumpPending = false;
            try { loadConvs(); } catch (Throwable ignore) { }
            busy = false;
            try { updateSendBtn(); } catch (Throwable ignore) { }
            try {
                if (statusText != null) {
                    statusText.setText("\u25cf 出错");
                    statusText.setTextColor(BAD);
                }
                renderChat();
            } catch (Throwable ignore) { }
        }
    };

    /** 组装 system prompt：时间、语言约束、知识库、联网结果（发送瞬间快照）。 */
    String buildSysPrompt(JSONObject conv) {
        String sys = conv == null ? "" : conv.optString("sys", "");
        long now = System.currentTimeMillis();
        StringBuilder sysFull = new StringBuilder(sys == null ? "" : sys);
        try {
            if (sp.getBoolean("time", true)) {
                sysFull.append("\n\n[系统时间] 现在是 ").append(dayStr(now))
                        .append(" ").append(timeStr(now)).append("。");
                // 附加星期与年份：dayStr/timeStr 只有月日时分，
                // 单独补全，让"今天星期几/这是哪一年"这类问题可直接回答。
                java.util.Calendar cal = java.util.Calendar.getInstance();
                int wd = cal.get(java.util.Calendar.DAY_OF_WEEK);
                String[] wnames = {"一", "二", "三", "四", "五", "六", "日"};
                sysFull.append(" 星期").append(wnames[wd - 1])
                        .append("，").append(cal.get(java.util.Calendar.YEAR)).append("年。");
            }
            // 本地小模型默认没有 system prompt，容易被带成英文/输出 LaTeX 源码。
            if (engine().equals("local")) {
                sysFull.append("\n\n[回复要求] 无论用户用什么语言提问，你都必须用简体中文回复。"
                        + "解答数学/物理题目时优先用纯文本和常见符号（如 ×、÷、²、√、π），"
                        + "尽量不用 $...$ LaTeX 和 ** 加粗标记，避免显示成乱码。");
            }
            String serve = serveBase();
            String userMsg = lastUserText();
            String kb = sp.getString("kb", "").trim();
            if (!serve.isEmpty() && !kb.isEmpty() && !userMsg.isEmpty()) {
                String r = ragQuery(serve, userMsg, kb);
                if (r != null) sysFull.append("\n\n[知识库：").append(kb).append("]\n").append(r);
            }
            if (!serve.isEmpty() && sp.getBoolean("web", false) && !userMsg.isEmpty()) {
                String r = webSearch(serve, userMsg);
                if (r != null) sysFull.append("\n\n[联网搜索结果]\n").append(r);
            }
        } catch (Throwable ignore) { }
        return sysFull.toString();
    }

    /**
     * 按字符预算从后往前装历史（交给引擎线程的深拷贝，避免它回读 Activity 的数组）。
     *
     * 旧版硬编码"最近 40 条"：40 条之后的历史一律不发给模型，电脑端 128K 线路等于被浪费，
     * 聊过十几轮就开始"失忆"。现在按 {@link #historyCharBudget()} 的预算装，128K 档约能带
     * 9.8 万字符（≈6～9 万汉字），短消息能带几百条、长消息自动少带，两头都不浪费。
     */
    JSONArray buildHistory(JSONArray msgs) {
        JSONArray out = new JSONArray();
        try {
            int budget = historyCharBudget();
            int used = 0;
            ArrayList<JSONObject> picked = new ArrayList<>();
            for (int i = msgs.length() - 1; i >= 0; i--) {
                JSONObject mm = msgs.optJSONObject(i);
                if (mm == null || mm.optBoolean("live", false)) continue;
                int len = msgCharLen(mm);
                if (used + len > budget) {
                    // 最后一条再长也得带上，否则模型连当前问题都看不到
                    if (picked.isEmpty()) picked.add(new JSONObject(mm.toString()));
                    break;
                }
                picked.add(new JSONObject(mm.toString()));
                used += len;
            }
            for (int i = picked.size() - 1; i >= 0; i--) out.put(picked.get(i)); // 翻回正序
        } catch (Throwable ignore) { }
        return out;
    }

    /**
     * 发给模型的历史字符预算：跟随「上下文档位」。
     * 中文按 1 字符≈1 token 保守估算（实际约 0.6～0.8），再留 25% 给 system prompt 与输出。
     * 电脑端 128K → 9.8 万字符；256K → 19.6 万；352K → 27 万。
     */
    int historyCharBudget() {
        int ctx = readCtxLocal();
        int b = (int) (ctx * 0.75);
        if (b < 8000) b = 8000;
        if (b > 500000) b = 500000;
        return b;
    }

    /** 一条消息的字符数（图片消息的 content 是数组，按各段 text 累加）。 */
    int msgCharLen(JSONObject m) {
        Object c = m.opt("content");
        if (c == null) return 0;
        if (c instanceof JSONArray) {
            JSONArray a = (JSONArray) c;
            int n = 0;
            for (int j = 0; j < a.length(); j++) {
                JSONObject p = a.optJSONObject(j);
                if (p != null) n += p.optString("text", "").length();
            }
            return n;
        }
        return c.toString().length();
    }

    // ---------- send + streaming ----------

    void sendMsg() {
        String text = input.getText().toString().trim();
        if (text.isEmpty() && pendingImg == null) return;
        if (busy) return;
        input.setText("");
        updateSendBtn();
        hideKeyboard();
        hideEmojiPanel();
        JSONObject conv = curConv();
        if (pendingImg != null) {
            addUser(text + " 🖼");
            appendMsgImg(text, pendingImg);
            pendingImg = null;
        } else {
            addUser(text);
            appendMsg("user", text);
        }
        saveConvs();
        if (conv != null) titleTop.setText(conv.optString("title", "新对话"));
        TextView bubble = addAssistant("…");
        bubble.setTextColor(DIM);
        busy = true;
        statusText.setText("● 思考中…");
        statusText.setTextColor(GOOD);
        startChat(conv, bubble);
    }

    void startChat(final JSONObject conv, final TextView bubble) {
        String eng = engine();
        if (eng.equals("local") && !LocalEngine.isReady()) {
            bubble.setText("本地模型启动中（首次 1～3 分钟），就绪后自动发送…");
            bubble.setTextColor(HINT);
            bootLocal();
            main.postDelayed(new Runnable() {
                public void run() {
                    if (!busy) return;
                    if (LocalEngine.isReady()) {
                        bubble.setText("…");
                        bubble.setTextColor(DIM);
                        startChat(conv, bubble);
                    } else if (!LocalEngine.isStarting() && !LocalEngine.lastError().isEmpty()) {
                        bubble.setText("本地模型启动失败：" + LocalEngine.lastError());
                        bubble.setTextColor(BAD);
                        busy = false;
                        statusText.setText("● 出错");
                        statusText.setTextColor(BAD);
                    } else {
                        main.postDelayed(this, 2000);
                    }
                }
            }, 2000);
            return;
        }
        String host, model, key;
        if (eng.equals("hermes")) {
            // 多地址自动选路：多线路探测，代替死 IP（见 HermesEndpoint）。
            host = HermesEndpoint.resolve(this);
            model = "hermes-agent";
            key = sp.getString("hermesKey", "").trim();
        } else if (eng.equals("local")) {
            host = LocalEngine.baseUrl();
            model = "jiujiu-local";
            key = "x";
        } else {
            host = sp.getString("host", DEF_HOST);
            model = sp.getString("model", DEF_MODEL);
            key = sp.getString("key", "x");
        }
        // 自部署版：还没配服务器地址时给出明确指引，而不是抛连接错误。
        if (!eng.equals("local") && host.trim().isEmpty()) {
            bubble.setText("尚未配置模型服务器：点输入框右侧 ＋ → 设置 → "
                    + "填写服务器地址（OpenAI 兼容接口）；\n"
                    + "或在 Android/data/com.jiujiu.assistant/files/ 放 model.gguf 后切「手机本地」线路。");
            bubble.setTextColor(BAD);
            busy = false;
            return;
        }
        JSONArray msgs = curMsgs();
        try {
            // 先把占位回复写进会话数据（live 标记），流式过程中由引擎按 convId 持续落盘。
            // 这样切屏/退后台/进程被杀都不丢已收到的内容。
            for (int i = msgs.length() - 1; i >= 0; i--) {
                JSONObject lm0 = msgs.optJSONObject(i);
                if (lm0 != null && lm0.optBoolean("live", false)) { lm0.remove("live"); break; }
            }
            JSONObject lm = new JSONObject();
            lm.put("role", "assistant");
            lm.put("content", "");
            lm.put("t", System.currentTimeMillis());
            lm.put("live", true);
            msgs.put(lm);
            saveConvs();
        } catch (Exception e) {}
        // system prompt 与历史在这里快照好，引擎线程不再回读 Activity 的任何状态
        streamBubble = bubble;
        String sysFull = buildSysPrompt(conv);
        JSONArray hist = buildHistory(msgs);
        ChatEngine.start(this, curId, host, model, key, sysFull, hist, streamSink);
    }


    String readAll(InputStream in) {
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = br.readLine()) != null) sb.append(l);
            br.close();
            return sb.toString();
        } catch (Exception e) { return ""; }
    }

    String lastUserText() {
        try {
            JSONArray ms = curMsgs();
            for (int i = ms.length() - 1; i >= 0; i--) {
                JSONObject m = ms.optJSONObject(i);
                if (m == null || !"user".equals(m.optString("role"))) continue;
                Object ct = m.opt("content");
                if (ct instanceof JSONArray) {
                    JSONArray a = (JSONArray) ct;
                    for (int j = 0; j < a.length(); j++) {
                        JSONObject p = a.optJSONObject(j);
                        if (p != null && "text".equals(p.optString("type")))
                            return p.optString("text", "");
                    }
                    return "";
                }
                return ct == null ? "" : ct.toString();
            }
        } catch (Exception e) {}
        return "";
    }

    // ---------- serve.py features (time / rag / web) ----------

    String serveBase() {
        String s = sp.getString("serveHost", "").trim();
        if (!s.isEmpty()) return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
        String h = sp.getString("host", DEF_HOST).trim();
        try {
            int sch = h.indexOf("//");
            int pathStart = h.indexOf('/', sch + 2);
            String root = pathStart > 0 ? h.substring(0, pathStart) : h;
            int colon = root.lastIndexOf(':');
            if (colon > sch + 1) root = root.substring(0, colon + 1) + "8643";
            else root = root + ":8643";
            return root;
        } catch (Exception e) { return ""; }
    }

    String webSearch(String serve, String q) {
        try {
            String u = serve + "/api/search?q=" + URLEncoder.encode(q, "UTF-8") + "&count=3";
            JSONObject j = new JSONObject(httpGet(u));
            JSONArray r = j.optJSONArray("results");
            if (r == null) return null;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < r.length(); i++) {
                JSONObject it = r.getJSONObject(i);
                sb.append(i + 1).append(". ").append(it.optString("title")).append("\n")
                  .append("   ").append(it.optString("snippet")).append("\n")
                  .append("   ").append(it.optString("link")).append("\n");
            }
            return sb.length() == 0 ? null : sb.toString();
        } catch (Exception e) { return null; }
    }

    String ragQuery(String serve, String q, String kb) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(serve + "/api/rag/query").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            JSONObject b = new JSONObject();
            b.put("query", q);
            b.put("k", 10);
            OutputStream os = c.getOutputStream();
            os.write(b.toString().getBytes("UTF-8"));
            os.close();
            String resp = readAll(c.getInputStream());
            JSONObject j = new JSONObject(resp);
            JSONArray r = j.optJSONArray("results");
            if (r == null) return null;
            StringBuilder sb = new StringBuilder();
            int n = 0;
            for (int i = 0; i < r.length(); i++) {
                JSONObject it = r.getJSONObject(i);
                String src = it.optString("source", "");
                if (src.contains(kb) && n < 3) {
                    sb.append("【").append(src).append("】").append(it.optString("text", "")).append("\n");
                    n++;
                }
            }
            return n == 0 ? null : sb.toString();
        } catch (Exception e) { return null; }
    }

    String httpGet(String u) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            return readAll(c.getInputStream());
        } catch (Exception e) { return ""; }
    }

    // ---------- settings ----------

    TextView label(String t) {
        TextView l = new TextView(this);
        l.setText(t);
        l.setTextColor(DIM);
        l.setTextSize(12);
        l.setPadding(0, dp(10), 0, dp(4));
        return l;
    }

    EditText field(String hint, String value, boolean multiline) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(DIM);
        e.setTextColor(TXT);
        e.setTextSize(13);
        e.setBackground(card(CARD, 8.0f));
        e.setPadding(dp(12), dp(9), dp(12), dp(9));
        if (multiline) {
            e.setMinLines(3);
            e.setGravity(Gravity.TOP);
        } else {
            e.setSingleLine(true);
        }
        e.setText(value);
        return e;
    }

    void showSettings() {
        final JSONObject conv = curConv();
        LinearLayout rootL = new LinearLayout(this);
        rootL.setOrientation(LinearLayout.VERTICAL);
        rootL.setBackgroundColor(BG);
        rootL.setPadding(dp(16), dp(12), dp(16), dp(12));

        LinearLayout arow = new LinearLayout(this);
        arow.setOrientation(LinearLayout.HORIZONTAL);
        arow.setGravity(Gravity.CENTER_VERTICAL);
        ImageView av = new ImageView(this);
        av.setImageBitmap(avatar);
        av.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        arow.addView(av);
        TextView at = new TextView(this);
        at.setText("  换头像");
        at.setTextColor(ACCENT);
        at.setTextSize(14);
        arow.addView(at);
        arow.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { pickAvatar(); }
        });
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        alp.bottomMargin = dp(10);
        rootL.addView(arow, alp);

        // ---------- 线路（三档） ----------
        // 一个页面管三档：点一下切换，下面的字段跟着变，不用退出去重进。
        rootL.addView(label("模型跑在哪（点一下切换）"));
        sgLocal = new LinearLayout(this);
        sgRemote = new LinearLayout(this);
        sgHermes = new LinearLayout(this);
        LinearLayout[] sgAll = { sgLocal, sgRemote, sgHermes };
        for (LinearLayout g : sgAll) g.setOrientation(LinearLayout.VERTICAL);

        sgTabs = new TextView[3];
        final String[] EKEYS = { "local", "pc", "hermes" };
        final String[] ENAMES = { "📱 手机本地", "🌐 自己填地址", "🤖 网关" };
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < 3; i++) {
            TextView tv = new TextView(this);
            tv.setText(ENAMES[i]);
            tv.setTextSize(12);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(4), dp(9), dp(4), dp(9));
            final String k = EKEYS[i];
            tv.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { pickEngine(k); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = dp(6);
            tabRow.addView(tv, lp);
            sgTabs[i] = tv;
        }
        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tabLp.bottomMargin = dp(10);
        rootL.addView(tabRow, tabLp);

        // 模型商店入口（2026-12-28 第三档）
        LinearLayout srowM = new LinearLayout(this);
        srowM.setOrientation(LinearLayout.HORIZONTAL);
        srowM.setGravity(Gravity.CENTER_VERTICAL);
        TextView im = new TextView(this);
        im.setText("📦");
        im.setTextColor(DIM);
        im.setTextSize(17);
        im.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        im.setGravity(Gravity.CENTER);
        srowM.addView(im);
        TextView mt = new TextView(this);
        mt.setText("  模型商店（下载/切换/删除本地模型）");
        mt.setTextColor(ACCENT);
        mt.setTextSize(14);
        srowM.addView(mt);
        srowM.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showModelStore(); }
        });
        LinearLayout.LayoutParams slpM = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slpM.bottomMargin = dp(10);
        sgLocal.addView(srowM, slpM);
        rootL.addView(sgLocal);

        TextView trow = new TextView(this);
        trow.setText("外观：" + themeName() + "（点一下切换）");
        trow.setTextColor(DIM);
        trow.setTextSize(14);
        trow.setPadding(0, dp(4), 0, dp(10));
        trow.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { cycleTheme(); }
        });
        rootL.addView(trow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        sgRemote.addView(label("接口地址（云端 API 或局域网电脑，OpenAI 兼容）"));
        fHost = field("https://api.xxx.com/v1   或   http://192.168.1.10:11434/v1",
                sp.getString("host", DEF_HOST), false);
        sgRemote.addView(fHost);
        sgRemote.addView(label("模型名"));
        fModel = field("服务商给的模型名，例如 qwen3:8b", sp.getString("model", DEF_MODEL), false);
        sgRemote.addView(fModel);
        sgRemote.addView(label("API Key（本地服务可空）"));
        fKey = field("服务商给的 key；本地服务留空", sp.getString("key", ""), false);
        sgRemote.addView(fKey);
        rootL.addView(sgRemote);

        rootL.addView(label("电脑服务地址（联网搜索/知识库用；可空则从接口地址推导）"));
        fServe = field("请填入自己的", sp.getString("serveHost", ""), false);
        rootL.addView(fServe);
        rootL.addView(label("知识库名称（可空；提问时附带该知识库的内容）"));
        fKb = field("请填入自己的", sp.getString("kb", ""), false);
        rootL.addView(fKb);

        sgHermes.addView(label("Hermes 网关地址（一行一个，自动探测选路）"));
        fHHost = field("http://192.168.1.10:8642/v1\n（一行一个）",
                sp.contains("hermesHosts") ? sp.getString("hermesHosts", "")
                        : (sp.contains("hermesHost") ? sp.getString("hermesHost", "") : ""),
                true);
        sgHermes.addView(fHHost);
        sgHermes.addView(label("Hermes Key（可空）"));
        fHKey = field("网关的 API Key", sp.getString("hermesKey", ""), false);
        sgHermes.addView(fHKey);
        rootL.addView(sgHermes);

        fWeb = new CheckBox(this);
        fWeb.setText("联网搜索");
        fWeb.setTextColor(TXT);
        fWeb.setTextSize(14);
        fWeb.setChecked(sp.getBoolean("web", false));
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        wlp.topMargin = dp(10);
        rootL.addView(fWeb, wlp);

        fTime = new CheckBox(this);
        fTime.setText("显示系统时间（让 AI 知道现在几点）");
        fTime.setTextColor(TXT);
        fTime.setTextSize(14);
        fTime.setChecked(sp.getBoolean("time", true));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(10);
        rootL.addView(fTime, tlp);

        Button tb = new Button(this);
        tb.setText("测试连接");
        tb.setTextSize(14);
        tb.setBackgroundColor(CARD);
        tb.setTextColor(TXT);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(10);
        rootL.addView(tb, blp);
        tb.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { testConnection(); }
        });

        rootL.addView(label("这个对话的性格（只影响当前对话）"));
        fSys = field("例如：你是我的私人助手，叫我老板，说话短。",
                conv == null ? "" : conv.optString("sys", ""), true);
        rootL.addView(fSys);

        // 字段都建好后按当前线路定显隐；点上面的档位只切显隐，不重开对话框。
        applyEngineUi();

        ScrollView sv = new ScrollView(this);
        sv.addView(rootL, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        new AlertDialog.Builder(this)
                .setTitle("设置 · " + (conv == null ? "新对话" : conv.optString("title", "新对话")))
                .setView(sv)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        saveSettings(conv);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 点档位：存偏好，本地档顺手拉起引擎，然后只切显隐（不重开对话框）。 */
    void pickEngine(String k) {
        boolean same = k.equals(engine());
        if (!same) {
            sp.edit().putString("engine", k).apply();
            if (k.equals("local")) bootLocal();
            if (statusText != null && k.equals("local")) {
                statusText.setText("● 本地模型启动中…");
                statusText.setTextColor(HINT);
            }
        }
        applyEngineUi();
    }

    /** 按当前线路刷新档位条样式与字段分组显隐。 */
    void applyEngineUi() {
        String e = engine();
        String[] keys = { "local", "pc", "hermes" };
        if (sgTabs != null) {
            for (int i = 0; i < sgTabs.length && i < keys.length; i++) {
                boolean on = keys[i].equals(e);
                sgTabs[i].setTextColor(on ? ACCENT : DIM);
                sgTabs[i].setTypeface(null, on ? Typeface.BOLD : Typeface.NORMAL);
                sgTabs[i].setBackground(card(on ? CARD : BG, 8.0f));
            }
        }
        if (sgLocal != null) sgLocal.setVisibility("local".equals(e) ? View.VISIBLE : View.GONE);
        if (sgRemote != null) sgRemote.setVisibility("pc".equals(e) ? View.VISIBLE : View.GONE);
        if (sgHermes != null) sgHermes.setVisibility("hermes".equals(e) ? View.VISIBLE : View.GONE);
    }

    void saveSettings(final JSONObject conv) {
        String host = fHost.getText().toString().trim();
        String model = fModel.getText().toString().trim();
        String key = fKey.getText().toString().trim();
        String sys = fSys.getText().toString().trim();
        String serve = fServe.getText().toString().trim();
        String kb = fKb.getText().toString().trim();
        String hHost = fHHost.getText().toString().trim();
        String hKey = fHKey.getText().toString().trim();
        boolean web = fWeb.isChecked();
        boolean time = fTime.isChecked();
        // 多行地址：整份存 "hermesHosts"（一行一个）；第一行同步存 "hermesHost" 兼容旧读取方。
        String hFirst = "";
        for (String line : hHost.split("\\r?\\n")) {
            String s = line.trim();
            if (!s.isEmpty() && !s.startsWith("#")) { hFirst = s; break; }
        }
        sp.edit()
                .putString("host", host).putString("model", model).putString("key", key)
                .putString("sys", sys)
                .putString("serveHost", serve).putString("kb", kb)
                .putString("hermesHosts", hHost).putString("hermesHost", hFirst)
                .putString("hermesKey", hKey)
                .putBoolean("web", web)
                .putBoolean("time", time)
                .apply();
        if (conv != null) {
            try { conv.put("sys", sys); } catch (Exception e) {}
        }
        saveConvs();
        renderList();
        Toast.makeText(this, "已保存（只改这个对话）", Toast.LENGTH_SHORT).show();
    }

    /**
     * 测试当前线路：手机本地只看引擎状态；自己填地址测接口地址；网关测第一行地址。
     * 失败按原因分类，别只丢一个 HTTP 状态码出去。
     */
    void testConnection() {
        String eng = engine();
        if (eng.equals("local")) {
            Toast.makeText(this, LocalEngine.isReady() ? "本地引擎已就绪"
                    : "本地引擎未启动：模型商店里下一个模型，或检查是否已放 GGUF",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String raw;
        final String key;
        if (eng.equals("hermes")) {
            raw = "";
            for (String line : fHHost.getText().toString().split("\\r?\\n")) {
                String s = line.trim();
                if (!s.isEmpty() && !s.startsWith("#")) { raw = s; break; }
            }
            key = fHKey.getText().toString().trim();
        } else {
            raw = fHost.getText().toString().trim();
            key = fKey.getText().toString().trim();
        }
        if (!raw.isEmpty() && !raw.contains("://")) raw = "http://" + raw;
        final String host = raw;
        if (host.isEmpty()) {
            Toast.makeText(this, "先填地址。云端形如 https://api.xxx.com/v1，"
                    + "局域网形如 http://192.168.1.10:11434/v1", Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(this, "测试中…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                String msg;
                String base = host;
                while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                try {
                    HttpURLConnection c = (HttpURLConnection)
                            new URL(base + "/models").openConnection();
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(8000);
                    c.setRequestProperty("Authorization", "Bea" + "rer " + key);
                    int code = c.getResponseCode();
                    InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
                    String body = is == null ? "" : readAll(is);
                    if (code >= 200 && code < 300) {
                        int n = -1;
                        try {
                            JSONArray d = new JSONObject(body).optJSONArray("data");
                            if (d != null) n = d.length();
                        } catch (Exception ignore) { }
                        msg = n >= 0 ? "通，共 " + n + " 个模型"
                                : "通了，但返回的不是标准模型列表（可能是网关）";
                    } else if (code == 401 || code == 403) {
                        msg = "密钥不对（HTTP " + code + "）";
                    } else if (code == 404) {
                        msg = "地址路径不对，结尾应该是 /v1（HTTP 404）";
                    } else if (code == 400) {
                        msg = "地址通了但请求被拒（HTTP 400），多半是模型名不对";
                    } else {
                        msg = "连接失败：HTTP " + code + " " + ChatEngine.cap(body, 80);
                    }
                } catch (java.net.UnknownHostException e) {
                    msg = "域名解析失败，地址可能打错了：" + host;
                } catch (java.net.SocketTimeoutException e) {
                    msg = "超时：两台设备是否在同一 WiFi，服务是否在跑";
                } catch (java.net.ConnectException e) {
                    msg = "连不上：端口没开或被防火墙拦了";
                } catch (Exception e) {
                    msg = "连接失败：" + e.getMessage();
                }
                final String f = msg;
                main.post(new Runnable() {
                    public void run() {
                        Toast.makeText(MainActivity.this, f, Toast.LENGTH_LONG).show();
                    }
                });
            }
        }).start();
    }

    // ---------- 模型商店（2026-12-28 第三档） ----------

    /** 当前选中模型的文件名（"default" = model.gguf）。 */
    String modelName(String key) {
        if ("default".equals(key)) return "model.gguf";
        ModelStore.Repo r = ModelStore.findByKey(key);
        return r != null ? r.name : ("model-" + key + ".gguf");
    }

    /** 商店监听器：下载进度/完成/失败时刷新界面。
     *  （notifyAll_ 可能在下载线程里调用，视图操作统一切回主线程。） */
    final Runnable storeListener = new Runnable() {
        public void run() {
            try {
                main.post(new Runnable() { public void run() { storeTick(); } });
            } catch (Throwable ignore) {}
        }
    };
    /** 已处理过"下载完成"事件的模型 key（防重复弹提示/重复重启引擎）。 */
    String storeDoneKey = null;

    void storeTick() {
        try {
            ModelStore st = ModelStore.get(this);
            ModelStore.Task t = st.lastTask();
            // 下载完成：自动选用新模型，并把本地引擎弄就绪——
            // （v1.5 bug：下载完不切模型，引擎还找不到的旧模型，发消息就不回答）
            if (t != null && t.done && t.error == null && !t.repo.key.equals(storeDoneKey)) {
                storeDoneKey = t.repo.key;
                sp.edit().putString("localModel", t.repo.key).apply();
                Toast.makeText(this, "✔ " + t.repo.name + " 下载完成，已设为当前模型",
                        Toast.LENGTH_LONG).show();
                String eng = engine();
                if (eng.equals("local")) {
                    if (LocalEngine.isReady() || LocalEngine.isStarting())
                        LocalEngine.restart(this, null);
                    else bootLocal();
                } else if (eng.equals("pc") && sp.getString("host", DEF_HOST).trim().isEmpty()) {
                    // 还没配过服务器：直接切「手机本地」线路，下载完就能聊
                    sp.edit().putString("engine", "local").apply();
                    bootLocal();
                    Toast.makeText(this, "已切到「手机本地」线路，稍候即可对话",
                            Toast.LENGTH_LONG).show();
                }
            }
            if (storeDlg != null && storeDlg.isShowing()) renderStore(storeDlg);
            else if (storeRoot != null && storeOpen) renderStore(null);
        } catch (Throwable ignore) {}
    }
    AlertDialog storeDlg;
    boolean storeOpen;          // 商店当前应可见（用户没主动关）：意外消失时自动重开
    LinearLayout storeRoot;
    ScrollView storeScroll;
    TextView storeStatus, storeProgress;

    void showModelStore() {
        // 重入保护：对话框已开着就先关掉旧的
        if (storeDlg != null) {
            try { storeDlg.dismiss(); } catch (Throwable ignore) {}
            storeDlg = null;
        }
        LinearLayout rootS = new LinearLayout(this);
        rootS.setOrientation(LinearLayout.VERTICAL);
        rootS.setPadding(dp(16), dp(10), dp(16), dp(10));
        storeStatus = new TextView(this);
        storeStatus.setTextColor(DIM);
        storeStatus.setTextSize(12);
        storeStatus.setPadding(0, 0, 0, dp(6));
        rootS.addView(storeStatus);
        storeScroll = new ScrollView(this);
        storeScroll.addView(rootS, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        storeDlg = new AlertDialog.Builder(this)
                .setTitle("模型商店")
                .setView(storeScroll)
                .setNegativeButton("关闭", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        ModelStore.get(MainActivity.this).removeListener(storeListener);
                    }
                })
                .setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                    public void onDismiss(android.content.DialogInterface d) {
                        storeDlg = null;
                        storeOpen = false;   // 用户主动关的：下载进度来了不再自动重开
                    }
                })
                .show();
        storeRoot = rootS;   // 直接持有根视图，renderStore 不再遍历视图树找它
        storeOpen = true;
        ModelStore st0 = ModelStore.get(this);
        st0.removeListener(storeListener);   // 先移除再添加，防止重复监听
        st0.addListener(storeListener);
        renderStore(storeDlg);
    }

    void renderStore(AlertDialog dlg) {
        // 商店对话框被系统关掉/意外消失（v1.5 的 bug：点下载后页面消失）→ 重新打开，进度不断。
        // storeOpen=false 表示用户主动关的，不重开。
        if (dlg == null && storeDlg == null && storeRoot != null && storeOpen) {
            showModelStore();
        }
        LinearLayout root = storeRoot;
        if (root == null) return;
        root.removeAllViews();
        final ModelStore st = ModelStore.get(this);

        // 状态行：当前选中模型 + 总占用
        String sel = LocalEngine.selectedKey(this);
        long total = ModelStore.totalBytes(this);
        int curCtx = readCtxLocal();
        storeStatus.setText("当前模型：" + modelName(sel) + " · 占用 "
                + ModelStore.humanSize(total) + " · 上下文 " + ctxChipLabel(curCtx));
        root.addView(storeStatus);

        // 2026-12-31 一键选择上下文：档位置顶，点一下切换；引擎在跑立即重启加载
        // 2027-01-01 这档同时决定"发给模型的历史长度"，电脑端线路也吃这档（本地引擎吃内存，远程吃窗口）
        root.addView(label("上下文档位（本地引擎 + 发送历史，点一下切换）"));
        // 256K / 352K 只影响发送历史：手机本地引擎在 LocalEngine 里钳到 128K
        final int[] CTX = { 4096, 8192, 16384, 32768, 65536, 131072, 262144, 360448 };
        android.widget.HorizontalScrollView chS = new android.widget.HorizontalScrollView(this);
        chS.setHorizontalScrollBarEnabled(false);
        LinearLayout chRow = new LinearLayout(this);
        chRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView selChip = null;
        for (int i = 0; i < CTX.length; i++) {
            final int v = CTX[i];
            final boolean on = v == curCtx;
            TextView chip = new TextView(this);
            chip.setText(ctxChipLabel(v));
            chip.setTextSize(12.5f);
            chip.setGravity(Gravity.CENTER);
            // 2026-12-31 芯片收紧：让 6 个档位在对话框里尽量一屏放下
            chip.setPadding(dp(9), dp(7), dp(9), dp(7));
            if (on) {
                chip.setTextColor(Color.WHITE);
                chip.setTypeface(Typeface.DEFAULT_BOLD);
                chip.setBackground(card(ACCENT, 16.0f));
                selChip = chip;
            } else {
                chip.setTextColor(TXT);
                chip.setBackground(card(CARD, 16.0f));
            }
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.rightMargin = dp(5);
            chip.setLayoutParams(clp);
            chip.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v2) { setCtxLocal(v, dlg); }
            });
            chRow.addView(chip);
        }
        chS.addView(chRow, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams chslp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        chslp.bottomMargin = dp(4);
        root.addView(chS, chslp);
        // 2026-12-31 窄屏下芯片行可滚动：把选中档位滚进视野，保证高亮可见
        if (selChip != null) {
            final TextView selC = selChip;
            final android.widget.HorizontalScrollView hsv = chS;
            chS.post(new Runnable() {
                public void run() {
                    // 最小滚动：选中芯片已完整在视野内就不动，避免把左端顶出去
                    int left = selC.getLeft() - hsv.getScrollX();
                    int right = selC.getRight() - hsv.getScrollX();
                    if (left >= 0 && right <= hsv.getWidth()) return;
                    int x = selC.getLeft() - (hsv.getWidth() - selC.getWidth()) / 2;
                    hsv.scrollTo(Math.max(0, x), 0);
                }
            });
        }
        TextView chNote = new TextView(this);
        chNote.setText("这个档位管两件事：手机本地引擎的上下文大小，以及每次发给模型的历史长度。\n"
                + "电脑端线路按这档带历史：128K≈9.8 万字，256K≈19.6 万字，352K≈27 万字；\n"
                + "256K / 352K 只对电脑端有效（手机本地引擎最多 128K）。\n"
                + "手机本地跑更吃内存、加载更慢，12GB 建议 32K～64K，起不来或变卡就降一档。");
        chNote.setTextColor(HINT);
        chNote.setTextSize(11.5f);
        chNote.setLineSpacing(dp(3.0f), 1.0f);
        chNote.setPadding(0, dp(2), 0, dp(6));
        root.addView(chNote, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 下载进度区（v1.5 bug：任务完成后条件把它整个隐藏了，"✔ 下载完成"永远看不到）
        final ModelStore.Task t = st.lastTask();
        if (t != null && !t.cancelled) {
            LinearLayout pbox = new LinearLayout(this);
            pbox.setOrientation(LinearLayout.VERTICAL);
            pbox.setBackground(card(CARD, 8.0f));
            pbox.setPadding(dp(12), dp(8), dp(12), dp(8));
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            plp.bottomMargin = dp(10);
            storeProgress = new TextView(this);
            storeProgress.setTextColor(TXT);
            storeProgress.setTextSize(13);
            String line = t.repo.name + "\n";
            if (t.done && t.error == null) {
                line += "✔ 下载完成：" + ModelStore.humanSize(t.downloaded);
            } else if (t.error != null && !t.error.isEmpty()) {
                line += t.error;
            } else if (t.paused) {
                line += "已暂停 " + ModelStore.humanSize(t.downloaded);
            } else if (t.total > 0) {
                int pct = (int) (t.downloaded * 100 / t.total);
                line += pct + "% · " + ModelStore.humanSize(t.downloaded) + " / "
                        + ModelStore.humanSize(t.total);
            } else {
                line += ModelStore.humanSize(t.downloaded);
            }
            storeProgress.setText(line);
            pbox.addView(storeProgress, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            // 控制按钮：暂停/恢复/取消/重试
            LinearLayout brow = new LinearLayout(this);
            brow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.topMargin = dp(6);
            if (t.done && t.error == null) {
                // 已完成：什么都不放（监听器会移除这个分支）
            } else if (t.error != null && !t.error.isEmpty()) {
                brow.addView(storeBtn("重新下载", ACCENT, new View.OnClickListener() {
                    public void onClick(View v) { st.download(t.repo); }
                }), lpW());
            } else if (t.paused) {
                brow.addView(storeBtn("继续", ACCENT, new View.OnClickListener() {
                    public void onClick(View v) { st.resumeCurrent(); }
                }), lpW());
                brow.addView(storeBtn("取消", BAD, new View.OnClickListener() {
                    public void onClick(View v) { st.cancelCurrent(); }
                }), lpW());
            } else {
                brow.addView(storeBtn("暂停", DIM, new View.OnClickListener() {
                    public void onClick(View v) { st.pauseCurrent(); }
                }), lpW());
                brow.addView(storeBtn("取消", BAD, new View.OnClickListener() {
                    public void onClick(View v) { st.cancelCurrent(); }
                }), lpW());
            }
            if (brow.getChildCount() > 0) pbox.addView(brow, blp);
            root.addView(pbox, plp);
        }

        // 已下载模型列表：选中/删除/校验
        java.util.List<Object[]> inst = ModelStore.installed(this);
        root.addView(label("已下载的模型（点击设为当前）"));
        if (inst.isEmpty()) {
            TextView none = new TextView(this);
            none.setText("还没有模型。下面选一个下载，或把 GGUF 重命名为\n"
                    + "model.gguf 放进 Android/data/com.jiujiu.assistant/files/");
            none.setTextColor(DIM);
            none.setTextSize(12);
            none.setPadding(0, dp(4), 0, dp(4));
            root.addView(none, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        for (final Object[] io : inst) {
            final String key = (String) io[0];
            final long sz = (Long) io[2];
            boolean isSel = key.equals(sel);
            LinearLayout rowL = new LinearLayout(this);
            rowL.setOrientation(LinearLayout.HORIZONTAL);
            rowL.setGravity(Gravity.CENTER_VERTICAL);
            rowL.setBackground(card(isSel ? SEL : CARD, 8.0f));
            rowL.setPadding(dp(12), dp(10), dp(6), dp(10));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(6);
            TextView nm = new TextView(this);
            nm.setText((isSel ? "● " : "○ ") + modelName(key) + "  " + ModelStore.humanSize(sz));
            nm.setTextColor(isSel ? ACCENT : TXT);
            nm.setTextSize(13);
            nm.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
            rowL.addView(nm);
            if (!"default".equals(key)) {
                TextView del = new TextView(this);
                del.setText("删除");
                del.setTextColor(BAD);
                del.setTextSize(13);
                del.setPadding(dp(8), dp(4), dp(8), dp(4));
                del.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        if (!st.deleteModel(key))
                            Toast.makeText(MainActivity.this, "删除失败", Toast.LENGTH_SHORT).show();
                        renderStore(storeDlg);
                    }
                });
                rowL.addView(del);
            }
            rowL.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { selectLocalModel(key, storeDlg); }
            });
            root.addView(rowL, rlp);
        }

        // 仓库列表：一键下载
        root.addView(label("从 ModelScope 下载（断点续传，可暂停）"));
        for (ModelStore.Repo r : ModelStore.REPOS) {
            LinearLayout rowL = new LinearLayout(this);
            rowL.setOrientation(LinearLayout.HORIZONTAL);
            rowL.setGravity(Gravity.CENTER_VERTICAL);
            rowL.setBackground(card(CARD, 8.0f));
            rowL.setPadding(dp(12), dp(12), dp(12), dp(12));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(6);
            TextView nm = new TextView(this);
            nm.setText(r.name);
            nm.setTextColor(TXT);
            nm.setTextSize(13.5f);
            nm.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
            rowL.addView(nm);
            final boolean dl = st.downloading() && st.lastTask() != null
                    && st.lastTask().repo.key.equals(r.key);
            TextView act = new TextView(this);
            act.setText(dl ? "下载中…" : "下载");
            act.setTextColor(dl ? DIM : ACCENT);
            act.setTextSize(13);
            act.setPadding(dp(10), dp(4), dp(4), dp(4));
            act.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (dl) return;
                    st.downloadIfNotRunning(r);
                    renderStore(storeDlg);
                }
            });
            rowL.addView(act);
            rowL.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (!dl) { st.downloadIfNotRunning(r); renderStore(storeDlg); }
                }
            });
            root.addView(rowL, rlp);
        }
    }

    LinearLayout.LayoutParams lpW() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
        p.leftMargin = dp(4);
        p.rightMargin = dp(4);
        return p;
    }

    TextView storeBtn(String text, int color, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(color);
        b.setTextSize(13);
        b.setGravity(Gravity.CENTER);
        b.setBackground(card(CARD, 8.0f));
        b.setPadding(dp(8), dp(8), dp(8), dp(8));
        b.setOnClickListener(l);
        return b;
    }

    /** 切换当前本地模型；若引擎在跑则重启它加载新模型。 */
    void selectLocalModel(final String key, final AlertDialog dlg) {
        sp.edit().putString("localModel", key).apply();
        Toast.makeText(this, "已切换：" + modelName(key), Toast.LENGTH_SHORT).show();
        renderStore(dlg);
        // 引擎正在跑：重启加载新模型（bootLocal 会等就绪）
        if (engine().equals("local") && (LocalEngine.isReady() || LocalEngine.isStarting())) {
            LocalEngine.restart(this, null);
            Toast.makeText(this, "正在重启本地引擎加载新模型…", Toast.LENGTH_LONG).show();
        }
    }

    // ---------- 本地模型上下文档位（2026-12-31 一键选择上下文） ----------

    /**
     * 当前上下文档位值。
     *
     * 4K～352K：超过 128K 的档位只对"发送历史"有意义——手机本地引擎在
     * {@link LocalEngine#spawn} 里自己钳到 131072（模型/内存的物理上限），
     * 所以选 256K/352K 不会撑爆手机，只会让电脑端线路多带历史。
     */
    int readCtxLocal() {
        int v = 32768;
        try { v = sp.getInt("ctxLocal", 32768); } catch (Throwable ignore) { }
        if (v < 4096) v = 4096;
        if (v > 360448) v = 360448;
        return v;
    }

    String ctxChipLabel(int v) {
        return v >= 1024 ? (v / 1024) + "K" : String.valueOf(v);
    }

    /**
     * 一键切换上下文档位：存偏好并立即生效——本地引擎在跑就重启加载新档位，
     * 没在跑则下次启动引擎时生效。档位写入 "ctxLocal"，LocalEngine.spawn 读取。
     *
     * 超过 128K 的档位（256K/352K）只改"发送历史"：本地引擎上限就是 131072，
     * 白重启一次要等 1～3 分钟加载模型，所以这种情况不重启。
     */
    void setCtxLocal(int tokens, AlertDialog dlg) {
        if (readCtxLocal() == tokens) { renderStore(dlg); return; }
        sp.edit().putInt("ctxLocal", tokens).apply();
        renderStore(dlg);
        boolean localEffective = tokens <= 131072;
        if (engine().equals("local") && localEffective
                && (LocalEngine.isReady() || LocalEngine.isStarting())) {
            if (statusText != null) {
                statusText.setText("● 引擎重启中…");
                statusText.setTextColor(HINT);
            }
            LocalEngine.restart(this, new Runnable() {
                public void run() {
                    main.post(new Runnable() {
                        public void run() {
                            if (statusText != null && engine().equals("local")) {
                                statusText.setText("●");
                                statusText.setTextColor(GOOD);
                            }
                        }
                    });
                }
            });
            Toast.makeText(this, "上下文已设为 " + ctxChipLabel(tokens) + "，正在重启本地引擎…",
                    Toast.LENGTH_LONG).show();
        } else if (engine().equals("local")) {
            Toast.makeText(this, "上下文已设为 " + ctxChipLabel(tokens) + "，下次启动引擎生效",
                    Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "上下文已设为 " + ctxChipLabel(tokens)
                    + "（切到「手机本地」线路后生效）", Toast.LENGTH_SHORT).show();
        }
    }

    // ---------- TTS (D: read aloud) ----------

    void initTts() {
        tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
            public void onInit(int status) {
                if (status == TextToSpeech.SUCCESS) {
                    tts.setLanguage(Locale.CHINA);
                    // 2027-01-01: 朗读结束/出错后自动把右上角键复位成 ♪ 状态
                    tts.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
                        public void onStart(String utteranceId) { }
                        public void onDone(String utteranceId) { resetTtsState(); }
                        public void onError(String utteranceId) { resetTtsState(); }
                    });
                }
            }
        });
    }

    void resetTtsState() {
        runOnUiThread(new Runnable() {
            public void run() {
                ttsSpeaking = false;
                setTtsIcon(false);
            }
        });
    }

    // 2027-01-01: 点一次开始朗读，再点一次停止（开关切换）
    void toggleSpeak() {
        if (tts == null) {
            Toast.makeText(this, "语音不可用", Toast.LENGTH_SHORT).show();
            return;
        }
        if (ttsSpeaking) {
            tts.stop();
            ttsSpeaking = false;
            setTtsIcon(false);
        } else if (speakLast()) {
            ttsSpeaking = true;
            setTtsIcon(true);
        }
    }

    void setTtsIcon(boolean speaking) {
        if (ttsBtn == null) return;
        if (speaking) {
            ttsBtn.setText("\u25a0");   // 停止方块
            ttsBtn.setTextColor(ACCENT);
        } else {
            ttsBtn.setText("\u266a");   // 朗读音符
            ttsBtn.setTextColor(TXT);
        }
    }

    boolean speakLast() {
        if (tts == null) return false;
        String text = null;
        JSONArray msgs = curMsgs();
        for (int i = msgs.length() - 1; i >= 0; i--) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            if ("assistant".equals(m.optString("role"))) {
                Object ct = m.opt("content");
                if (ct != null) { text = ct.toString(); break; }
            }
        }
        if (text == null || text.isEmpty() || text.equals("(空回复)")) {
            Toast.makeText(this, "还没有可朗读的内容", Toast.LENGTH_SHORT).show();
            return false;
        }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jiujiu");
        return true;
    }

    // ---------- images ----------

    void pickAvatar() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(i, 1001);
        } catch (Exception e) {
            Toast.makeText(this, "打不开相册", Toast.LENGTH_SHORT).show();
        }
    }

    void pickChatImg() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            // 1003：与全局头像(1001)、会话头像(1002)区分开
            startActivityForResult(i, 1003);
        } catch (Exception e) {
            Toast.makeText(this, "打不开选图器", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        try {
            InputStream in = getContentResolver().openInputStream(data.getData());
            Bitmap b = BitmapFactory.decodeStream(in);
            if (in != null) in.close();
            if (b == null) {
                Toast.makeText(this, req == 1001 ? "换头像失败：" : "图片读取失败",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (req == 1001) {
                Bitmap c = circle(b);
                avatar = c;
                FileOutputStream fo = new FileOutputStream(avatarFile());
                c.compress(Bitmap.CompressFormat.PNG, 100, fo);
                fo.close();
                renderChat();
                renderList();
            } else if (req == 1002) {
                // 每会话头像（2026-12-28）
                if (pendingConvAvatarId != null) {
                    setConvAvatar(pendingConvAvatarId, b);
                    pendingConvAvatarId = null;
                }
            } else {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                b.compress(Bitmap.CompressFormat.JPEG, 85, bo);
                pendingImg = "data:image/jpeg;base64,"
                        + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
                updateSendBtn();
                Toast.makeText(this, "图片已附加", Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, req == 1001 ? "换头像失败：" + e.getMessage() : "图片读取失败",
                    Toast.LENGTH_SHORT).show();
        }
    }
}