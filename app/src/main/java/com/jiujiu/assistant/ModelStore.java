package com.jiujiu.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 模型商店（2026-12-28 第三档）：应用内模型管理。
 *
 * 功能：
 *  - 预置仓库列表（ModelScope 直链，国内可达，支持 Range 断点续传）；
 *  - 下载队列：同时只下一条，可暂停/恢复/取消，进度回调；
 *  - 下载完自动重命名成 model-<key>.gguf 放进 filesDir，LocalEngine 直接能用；
 *  - 已下载模型列表：显示大小、校验 SHA256（ModelScope 的 X-Linked-Etag 就是 SHA256）；
 *  - 删除模型、显示总占用空间；
 *  - 断点续传：进度以 .part 文件为准，进程被杀后重启可从中断处继续。
 *
 * 与 LocalEngine 的约定：filesDir 下 model.gguf / model-<key>.gguf 都是可用模型，
 * LocalEngine.ensureModel 会按"当前选中模型"找文件（见 MainActivity.selectedModel）。
 */
public final class ModelStore {

    /** 预置仓库：key 用于文件名，name 显示，size 是字节数（0=未知，下载时从服务器取）。 */
    public static class Repo {
        public final String key, name, url;
        public final long size;
        public Repo(String key, String name, String url, long size) {
            this.key = key; this.name = name; this.url = url; this.size = size;
        }
    }

    /** 预置仓库列表（按体积从小到大，方便用户先试小的）。 */
    public static final Repo[] REPOS = {
        new Repo("qwen2.5-1.5b", "Qwen2.5-1.5B（1.1GB · 轻量）",
                "https://modelscope.cn/models/qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/master/qwen2.5-1.5b-instruct-q4_k_m.gguf",
                1_117_000_000L),
        new Repo("qwen3-1.7b", "Qwen3-1.7B（约1.2GB · 中文强）",
                "https://modelscope.cn/models/unsloth/Qwen3-1.7B-GGUF/resolve/master/Qwen3-1.7B-Q4_K_M.gguf",
                1_200_000_000L),
        new Repo("qwen2.5-3b", "Qwen2.5-3B（2.1GB）",
                "https://modelscope.cn/models/qwen/Qwen2.5-3B-Instruct-GGUF/resolve/master/qwen2.5-3b-instruct-q4_k_m.gguf",
                2_105_000_000L),
        new Repo("qwen3-4b", "Qwen3-4B（2.5GB · 推荐）",
                "https://modelscope.cn/models/Qwen/Qwen3-4B-GGUF/resolve/master/Qwen3-4B-Q4_K_M.gguf",
                2_497_000_000L),
        // 拒绝版（abliterated，去拒答）——hf-mirror 直链，国内可达
        new Repo("qwen3-4b-abliterated", "Qwen3-4B 拒绝版（2.5GB · mlabonne）",
                "https://hf-mirror.com/bartowski/mlabonne_Qwen3-4B-abliterated-GGUF/resolve/main/mlabonne_Qwen3-4B-abliterated-Q4_K_M.gguf",
                2_497_280_544L),
        new Repo("qwen3-4b-abliterated-ties", "Qwen3-4B 拒绝版 TIES（2.5GB · 融合版）",
                "https://hf-mirror.com/mradermacher/Qwen3-4B-abliterated-TIES-i1-GGUF/resolve/main/Qwen3-4B-abliterated-TIES.i1-Q4_K_M.gguf",
                2_497_281_536L),
    };

    public static Repo findByKey(String key) {
        for (Repo r : REPOS) if (r.key.equals(key)) return r;
        return null;
    }

    // ---------- 下载任务 ----------

