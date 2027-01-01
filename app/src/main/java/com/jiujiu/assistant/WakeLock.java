package com.jiujiu.assistant;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.PowerManager;

/** PARTIAL_WAKE_LOCK helper: keeps CPU alive while backgrounded so
 *  in-flight ChatThread streaming is not frozen by the OS.
 *
 * 防泄漏设计（针对 Android 14+ 与国产 ROM 的实测问题）：
 *  - setReferenceCounted(false) + refs 引用计数：嵌套 acquire/release 安全；
 *  - 180 秒硬超时：acquire(180000L)，即使某条异常路径漏了 release，
 *    锁也会在 180 秒后自动释放，不会像旧版 60 小时那样整夜耗电；
 *  - release() 在 refs 归零时立刻释放并清空引用。
 */
public final class WakeLock {
    private static PowerManager.WakeLock wl;
    private static android.net.wifi.WifiManager.WifiLock wifi;
    private static int refs;
    private static final long HARD_TIMEOUT_MS = 180 * 1000L; // 180s 兜底（正常回复几十秒，靠 finally 释放）

    @SuppressLint("InvalidWakeLockTag")
    public static synchronized void acquire(Context ctx) {
        refs++;
        if (refs > 1 && wl != null && wl.isHeld()) return;
        PowerManager pm = (PowerManager) ctx.getApplicationContext()
                .getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        if (wl != null) { try { wl.release(); } catch (Throwable ignore) { } }
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jiujiu:wakelock");
        wl.setReferenceCounted(false);
        wl.acquire(HARD_TIMEOUT_MS); // 180s 自动释放兜底，防漏放
        // 光有 CPU 锁不够：荣耀/华为在后台会把 Wi-Fi 打进省电模式，socket 直接被 abort
        // （表现就是"退后台几秒后网络错误"）。加一把高性能 Wi-Fi 锁把链路按住。
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                if (wifi != null) { try { wifi.release(); } catch (Throwable ignore) { } }
                wifi = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                        "jiujiu:wifi");
                wifi.setReferenceCounted(false);
                wifi.acquire();
            }
        } catch (Throwable ignore) { }
    }

    public static synchronized void release(Context ctx) {
        if (refs > 0) refs--;
        if (refs > 0) return;
        if (wl != null) { try { wl.release(); } catch (Throwable ignore) { } wl = null; }
        if (wifi != null) { try { wifi.release(); } catch (Throwable ignore) { } wifi = null; }
    }
}
