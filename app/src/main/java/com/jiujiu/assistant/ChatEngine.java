package com.jiujiu.assistant;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 流式接收引擎（2026-12-26 结构收口：把接收逻辑从 MainActivity 内部类搬到进程级）。
 *
 * 旧实现的问题（用户看到的"先有半截、然后全没了"）：
 *  - ChatThread 是 MainActivity 的内部类，隐式强引用 Activity。Activity 被销毁/重建后，
 *    线程仍往旧实例的 convs 里写，旧实例的 saveConvs() 用过期的全量快照覆盖存储，
 *    新实例刚存进去的内容就被抹掉；
 *  - 所有 UI 回调 post 到旧 Activity 的 Handler，新界面收不到增量，屏幕上只剩半截；
 *  - 占位消息的索引 idx 是旧会话数组的下标，重建后下标错位，定稿写到别处。
 *
 * 现在：连接、累积、落盘都在这里，只持有 ApplicationContext；
 * 增量落盘走 JjApp.writeLive()（磁盘读-改-写 + 进程级锁），按 convId 定位那条 live 消息，
 * 不再依赖任何 Activity 实例的下标；Activity 只通过 Sink 订阅展示，重建后重新订阅即可。
 */
final class ChatEngine {
    /** UI 订阅者。用 WeakReference 持有：Activity 死了自然断开，不会泄漏。 */
    interface Sink {
        void onDelta(String snap);
        void onDone(String text);
        void onError(String msg);
    }

    /** 当前在途的流（同一时刻只允许一条，与旧的 busy 语义一致）。 */
    private static ChatEngine current;

    private final Context ctx;
    private final long convId;
    private final String host, model, key;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile WeakReference<Sink> sink;
    private volatile String latest = "";
    private volatile boolean finished;
    /** 4xx 这类"重试也没用"的错误置位，loop 见到就停止重连。 */
    private volatile boolean noRetry;
    private long lastPersist;

    private ChatEngine(Context ctx, long convId, String host, String model, String key) {
        this.ctx = ctx;
        this.convId = convId;
        this.host = host == null ? "" : host;
        this.model = model == null ? "" : model;
        this.key = key == null ? "" : key;
    }

    // ---------- 对外 ----------

    static ChatEngine current() { return current; }

    static boolean running() {
        ChatEngine e = current;
        return e != null && !e.finished;
    }

    static boolean running(long convId) {
        ChatEngine e = current;
        return e != null && !e.finished && e.convId == convId;
    }

    /** 当前已累积的文本（Activity 重建后用它把半截内容补渲染出来）。 */
    static String text(long convId) {
        ChatEngine e = current;
        return (e != null && e.convId == convId) ? e.latest : "";
    }

    void setSink(Sink s) { sink = s == null ? null : new WeakReference<Sink>(s); }

    /** 立刻把已收到的内容落盘（退后台/锁屏/onPause 调用，进程随时可能被杀）。 */
    void persistNow() {
        if (latest != null && latest.length() > 0) {
            try { JjApp.writeLive(ctx, convId, latest); } catch (Throwable ignore) { }
        }
    }

    /**
     * 启动一条流。sysPrompt / messages 由 Activity 在发送瞬间构建好（要用到 sp、知识库、联网配置），
     * 传进来之后引擎不再读 Activity 的任何状态。
     */
    static ChatEngine start(Context ctx, long convId, String host, String model, String key,
                            String sysPrompt, JSONArray messages, Sink s) {
        ChatEngine e = new ChatEngine(ctx.getApplicationContext(), convId, host, model, key);
        e.sink = (s == null) ? null : new WeakReference<Sink>(s);
        current = e;
        JjApp app = JjApp.get(ctx);
        if (app != null) { app.streaming = true; app.streamConvId = String.valueOf(convId); }
        e.run(sysPrompt, messages);
        return e;
    }

    // ---------- 内部 ----------

    private void run(final String sysPrompt, final JSONArray messages) {
        Thread t = new Thread(new Runnable() {
            public void run() { loop(sysPrompt, messages); }
        }, "chat-stream");
        t.setDaemon(true);
        t.start();
    }