    /** 一条下载任务的状态。 */
    public static class Task {
        public final Repo repo;
        public final File dest;          // 最终文件 filesDir/model-<key>.gguf
        public final File part;          // 断点文件 filesDir/model-<key>.gguf.part
        public long downloaded;          // 已下载字节（含断点）
        public long total;               // 总字节（0=未知）
        public volatile boolean paused;  // 用户暂停
        public volatile boolean cancelled;
        public volatile boolean done;
        /** downloadOnce 因暂停中途返回（≠下载完成）：loop 用它区分两种"正常返回"。 */
        public volatile boolean pausedExit;
        public volatile String error;
        public Thread thread;
        Task(Repo repo, Context ctx) {
            this.repo = repo;
            this.dest = new File(ctx.getFilesDir(), "model-" + repo.key + ".gguf");
            this.part = new File(ctx.getFilesDir(), "model-" + repo.key + ".gguf.part");
            this.downloaded = part.exists() ? part.length() : 0;
        }
    }

    // ---------- 单例状态 ----------

    private static ModelStore instance;
    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 当前下载任务（同一时刻只下一条）。 */
    private Task task;
    /** 上一次已结束的任务（已完成/失败），UI 显示状态用。 */
    private Task last;
    private final List<Runnable> listeners = new ArrayList<>();

    public static synchronized ModelStore get(Context c) {
        if (instance == null) instance = new ModelStore(c.getApplicationContext());
        return instance;
    }

    private ModelStore(Context c) { ctx = c; }

    public void addListener(Runnable r) { synchronized (listeners) { listeners.add(r); } }
    public void removeListener(Runnable r) { synchronized (listeners) { listeners.remove(r); } }
    private void notifyAll_() {
        synchronized (listeners) {
            for (Runnable r : new ArrayList<>(listeners)) { try { r.run(); } catch (Throwable ignore) {} }
        }
    }

    public Task current() { return task; }
    /** 最近一次任务：正在跑/刚跑完的优先，其次才是归档的 last。
     *  （v1.5 bug：先归档后开新任务时 lastTask 永远返回旧的已完成任务，进度显示错乱。） */
    public Task lastTask() { return task != null ? task : last; }
    public boolean downloading() {
        Task t = task;
        return t != null && !t.done && !t.paused && t.error == null;
    }

    // ---------- 下载控制 ----------

    /** 开始下载（若已有任务在跑则排队替换：先取消旧的再下新的）。 */
    public void download(final Repo repo) {
        // cancelCurrent 内部会把旧任务（含已完成的）归档为 last，供 UI 显示状态
        cancelCurrent();
        final Task t = new Task(repo, ctx);
        task = t;
        t.thread = new Thread(new Runnable() {
            public void run() { loop(t); }
        }, "model-dl-" + repo.key);
        t.thread.setDaemon(true);
        t.thread.start();
        notifyAll_();
    }

    public void pauseCurrent() {
        if (task != null && !task.done) { task.paused = true; notifyAll_(); }
    }

    public void resumeCurrent() {
        if (task == null || task.done || !task.paused) return;
        task.paused = false;
        // 暂停期间下载线程一直保活（在 loop 顶部忙等），翻旗标即原地续传——
        // 旧版这里无条件再开一个线程，和忙等中的旧线程同时写同一个 .part，会互相踩。
        // 只有线程确实不在了（极端情况）才重启一个。
        Thread th = task.thread;
        if (th == null || !th.isAlive()) {
            final Task t = task;
            th = new Thread(new Runnable() {
                public void run() { loop(t); }
            }, "model-dl-resume");
            th.setDaemon(true);
            task.thread = th;
            th.start();
        }
        notifyAll_();
    }

    public void cancelCurrent() {
        Task t = task;
        if (t == null) return;
        t.cancelled = true;
        if (t.thread != null) { try { t.thread.interrupt(); } catch (Throwable ignore) {} }
        if (t.done) last = t;   // 已完成的任务归档，UI 还能显示"下载完成"
        task = null;
        notifyAll_();
    }

