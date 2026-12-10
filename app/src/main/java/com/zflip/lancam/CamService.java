package com.zflip.lancam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

/**
 * 前台服务（常驻）：
 * - 让应用始终作为前台服务运行，从而获得「后台启动 Activity」的豁免——锁屏/后台时能把自己拉回前台，
 *   否则相机会被系统以「Camera disabled by policy」禁用，导致停止推流并锁屏后无法再次开启。
 * - 推流时使用 camera 类型前台服务（Android 14 后台访问摄像头要求）。
 * - 推流期间持有 Partial WakeLock，防止锁屏后 CPU 休眠导致推流中断；停止推流时释放以省电。
 */
public class CamService extends Service {
    private static final String TAG = "CamService";
    private static final String CHANNEL_ID = "lancam_stream";
    private static final String CHANNEL_UNLOCK = "lancam_unlock";
    private static final int NOTIF_ID = 1;
    private static final int UNLOCK_NOTIF_ID = 2;

    private static volatile PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean cameraType = intent != null && intent.getBooleanExtra("camera", false);
        Notification n = buildNotification(cameraType);
        try {
            if (cameraType && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            // 锁屏/后台等不满足相机前台服务资格时，退化为普通前台服务
            Log.w(TAG, "camera FGS rejected, fallback plain: " + e.getMessage());
            try {
                startForeground(NOTIF_ID, n);
            } catch (Exception e2) {
                Log.e(TAG, "startForeground fail", e2);
            }
        }
        return START_STICKY;
    }

    /** 推流期间持有 Partial WakeLock，防止 CPU 休眠中断推流。 */
    public static void acquireWakeLock(Context c) {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) c.getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LanCam:stream");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Exception e) {
            Log.e(TAG, "acquireWakeLock", e);
        }
    }

    /** 停止推流时释放 WakeLock，省电。 */
    public static void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception e) {
            Log.e(TAG, "releaseWakeLock", e);
        }
    }

    /**
     * 发送「远程解锁」全屏通知：Android 14 后台启动 Activity 会被 BAL 拦截（即使有前台服务），
     * 全屏 Intent 通知是少数获得启动豁免的途径，用于把 MainActivity 拉回前台以便解除锁屏。
     */
    public static void sendUnlockFullScreen(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !nm.canUseFullScreenIntent()) {
                Log.w(TAG, "full screen intent not allowed");
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_UNLOCK, "远程解锁", NotificationManager.IMPORTANCE_HIGH);
                nm.createNotificationChannel(ch);
            }
            Intent full = new Intent(c, MainActivity.class);
            full.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(c, 100, full,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ? new Notification.Builder(c, CHANNEL_UNLOCK)
                    : new Notification.Builder(c);
            // 不设置标题/文字：全屏 Intent 打开的就是 MainActivity 本身，无需额外的文字提示
            b.setSmallIcon(android.R.drawable.ic_menu_view)
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setFullScreenIntent(pi, true)
                    .setAutoCancel(true)
                    .setTimeoutAfter(3000);
            nm.notify(UNLOCK_NOTIF_ID, b.build());
        } catch (Exception e) {
            Log.e(TAG, "sendUnlockFullScreen", e);
        }
    }

    /** 取消解锁全屏通知（解锁完成后调用，避免通知残留）。 */
    public static void cancelUnlockNotification(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(UNLOCK_NOTIF_ID);
                Log.d(TAG, "cancelUnlockNotification: cancelled id=" + UNLOCK_NOTIF_ID);
            }
        } catch (Exception e) {
            Log.e(TAG, "cancelUnlockNotification", e);
        }
    }

    @Override
    public void onDestroy() {
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "摄像头推流", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("局域网摄像头运行中");
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(boolean streaming) {
        Intent launch = new Intent(this, MainActivity.class);
        launch.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle(streaming ? "局域网摄像头正在推流" : "局域网摄像头运行中")
                .setContentText(streaming ? "锁屏/后台仍可继续查看，点击返回应用" : "等待推流，可随时通过网页端远程控制")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentIntent(pi)
                .setOngoing(true);
        return b.build();
    }
}
