package com.jiujiu.assistant;

import android.app.Application;
import android.content.Context;
import java.lang.ref.WeakReference;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 进程级单例（manifest android:name=".JjApp" 注册，漏注册则 onCreate 不执行）。
 *
 * 设计原则（见 2026-12-26 评审意见）：
 *  - 单例只存"轻量状态"：是否忙、当前会话 id、已累计文本的引用。
 *    完整流式接收逻辑仍在 ChatThread（MainActivity 内部类），
 *    但 ChatThread 本身是独立 Thread，不持有 Activity 强引用链上的关键资源；
 *  - 订阅者用 WeakReference：防止单例反向强持 Activity 造成内存泄漏；
 *  - onPause/onDestroy 已把增量落盘（writeLive → SharedPreferences "convs"），
 *    进程被杀后重启从磁盘恢复，不指望内存 —— 单例死了数据不死。
 */
public class JjApp extends Application {
    private static JjApp instance;

    /** 当前是否有在途流式回复。 */
    public volatile boolean streaming;
    /** 在途回复所在会话 id。 */
    public volatile String streamConvId;

    /** 订阅者：Activity 重建后重新订阅，从磁盘缓存补渲染。 */
    private volatile WeakReference<Object> subscriber;

    public static JjApp get(android.content.Context ctx) {
        return (JjApp) ctx.getApplicationContext();
    }

    public static JjApp instance() { return instance; }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    /** Activity onStart 调用；只存弱引用，Activity 死了自然断开。 */
    public void subscribe(Object activity) { subscriber = new WeakReference<>(activity); }

    /** Activity onStop/onDestroy 调用。 */
    public void unsubscribe() { subscriber = null; }

    public Object getSubscriber() {
        return subscriber == null ? null : subscriber.get();
    }

    // ---------- 会话存储：跨 Activity 实例唯一的一份真相 ----------
    //
    // 流在 ChatEngine（独立线程，只认 ApplicationContext）里跑，Activity 可能同时存在新旧两个实例。
    // 两边都改同一份会话数据，所以：
    //  - 所有"读-改-写"都在这把进程级锁里做；
    //  - 写的时候重新从 SharedPreferences 读一遍，改完再写回，绝不拿某个实例的内存快照整体覆盖；
    //  - live 消息按 convId + live 标记定位，不依赖任何 Activity 的下标。

    private static final String PREF = "jiu";        // 与 MainActivity 的 getSharedPreferences("jiu") 同一个文件
    private static final String KEY_CONVS = "convs";
    private static final Object IO_LOCK = new Object();

    private static String readConvsRaw(Context c) {
        try {
            return c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_CONVS, "");
        } catch (Throwable t) { return ""; }
    }

    private static void writeConvsRaw(Context c, JSONArray a) {
        try {
            c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                    .putString(KEY_CONVS, a.toString()).apply();
        } catch (Throwable ignore) { }
    }

    /** 流式增量：把该会话里那条 live 消息改成 snap。没有 live 消息就什么都不做（占位由 Activity 建）。 */
    public static void writeLive(Context c, long convId, String snap) {
        synchronized (IO_LOCK) {
            try {
                String raw = readConvsRaw(c);
                if (raw == null || raw.isEmpty()) return;
                JSONArray a = new JSONArray(raw);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject conv = a.optJSONObject(i);
                    if (conv == null || conv.optLong("id") != convId) continue;
                    JSONArray ms = conv.optJSONArray("msgs");
                    if (ms == null) return;
                    for (int j = ms.length() - 1; j >= 0; j--) {
                        JSONObject m = ms.optJSONObject(j);
                        if (m == null || !m.optBoolean("live", false)) continue;
                        m.put("content", snap == null ? "" : snap);
                        writeConvsRaw(c, a);
                        return;
                    }
                    return;
                }
            } catch (Throwable ignore) { }
        }
    }

    /** 流结束/出错：把 live 消息定稿（去掉 live 标记）；万一没有 live 消息就补一条。 */
    public static void finishLive(Context c, long convId, String text) {
        synchronized (IO_LOCK) {
            try {
                String raw = readConvsRaw(c);
                if (raw == null || raw.isEmpty()) return;
                JSONArray a = new JSONArray(raw);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject conv = a.optJSONObject(i);
                    if (conv == null || conv.optLong("id") != convId) continue;
                    JSONArray ms = conv.optJSONArray("msgs");
                    if (ms == null) { ms = new JSONArray(); conv.put("msgs", ms); }
                    String val = (text == null || text.isEmpty()) ? "(空回复)" : text;
                    for (int j = ms.length() - 1; j >= 0; j--) {
                        JSONObject m = ms.optJSONObject(j);
                        if (m == null || !m.optBoolean("live", false)) continue;
                        m.put("content", val);
                        m.remove("live");
                        writeConvsRaw(c, a);
                        return;
                    }
                    JSONObject m = new JSONObject();
                    m.put("role", "assistant");
                    m.put("content", val);
                    m.put("t", System.currentTimeMillis());
                    ms.put(m);
                    writeConvsRaw(c, a);
                    return;
                }
            } catch (Throwable ignore) { }
        }
    }

    /** 读取某会话当前的 live 文本（Activity 重建后补渲染、saveConvs 合并时用）。 */
    public static String liveText(Context c, long convId) {
        synchronized (IO_LOCK) {
            try {
                String raw = readConvsRaw(c);
                if (raw == null || raw.isEmpty()) return "";
                JSONArray a = new JSONArray(raw);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject conv = a.optJSONObject(i);
                    if (conv == null || conv.optLong("id") != convId) continue;
                    JSONArray ms = conv.optJSONArray("msgs");
                    if (ms == null) return "";
                    for (int j = ms.length() - 1; j >= 0; j--) {
                        JSONObject m = ms.optJSONObject(j);
                        if (m != null && m.optBoolean("live", false))
                            return m.optString("content", "");
                    }
                    return "";
                }
            } catch (Throwable ignore) { }
            return "";
        }
    }
}