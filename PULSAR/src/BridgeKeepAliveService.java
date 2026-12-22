package dev.pulsar.vr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Lightweight Foreground Service that keeps PULSAR's 6DoF bridge thread alive
 * when the user switches to PULSAR-Home or casts apps like Bilibili/Douyin.
 */
public final class BridgeKeepAliveService extends Service {
    private static final String CH_ID = "pulsar_6dof_bridge";

    static void start(Context ctx) {
        Intent it = new Intent(ctx.getApplicationContext(), BridgeKeepAliveService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.getApplicationContext().startForegroundService(it);
        else ctx.getApplicationContext().startService(it);
    }

    static void stop(Context ctx) {
        try {
            ctx.getApplicationContext().stopService(new Intent(ctx.getApplicationContext(), BridgeKeepAliveService.class));
        } catch (RuntimeException e) { android.util.Log.e("Pulsar","停止联动服务失败",e); }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CH_ID, "PULSAR 6DoF 联动服务", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CH_ID)
            : new Notification.Builder(this);
        Notification n = nb.setContentTitle("PULSAR 6DoF 追踪运行中")
            .setContentText("正在向 PULSAR-Home 推送头显与双手柄 6DoF 位姿")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(2001, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(2001, n);
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