    /** 点击"下载"的统一入口：正在下同一个模型 → 忽略；已完成 → 不重复下；否则开始。 */
    public void downloadIfNotRunning(final Repo repo) {
        if (task != null && !task.done && !task.cancelled && task.repo.key.equals(repo.key))
            return;                                  // 同一个模型正在下载：忽略，别把进度清零
        if (task != null && task.done && task.repo.key.equals(repo.key))
            return;                                  // 已经下载完成：不重复下（想重下去设置里删了再下）
        download(repo);
    }

    /** 删除已下载的模型文件。 */
    public boolean deleteModel(String key) {
        File f = new File(ctx.getFilesDir(), "model-" + key + ".gguf");
        File p = new File(ctx.getFilesDir(), "model-" + key + ".gguf.part");
        boolean ok = false;
        if (f.exists()) ok = f.delete();
        if (p.exists()) p.delete();
        notifyAll_();
        return ok;
    }

    // ---------- 下载循环 ----------

    private void loop(Task t) {
        int attempts = 0;
        try {
            while (!t.cancelled && !t.done) {
                if (t.paused) { sleep(300); continue; }   // 暂停：线程保活等待，恢复时翻旗标即可
                try {
                    downloadOnce(t);
                    if (t.pausedExit) continue;           // 暂停退出≠完成：回顶部等待，done 保持 false
                    break; // 成功完成
                } catch (Exception e) {
                    if (t.cancelled) break;
                    if (t.paused) continue;
                    attempts++;
                    if (attempts >= 5) {          // 连续 5 次失败：停止，保留断点
                        t.error = "下载失败：已重试 5 次（" + e.getMessage() + "），可稍后重新下载续传";
                        break;
                    }
                    t.error = "下载失败，第 " + (attempts + 1) + "/5 次重试…";
                    sleep(2000);
                    t.error = null;
                    notifyAll_();
                }
            }
        } catch (Throwable e) {
            t.error = "下载异常：" + e;
        } finally {
            t.done = true;
            notifyAll_();
        }
    }

    private void downloadOnce(Task t) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(t.repo.url).openConnection();
        con.setConnectTimeout(15000);
        con.setReadTimeout(30000);
        con.setRequestProperty("User-Agent", "jiujiu/1.1");
        if (t.downloaded > 0) con.setRequestProperty("Range", "bytes=" + t.downloaded + "-");
        int code = con.getResponseCode();
        if (code == 416) {
            // Range 超出范围：文件已完整（或服务器不支持 Range），重新下
            t.downloaded = 0;
            con.disconnect();
            con = (HttpURLConnection) new URL(t.repo.url).openConnection();
            con.setConnectTimeout(15000);
            con.setReadTimeout(30000);
            code = con.getResponseCode();
        }
        if (code != 200 && code != 206) {
            t.error = "HTTP " + code;
            con.disconnect();
            throw new Exception("HTTP " + code);
        }
        // 服务器无视 Range 返回了完整文件（200 而非 206）：从头写。
        // 否则在旧内容后面追加，文件比实际长一截，大小校验永远不过、反复重下。
        if (code == 200 && t.downloaded > 0) t.downloaded = 0;
        // 总大小：优先 Content-Length（206 时是剩余部分，要加上已下载）
        long cl = con.getContentLengthLong();
        t.total = (code == 206 ? t.downloaded + Math.max(cl, 0) : Math.max(cl, 0));
        if (t.total <= 0) t.total = t.repo.size; // 兜底用预置大小显示进度

        // 记下服务器给的 SHA256（ModelScope 的 X-Linked-Etag）
        String etag = con.getHeaderField("X-Linked-Etag");
        if (etag != null && etag.matches("[0-9a-f]{64}")) {
            try {
                SharedPreferences sp = ctx.getSharedPreferences("jiu", Context.MODE_PRIVATE);
                sp.edit().putString("sha256-" + t.repo.key, etag).apply();
            } catch (Throwable ignore) {}
        }

