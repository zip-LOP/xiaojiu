package com.jiujiu.assistant;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * 多地址自动选路（代替死 IP）。
 *
 * 背景：手机可能在多个网段（家庭局域网、虚拟专网等）之间切换，
 * 写死任何一个 IP 都会在其中一条线路下失联。这里维护一个有序地址列表：
 *  - 每次发消息前 resolve()：依次用 1.5 秒 TCP connect 探测，谁先通用谁；
 *  - 选中的地址缓存 60 秒，期间直接复用（避免每条消息都探测）；
 *  - 请求失败时调 invalidate()，下次 resolve() 重新探测，自动降级到下一地址；
 *  - 全部探测失败时返回第一个地址，让真实请求给出具体错误信息。
 *
 * 地址来源（优先级从高到低）：
 *  1. SharedPreferences "hermesHosts"：用户配置的多行地址（一行一个，# 开头为注释）；
 *  2. SharedPreferences "hermesHost"：旧版单地址（兼容）；
 *  3. 内置默认：自部署版为空数组，由用户在设置里填自己的服务器。
 */
public final class HermesEndpoint {
    private static final long CACHE_MS = 60_000L;
    private static final long PROBE_TIMEOUT_MS = 1_500L;

    // 自部署版：不预置任何服务器地址，由用户在设置里填自己的服务器。
    private static final String[] DEFAULTS = {};

    // volatile：resolve/invalidate 可能来自不同线程（发消息线程 vs 引擎失败回调），
    // 与 synchronized 配合保证可见性。
    private static volatile String cachedHost;
    private static volatile long cachedAt;

    private HermesEndpoint() {}

    /** 取用户配置的地址列表（多行解析；空列表时回退默认）。 */
    public static List<String> candidates(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("jiu", Context.MODE_PRIVATE);
        List<String> out = new ArrayList<>();
        String multi = sp.getString("hermesHosts", "").trim();
        if (!multi.isEmpty()) {
            for (String line : multi.split("\\r?\\n")) {
                String raw = line.trim();
                if (raw.isEmpty() || raw.startsWith("#")) continue;
                String s = norm(raw);
                if (!out.contains(s)) out.add(s);
            }
        }
        if (out.isEmpty() && sp.contains("hermesHost")) {
            String single = norm(sp.getString("hermesHost", ""));
            if (!single.isEmpty()) out.add(single);
        }
        if (out.isEmpty()) {
            for (String d : DEFAULTS) out.add(d);
        }
        return out;
    }

    /** 规范化：补协议头、去尾部斜杠——用户少打 http:// 也能正常探测和请求。 */
    private static String norm(String s) {
        s = s.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (!s.isEmpty() && !s.contains("://")) s = "http://" + s;
        return s;
    }

    /** 解析出本次该用的地址：缓存命中直接返回，否则探测选路。 */
    public static synchronized String resolve(Context ctx) {
        List<String> list = candidates(ctx);
        long now = System.currentTimeMillis();
        if (cachedHost != null && list.contains(cachedHost)
                && now - cachedAt < CACHE_MS) {
            return cachedHost;
        }
        String picked = null;
        for (String h : list) {
            if (probe(h)) { picked = h; break; }
        }
        if (picked == null) picked = list.isEmpty() ? "" : list.get(0); // 全不通/未配置：让真实报错说话
        cachedHost = picked;
        cachedAt = now;
        return picked;
    }

    /** 请求失败后调用：作废缓存，下次 resolve() 重新探测（自动换下一条线路）。 */
    public static synchronized void invalidate() {
        cachedHost = null;
        cachedAt = 0;
    }

    /** 轻量 TCP 探测：只连不读，1.5 秒超时。 */
    private static boolean probe(String hostPort) {
        try {
            URL u = new URL(hostPort);
            String host = u.getHost();
            int port = u.getPort();
            if (port <= 0) port = u.getProtocol().equalsIgnoreCase("https") ? 443 : 80;
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(host, port), (int) PROBE_TIMEOUT_MS);
                return true;
            } finally {
                try { s.close(); } catch (Throwable ignore) {}
            }
        } catch (Throwable ignore) {
            return false;
        }
    }
}