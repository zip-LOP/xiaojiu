package com.jiujiu.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * 前台常驻服务。
 *
 * 为什么需要：应用退到后台后进程会被系统挂起缓存，国产 ROM（华为/荣耀等）
 * 还会冻结甚至杀掉进程，正在流式接收的回复（ChatThread）就会停住。
 * 进入前台服务状态后进程保持前台优先级；配合 manifest 里
 * stopWithTask="false"，从最近任务划掉应用也仍在后台接收。
 * 通知栏有常驻通知（低优先级、无声），点按回到应用，可点"停止"关闭。
 */
public class KeepAliveService extends Service {
    static final int NOTIF_ID = 1;
    static final String CH_ID = "jiujiu_keep";

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) {
            NotificationManager nm =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
            stopSelf();
            return START_NOT_STICKY;
        }
        goForeground();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 国产 ROM（荣耀/华为等）在用户划掉最近任务后还会补杀一轮。
        // 这里主动重启前台服务把自己拉回前台优先级，配合 START_STICKY
        // 让系统在杀掉后也能重建服务；在途流式回复的数据已在磁盘
        // （shared_state.json），进程若真被杀，重开后从磁盘恢复显示。
        try {
            Intent si = new Intent(this, KeepAliveService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(si);
            else startService(si);
        } catch (Throwable ignore) { }
        super.onTaskRemoved(rootIntent);
    }

    void ensureChannel() {
        if (android.os.Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (nm.getNotificationChannel(CH_ID) != null) return;
        NotificationChannel c = new NotificationChannel(CH_ID, "后台运行",
                NotificationManager.IMPORTANCE_LOW);
        c.setDescription("让小九在后台也能继续接收回复");
        nm.createNotificationChannel(c);
    }

    /**
     * API 26 以下没有通知频道 API，只能走旧的 Builder(Context) 构造器；
     * 它在 SDK 里已标记过时，但 minSdk=21 必须保留这条分支，故隔离抑制警告。
     */
    @SuppressWarnings("deprecation")
    Notification.Builder legacyBuilder() {
        return new Notification.Builder(this);
    }

    void goForeground() {
        ensureChannel();
        int pflags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (android.os.Build.VERSION.SDK_INT >= 23) pflags |= PendingIntent.FLAG_IMMUTABLE;
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open, pflags);
        Notification.Builder b = android.os.Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH_ID)
                : legacyBuilder();
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            Intent stopIt = new Intent(this, KeepAliveService.class);
            stopIt.setAction("stop");
            PendingIntent stopPi = PendingIntent.getService(this, 1, stopIt, pflags);
            // 用 Icon 构造器（API 23+ 的正式替代；旧的 int-icon 构造器已标记过时）
            b.addAction(new Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(
                            this, android.R.drawable.ic_dialog_email),
                    "停止", stopPi).build());
        }
        Notification n = b
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("小九")
                .setContentText("后台运行中，可继续接收回复")
                .setOngoing(true)
                .setContentIntent(openPi)
                .build();
        startForeground(NOTIF_ID, n);
    }
}