        RandomAccessFile raf = new RandomAccessFile(t.part, "rw");
        try {
            // .part 与记录进度不一致（进程被杀在写一半）时以进度为准截断，避免残留脏尾巴
            if (raf.length() != t.downloaded) raf.setLength(t.downloaded);
            raf.seek(t.downloaded);
            InputStream in = con.getInputStream();
            try {
                byte[] buf = new byte[1 << 20];
                long lastNotify = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (t.cancelled) return;
                    if (t.paused) {
                        // 暂停：已写入的字节都在磁盘上（.part 文件就是进度真相），
                        // 标记后返回；loop 回顶部忙等，resumeCurrent 翻旗标即原地续传
                        t.pausedExit = true;
                        return;
                    }
                    raf.write(buf, 0, n);
                    t.downloaded += n;
                    long now = System.currentTimeMillis();
                    if (now - lastNotify > 500) { lastNotify = now; notifyAll_(); }
                }
            } finally {
                try { in.close(); } catch (Throwable ignore) {}
            }
        } finally {
            try { raf.close(); } catch (Throwable ignore) {}
            con.disconnect();
        }

        // 完整性校验：大小对得上才改名
        if (t.total > 0 && t.downloaded != t.total) {
            throw new Exception("大小不符：" + t.downloaded + "/" + t.total);
        }
        // 改名成正式文件
        boolean ok = t.part.renameTo(t.dest);
        if (!ok) {
            // 跨分区兜底：拷贝
            copyFile(t.part, t.dest);
            t.part.delete();
        }
        notifyAll_();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignore) {}
    }

    private static void copyFile(File src, File dst) throws Exception {
        InputStream in = new java.io.FileInputStream(src);
        try {
            java.io.OutputStream out = new java.io.FileOutputStream(dst);
            try {
                byte[] buf = new byte[1 << 20];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            } finally { out.close(); }
        } finally { in.close(); }
    }

    // ---------- 查询 ----------

    /** 已下载的模型（filesDir 下所有 model*.gguf），返回 [key, 文件名, 字节数] 列表。 */
    public static List<Object[]> installed(Context c) {
        List<Object[]> out = new ArrayList<>();
        File dir = c.getFilesDir();
        File[] fs = dir.listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            String n = f.getName();
            if (!n.endsWith(".gguf")) continue;
            String key;
            if (n.equals("model.gguf")) key = "default";
            else if (n.startsWith("model-") && n.endsWith(".gguf"))
                key = n.substring(6, n.length() - 5);
            else continue;
            out.add(new Object[] { key, n, f.length() });
        }
        return out;
    }

    /** 所有模型文件总占用（字节）。 */
    public static long totalBytes(Context c) {
        long sum = 0;
        File dir = c.getFilesDir();
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        for (File f : fs) if (f.getName().endsWith(".gguf")) sum += f.length();
        return sum;
    }

    /** 某模型的 SHA256（下载时从服务器记下的；没有则空串）。 */
    public static String sha256Of(Context c, String key) {
        try {
            return c.getSharedPreferences("jiu", Context.MODE_PRIVATE)
                    .getString("sha256-" + key, "");
        } catch (Throwable e) { return ""; }
    }

    /** 计算文件实际 SHA256（校验用；大文件会慢，放后台线程调）。 */
    public static String fileSha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            InputStream in = new java.io.FileInputStream(f);
            try {
                byte[] buf = new byte[1 << 20];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            } finally {
                try { in.close(); } catch (Throwable ignore) {}
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable e) { return ""; }
    }

    /** 人类可读大小。 */
    public static String humanSize(long bytes) {
        if (bytes >= 1_073_741_824L)
            return String.format(java.util.Locale.CHINA, "%.1fGB", bytes / 1_073_741_824.0);
        if (bytes >= 1_048_576L)
            return String.format(java.util.Locale.CHINA, "%.0fMB", bytes / 1_048_576.0);
        return bytes + "B";
    }
}