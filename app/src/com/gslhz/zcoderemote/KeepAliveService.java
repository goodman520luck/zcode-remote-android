package com.gslhz.zcoderemote;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/**
 * 后台保活前台服务（specialUse）。
 *
 * 职责只有一个：让主进程和 WebView 在后台不被系统立刻回收，页面里的
 * WebSocket 才能持续收到审批/完成事件并推通知。它不做任何协议逻辑；
 * 关闭保活后行为与 v1.0 一致（页面暂停、后台不收事件）。
 *
 * 结构参考 zremote 的 KeepAliveService.kt 与 zemote 的 ZemoteNotificationService.kt（均 MIT）：
 * specialUse 而非 dataSync（后者在 Android 14+ 有每 24h 累计 6h 的硬限，撑不过夜）、
 * 息屏才持有唤醒锁（亮屏时系统本身不睡，白持有反而费电）。
 */
public final class KeepAliveService extends Service {
    private static final int NOTIFICATION_ID = 100;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private boolean promoted;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                holdWakeLock();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                releaseWakeLock();
            }
        }
    };

    /** 幂等启动；重复调用只是多走一次 onStartCommand，无副作用。 */
    static void start(Context context) {
        AppPreferences prefs = AppPreferences.get(context);
        if (!prefs.keepAliveEnabled()) {
            return;
        }
        Intent intent = new Intent(context, KeepAliveService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, KeepAliveService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotifyHelper.createChannels(this);
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenReceiver, filter);
        promote();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            // 进程被杀后系统重启服务且没有新意图：连接多半已不在，别留一条假的"运行中"
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!promoted) {
            promote();
        }
        return START_STICKY;
    }

    private void promote() {
        try {
            startForegroundNow();
            promoted = true;
        } catch (RuntimeException e) {
            // 停止/启动竞态等偶发失败：2 秒后重试一次，再失败就放弃
            handler.postDelayed(() -> {
                if (promoted) {
                    return; // 重试前 onStartCommand 已经成功过一次
                }
                try {
                    startForegroundNow();
                    promoted = true;
                } catch (RuntimeException ignored) {
                    stopSelf();
                }
            }, 2000);
        }
    }

    private void startForegroundNow() {
        Notification notification = new Notification.Builder(this, NotifyHelper.CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.keepalive_notification_title))
                .setContentText(getString(R.string.keepalive_notification_text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, MainActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void holdWakeLock() {
        if (wakeLock != null) {
            return;
        }
        PowerManager powerManager = getSystemService(PowerManager.class);
        if (powerManager == null) {
            return;
        }
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zcoderemote:keepalive");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
    }

    private void releaseWakeLock() {
        if (wakeLock != null) {
            wakeLock.release();
            wakeLock = null;
        }
    }

    @Override
    public void onDestroy() {
        unregisterReceiver(screenReceiver);
        releaseWakeLock();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