    private void loop(String sysPrompt, JSONArray messages) {
        boolean ok = false;
        try {
            try { WakeLock.acquire(ctx); } catch (Throwable ignore) { }
            // 断流自愈：国产 ROM 在后台会把 socket 掐掉（Software caused connection abort）、
            // 网关重启也会半路断。收到一半就断时自动重连一次，把完整的回答补回来。
            for (int attempt = 0; attempt < 2 && !ok && !noRetry; attempt++) {
                try {
                    ok = streamOnce(sysPrompt, messages);
                } catch (Exception e) {
                    if (attempt == 0) {
                        // 第一次断：作废选路缓存（下次可能换线路），清掉半截文本后立刻重来
                        HermesEndpoint.invalidate();
                        latest = "";
                        emitDelta("");
                        try { Thread.sleep(600); } catch (InterruptedException ignore) { }
                    } else {
                        HermesEndpoint.invalidate();
                        throw e;
                    }
                }
            }
        } catch (final Exception e) {
            // 失败即作废选路缓存：下次发消息重新探测，自动换下一条线路
            HermesEndpoint.invalidate();
            fail("网络错误：" + e.getMessage());
        } finally {
            try { WakeLock.release(ctx); } catch (Throwable ignore) { }
            JjApp app = JjApp.get(ctx);
            if (app != null) { app.streaming = false; app.streamConvId = null; }
        }
    }

    /** 跑一次完整的流式请求；正常收尾返回 true，中途断流抛异常交给外层重试。 */
    private boolean streamOnce(String sysPrompt, JSONArray messages) throws Exception {
        StringBuilder full = new StringBuilder();
        BufferedReader br = null;
        HttpURLConnection con = null;
        try {
            JSONArray req = new JSONArray();
            JSONObject sysm = new JSONObject();
            sysm.put("role", "system");
            sysm.put("content", sysPrompt == null ? "" : sysPrompt);
            req.put(sysm);
            for (int i = 0; i < messages.length(); i++) {
                JSONObject m = messages.optJSONObject(i);
                if (m != null) req.put(m);
            }

            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("messages", req);
            body.put("stream", true);
            body.put("temperature", 0.7);

            String url = host.trim();
            if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
            url = url + "/chat/completions";

            con = (HttpURLConnection) new URL(url).openConnection();
            con.setRequestMethod("POST");
            con.setConnectTimeout(8000);
            // hermes 线路一轮可能带工具跑几分钟，读超时放宽
            con.setReadTimeout(host.contains(":8642") ? 300000 : 60000);
            con.setDoOutput(true);
            con.setRequestProperty("Authorization", "Bea" + "rer " + key);
            con.setRequestProperty("Accept", "text/event-stream");
            con.setRequestProperty("Content-Type", "application/json");
            OutputStream os = con.getOutputStream();
            os.write(body.toString().getBytes("UTF-8"));
            os.close();

            int code = con.getResponseCode();
            if (code < 200 || code >= 300) {
                // 非 2xx 也作废选路缓存，下次换线路重试
                HermesEndpoint.invalidate();
                InputStream es = con.getErrorStream();
                String errBody = es == null ? "" : readAll(es);
                String msg = "请求失败 " + code + (errBody.isEmpty() ? "" : "：" + cap(errBody, 120));
                if (code == 429 || code >= 500) {
                    // 限流/服务端错误：重试有意义，抛给外层断流自愈重连
                    throw new java.io.IOException(msg);
                }
                // 4xx（鉴权/参数/路径错）：重连也不会好，定稿一次就停，避免重复弹错
                noRetry = true;
                fail(msg);
                return false;
            }

            br = new BufferedReader(new InputStreamReader(con.getInputStream(), "UTF-8"));
            String line;
            boolean sawEnd = false;
            while ((line = br.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.equals("[DONE]")) { sawEnd = true; break; }
                try {
                    JSONObject j = new JSONObject(data);
                    JSONArray ch = j.optJSONArray("choices");
                    if (ch == null || ch.length() == 0) continue;
                    JSONObject first = ch.getJSONObject(0);
                    Object fr = first.opt("finish_reason");
                    if (fr instanceof String && ((String) fr).length() > 0) sawEnd = true;
                    JSONObject d = first.optJSONObject("delta");
                    if (d == null) continue;
                    Object cv = d.opt("content");
                    String piece = (cv instanceof String) ? (String) cv : "";
                    if (piece.isEmpty()) continue;
                    full.append(piece);
                    String snap = cleanMd(full.toString());
                    latest = snap;
                    long nowL = System.currentTimeMillis();
                    if (nowL - lastPersist > 600) {
                        lastPersist = nowL;
                        // 关键：落盘走"磁盘读-改-写"，不依赖内存里哪个 Activity 的 convs
                        JjApp.writeLive(ctx, convId, snap);
                    }
                    emitDelta(snap);
                } catch (Exception ignore) { }
            }
            // 读到这里却没看到 [DONE]/finish_reason，说明是半路被断（EOF 伪装成正常结束），
            // 不能把半截当成品，抛出去让外层重连。
            if (!sawEnd) throw new java.io.IOException("连接中断（未收到结束标记）");

            String text = full.length() == 0 ? "(空回复)" : cleanMd(full.toString());
            latest = text;
            JjApp.finishLive(ctx, convId, text);
            finished = true;
            emitDone(text);
            return true;
        } finally {
            try { if (br != null) br.close(); } catch (Throwable ignore) { }
            // 连接必须显式归还连接池，否则长会话下 socket 越积越多
            if (con != null) try { con.disconnect(); } catch (Throwable ignore) { }
        }
    }

