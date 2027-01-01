package com.jiujiu.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 手机端离线推理：把 assets/model.gguf 拷到私有目录，再用打包进 lib/arm64-v8a 的
 * llama-server 起一个 OpenAI 兼容的本地服务（127.0.0.1:8090）。
 */
public class LocalEngine {

    public static final int PORT = 8090;
    public static final String MODEL_FILE = "model.gguf";

    /**
     * 当前选中的模型文件（2026-12-28 模型商店）：
     *  - "default" 或空 = model.gguf（老版本/手动放置）；
     *  - 其他 key = model-<key>.gguf（ModelStore 下载的）。
     * 由 MainActivity 在切换模型时写入 SharedPreferences "jiu" 的 "localModel"。
     */
    public static String selectedKey(Context ctx) {
        try {
            return ctx.getSharedPreferences("jiu", Context.MODE_PRIVATE)
                    .getString("localModel", "default");
        } catch (Throwable e) { return "default"; }
    }

    public static File modelFile(Context ctx) {
        String key = selectedKey(ctx);
        String name = "default".equals(key) ? MODEL_FILE : "model-" + key + ".gguf";
        File f = new File(ctx.getFilesDir(), name);
        if (f.exists() && f.length() > 20_000_000) return f;
        // 兜底：选中模型不存在时回退 model.gguf
        File def = new File(ctx.getFilesDir(), MODEL_FILE);
        if (def.exists() && def.length() > 20_000_000) return def;
        return null;
    }

    private static volatile boolean ready = false;
    private static volatile boolean starting = false;
    private static volatile String lastError = "";
    private static Process proc;

    public static boolean isReady() { return ready; }
    public static boolean isStarting() { return starting; }
    public static void clearError() { lastError = ""; }

    /** 改上下文档位后重启引擎（杀进程后重新 spawn）。 */
    public static void restart(final Context ctx, final Runnable onReady) {
        new Thread(new Runnable() {
            public void run() {
                ready = false;
                starting = true;
                try { if (proc != null) proc.destroy(); } catch (Throwable ignore) { }
                proc = null;
                try { Thread.sleep(1500); } catch (Throwable ignore) { }
                starting = false;
                boot(ctx, onReady);
            }
        }).start();
    }

    public static String lastError() { return lastError; }
    public static String baseUrl() { return "http://127.0.0.1:" + PORT + "/v1"; }

