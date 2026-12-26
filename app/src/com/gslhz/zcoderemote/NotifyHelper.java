package com.gslhz.zcoderemote;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

/**
 * 系统通知：三个事件渠道 + 一个保活常驻渠道；稳定 ID 让同一任务的审批通知
 * 可以在电脑端处理后自动撤回。通知的开关与撤回公式参考 zcode-mobile-app
 * 与 zremote（均 MIT）。
 */
final class NotifyHelper implements EventParser.Listener {
    static final String CHANNEL_APPROVALS = "zc_approvals";
    static final String CHANNEL_FAILURES = "zc_failures";
    static final String CHANNEL_COMPLETED = "zc_completed";
    static final String CHANNEL_STATUS = "zc_status";

    static final int PERMISSION_REQUEST_CODE = 1;

    private static final int BASE_NOTIFICATION_ID = 1000;

    private final Context context;
    private final NotificationManager manager;
    private int deviceKeyHash;
    private boolean appForeground;

    NotifyHelper(Context context) {
        this.context = context.getApplicationContext();
        this.manager = (NotificationManager) this.context.getSystemService(Context.NOTIFICATION_SERVICE);
        createChannels(this.context);
    }

    /** 幂等：渠道已存在时更新设置不会抛错。 */
    static void createChannels(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        manager.createNotificationChannel(new NotificationChannel(CHANNEL_APPROVALS,
                context.getString(R.string.notify_channel_approvals), NotificationManager.IMPORTANCE_HIGH));
        manager.createNotificationChannel(new NotificationChannel(CHANNEL_FAILURES,
                context.getString(R.string.notify_channel_failures), NotificationManager.IMPORTANCE_HIGH));
        manager.createNotificationChannel(new NotificationChannel(CHANNEL_COMPLETED,
                context.getString(R.string.notify_channel_completed), NotificationManager.IMPORTANCE_DEFAULT));
        manager.createNotificationChannel(new NotificationChannel(CHANNEL_STATUS,
                context.getString(R.string.notify_channel_status), NotificationManager.IMPORTANCE_LOW));
    }

    /** 换电脑时更新，避免不同电脑的同名任务互相覆盖通知。 */
    void setDeviceKey(String deviceKey) {
        this.deviceKeyHash = deviceKey == null ? 0 : deviceKey.hashCode();
    }

    /** 前台时抑制所有事件通知——用户正在应用里，弹通知反而打扰。 */
    void setAppForeground(boolean foreground) {
        this.appForeground = foreground;
    }

    @Override
    public void onEvent(EventParser.Event event) {
        AppPreferences prefs = AppPreferences.get(context);
        if (event.type == EventParser.Type.RESOLVED) {
            // 撤回不受开关限制：开关关掉期间电脑端处理完的旧审批通知也要清掉
            cancelPending(event.taskId);
            return;
        }
        if (!prefs.notificationsEnabled()) {
            return;
        }
        switch (event.type) {
            case PERMISSION_REQUEST:
            case ELICITATION_REQUEST:
                if (!prefs.notifyApproval()) {
                    return;
                }
                break;
            case COMPLETED:
                if (!prefs.notifyCompleted()) {
                    return;
                }
                break;
            case ERROR:
                if (!prefs.notifyFailed()) {
                    return;
                }
                break;
            default:
                return;
        }
        if (appForeground || !hasPermission(context)) {
            return;
        }
        post(event);
    }

    private void post(EventParser.Event event) {
        if (manager == null) {
            return;
        }
        String taskName = event.title.isEmpty() ? context.getString(R.string.notify_title_generic) : event.title;
        int id = stableId(event.type.name(), event.taskId);
        String channel;
        String title;
        switch (event.type) {
            case PERMISSION_REQUEST:
                channel = CHANNEL_APPROVALS;
                title = context.getString(R.string.notify_title_permission, taskName);
                break;
            case ELICITATION_REQUEST:
                channel = CHANNEL_APPROVALS;
                title = context.getString(R.string.notify_title_elicitation, taskName);
                break;
            case COMPLETED:
                channel = CHANNEL_COMPLETED;
                title = context.getString(R.string.notify_title_completed, taskName);
                break;
            case ERROR:
                channel = CHANNEL_FAILURES;
                title = context.getString(R.string.notify_title_error, taskName);
                break;
            default:
                return;
        }
        Intent open = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(context, id, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notification = new Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build();
        try {
            manager.notify(id, notification);
        } catch (RuntimeException e) {
            // 个别 ROM 对渠道/权限的怪异行为：通知失败不影响主流程
        }
    }

    /** 电脑端处理完待办后撤回该任务的审批/提问通知（稳定 ID 的意义所在）。 */
    private void cancelPending(String taskId) {
        if (manager == null || taskId == null || taskId.isEmpty()) {
            return;
        }
        manager.cancel(stableId(EventParser.Type.PERMISSION_REQUEST.name(), taskId));
        manager.cancel(stableId(EventParser.Type.ELICITATION_REQUEST.name(), taskId));
    }

    /** 设备 ^ 类型 ^ 任务，同一任务的审批通知始终落在同一个 ID 上。
     *  结果限定在 1000 以上的区间，避免撞上保活服务的固定通知 ID（100）。 */
    private int stableId(String type, String taskId) {
        int taskHash = taskId == null ? 0 : taskId.hashCode();
        return 1000 + ((deviceKeyHash ^ type.hashCode() ^ taskHash) & 0x7FFFFF);
    }

    static boolean hasPermission(Context context) {
        if (Build.VERSION.SDK_INT < 33) {
            return true;
        }
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 首次需要时请求一次通知权限（API 33+）；拒绝过就不再纠缠，去设置页开。 */
    static void ensurePermission(Activity activity) {
        if (Build.VERSION.SDK_INT < 33 || hasPermission(activity)) {
            return;
        }
        AppPreferences prefs = AppPreferences.get(activity);
        if (prefs.notificationPermissionAsked()) {
            return;
        }
        prefs.setNotificationPermissionAsked();
        activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, PERMISSION_REQUEST_CODE);
    }
}