    /** 收尾失败路径：定稿成错误文本，保证 live 占位不会永远挂在那里。 */
    private void fail(String msg) {
        latest = msg;
        try { JjApp.finishLive(ctx, convId, msg); } catch (Throwable ignore) { }
        finished = true;
        emitError(msg);
    }

    private Sink target() {
        WeakReference<Sink> r = sink;
        return r == null ? null : r.get();
    }

    private void emitDelta(final String s) {
        main.post(new Runnable() {
            public void run() {
                Sink k = target();
                if (k != null) k.onDelta(s);
            }
        });
    }

    private void emitDone(final String s) {
        main.post(new Runnable() {
            public void run() {
                Sink k = target();
                if (k != null) k.onDone(s);
            }
        });
    }

    private void emitError(final String s) {
        main.post(new Runnable() {
            public void run() {
                Sink k = target();
                if (k != null) k.onError(s);
            }
        });
    }

    static String readAll(InputStream in) {
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = br.readLine()) != null) sb.append(l);
            br.close();
            return sb.toString();
        } catch (Exception e) { return ""; }
    }

    static String cap(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    /** 把模型输出里的 Markdown/LaTeX 标记转成可读纯文本，避免显示成乱码。 */
    static String cleanMd(String s) {
        if (s == null || s.isEmpty()) return s;
        String r = s;
        // 块级 LaTeX 环境：\begin{array}...\end{array} 等，去掉环境标记保留内容
        r = r.replaceAll("\\\\begin\\{[a-zA-Z*]+\\}", "")
             .replaceAll("\\\\end\\{[a-zA-Z*]+\\}", "");
        // \frac{a}{b} -> (a)/(b)（处理一层嵌套即可，覆盖绝大多数题目场景）
        r = r.replaceAll("\\\\frac\\{([^{}]*)\\}\\{([^{}]*)\\}", "($1)/($2)");
        // 常见 \命令 -> 符号或去掉反斜杠
        r = r.replaceAll("\\\\times", "×").replaceAll("\\\\div", "÷")
             .replaceAll("\\\\cdot", "·").replaceAll("\\\\pm", "±")
             .replaceAll("\\\\leq", "≤").replaceAll("\\\\geq", "≥")
             .replaceAll("\\\\neq", "≠").replaceAll("\\\\approx", "≈")
             .replaceAll("\\\\infty", "∞").replaceAll("\\\\pi", "π")
             .replaceAll("\\\\sqrt", "√").replaceAll("\\\\sum", "Σ")
             .replaceAll("\\\\int", "∫");
        // 其余 \xxx 命令去掉反斜杠只留名字
        r = r.replaceAll("\\\\([a-zA-Z]+)", "$1");
        // $...$ 与 $$...$$ 公式标记去掉美元符号，保留内容
        r = r.replaceAll("\\$\\$", "").replaceAll("\\$", "");
        // **加粗** 和 *斜体*：去掉星号保留文字
        r = r.replaceAll("\\*\\*([^*]+)\\*\\*", "$1")
             .replaceAll("(?m)^\\s*\\*\\s*", "")
             .replaceAll("\\*([^*]+)\\*", "$1");
        // `代码` 去掉反引号
        r = r.replaceAll("`([^`]+)`", "$1");
        // 去掉残留的行首 # 标题标记
        r = r.replaceAll("(?m)^#{1,6}\\s*", "");
        return r;
    }
}