    public static void boot(final Context ctx, final Runnable onReady) {
        if (ready || starting) {
            if (ready && onReady != null) onReady.run();
            return;
        }
        starting = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    if (healthy()) { ready = true; starting = false; if (onReady != null) onReady.run(); return; }
                    File model = ensureModel(ctx);
                    if (model == null) { lastError = "模型解压失败"; starting = false; return; }
                    if (!spawn(ctx, model)) { starting = false; return; }
                    int waited = 0;
                    while (waited < 180000) {
                        Thread.sleep(600);
                        waited += 600;
                        if (healthy()) {
                            ready = true;
                            starting = false;
                            if (onReady != null) onReady.run();
                            return;
                        }
                        if (proc != null) {
                            try {
                                int code = proc.exitValue();
                                lastError = "引擎退出(" + code + ")";
                                starting = false;
                                return;
                            } catch (IllegalThreadStateException alive) { /* 还活着 */ }
                        }
                    }
                    lastError = "引擎启动超时";
                    starting = false;
                } catch (Throwable e) {
                    lastError = "启动失败：" + e;
                    starting = false;
                }
            }
        }, "jiujiu-local-engine");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 模型文件查找（2026-12-28 模型商店版）：
     *  1. 选中模型（localModel key 对应的 model-<key>.gguf 或 model.gguf）——见 modelFile()；
     *  2. 外部共享目录 Android/data/com.jiujiu.assistant/files/model.gguf ——
     *     自部署版收件人把自己下载的 GGUF 重命名放这里（USB/文件管理器可达）；
     *  3. assets/model.gguf —— 完整版内置模型（自部署版没有 assets）。
     */
    private static File ensureModel(Context ctx) {
        // 1) 选中模型 / 默认模型（私有目录）
        File picked = modelFile(ctx);
        if (picked != null) return picked;
        // 2) 外部共享目录：自部署版收件人自己放的模型
        File ext = ctx.getExternalFilesDir(null);
        if (ext != null) {
            File f = new File(ext, MODEL_FILE);
            if (f.exists() && f.length() > 20_000_000) return f;
        }
        // 3) assets 内置模型（完整版）
        long want = -1;
        try {
            AssetFileDescriptor fd = ctx.getAssets().openFd(MODEL_FILE);
            want = fd.getLength();
            fd.close();
        } catch (Exception e) { /* 无内置模型（自部署版）或压缩存储拿不到长度 */ }
        if (want <= 0) {
            lastError = "未找到模型文件：在「模型商店」里下载一个，或把 GGUF 重命名为 "
                    + "model.gguf 放进 Android/data/com.jiujiu.assistant/files/，"
                    + "或在设置里切「我的电脑」线路填自己的模型服务器地址";
            return null;
        }
        // 完整版：从 assets 拷到 filesDir。先拷 .part 再改名：
        // 中途被杀不会留下"半截但超过 20MB"的假模型（大小门槛拦不住半截文件）。
        File dst = new File(ctx.getFilesDir(), MODEL_FILE);
        File tmp = new File(ctx.getFilesDir(), MODEL_FILE + ".part");
        try {
            InputStream is = ctx.getAssets().open(MODEL_FILE);
            try {
                OutputStream os = new FileOutputStream(tmp);
                try {
                    byte[] buf = new byte[1 << 20];
                    int n;
                    while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                    os.flush();
                } finally { os.close(); }
            } finally { is.close(); }
            if (dst.exists() && !dst.delete()) throw new Exception("旧模型文件删不掉");
            if (!tmp.renameTo(dst)) {
                // 同目录改名理论上不会失败；兜底走拷贝
                InputStream is2 = new java.io.FileInputStream(tmp);
                try {
                    OutputStream os2 = new FileOutputStream(dst);
                    try {
                        byte[] buf2 = new byte[1 << 20];
                        int n2;
                        while ((n2 = is2.read(buf2)) > 0) os2.write(buf2, 0, n2);
                        os2.flush();
                    } finally { os2.close(); }
                } finally { is2.close(); }
                tmp.delete();
            }
            return dst;
        } catch (Throwable e) {
            try { tmp.delete(); } catch (Throwable ignore) { }
            lastError = "拷模型失败：" + e;
            return null;
        }
    }

    private static boolean spawn(Context ctx, File model) {
        try {
            File exe = new File(ctx.getApplicationInfo().nativeLibraryDir, "libllamaserver.so");
            if (!exe.exists()) { lastError = "找不到 libllamaserver.so"; return false; }
            if (!exe.canExecute()) exe.setExecutable(true);

            int cores = Runtime.getRuntime().availableProcessors();
            int threads = Math.max(2, Math.min(6, cores - 1));

            // 上下文档位：默认 32K，可在设置里切 4K/16K/32K/64K/128K（模型原生支持 131072）
            int nctx = 32768;
            try {
                nctx = ctx.getSharedPreferences("jiu", Context.MODE_PRIVATE).getInt("ctxLocal", 32768);
            } catch (Throwable ignore) { }
            if (nctx < 4096) nctx = 4096;
            if (nctx > 131072) nctx = 131072;

            ProcessBuilder pb = new ProcessBuilder(
                    exe.getAbsolutePath(),
                    "--model", model.getAbsolutePath(),
                    "--host", "127.0.0.1",
                    "--port", String.valueOf(PORT),
                    "--ctx-size", String.valueOf(nctx),
                    "--threads", String.valueOf(threads),
                    "--n-gpu-layers", "0",
                    "--no-warmup",
                    "--no-webui",
                    "--jinja",
                    "--log-colors", "off");
            pb.directory(ctx.getFilesDir());
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(new File(ctx.getFilesDir(), "llama.log")));
            pb.environment().put("LD_LIBRARY_PATH", ctx.getApplicationInfo().nativeLibraryDir);
            pb.environment().put("HOME", ctx.getFilesDir().getAbsolutePath());
            proc = pb.start();
            return true;
        } catch (Throwable e) {
            lastError = "起进程失败：" + e;
            return false;
        }
    }

    private static boolean healthy() {
        HttpURLConnection c = null;
        try {
            URL u = new URL("http://127.0.0.1:" + PORT + "/health");
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(3000);
            // 200 即健康。旧版还读 body 判 "ok"，但 `|| s.length()>0` 让任何非空响应都算通过，
            // 前半句形同虚设——llama-server 的 /health 返回 200 就够了。
            return c.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    public static boolean enabled(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("jiu", Context.MODE_PRIVATE);
        return sp.getBoolean("local", true);
    }
}
