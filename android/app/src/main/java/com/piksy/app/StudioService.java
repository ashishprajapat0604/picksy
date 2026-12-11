package com.piksy.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.Manifest;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import java.util.concurrent.TimeUnit;

/** Keeps the process alive, with a cancellable notification, while Studio renders. */
public final class StudioService extends Service {
    private static final String CANCEL = "com.piksy.STUDIO_CANCEL";
    private static final String CHANNEL = "studio-processing";
    private static final int NOTIFICATION = 11;
    public static volatile boolean active;
    private static StudioService owner;
    private volatile boolean expectedStop;
    private PowerManager.WakeLock wakeLock;

    public static synchronized void setBusy(Context context, boolean busy, String message) {
        if (busy) {
            ProcessingGate.reserveStudio();
            try {
                context.startForegroundService(new Intent(context, StudioService.class).putExtra("message", message == null ? "Processing video on this phone" : message));
                active = true;
            } catch (RuntimeException error) {
                ProcessingGate.releaseStudio();
                active = false;
                throw error;
            }
        } else {
            ProcessingGate.releaseStudio();
            active = false;
            if (owner != null) {
                owner.expectedStop = true;
            }
            context.stopService(new Intent(context, StudioService.class));
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        synchronized (StudioService.class) {
            owner = this;
        }
        ((NotificationManager) getSystemService(NotificationManager.class)).createNotificationChannel(new NotificationChannel(CHANNEL, "Studio video processing", NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && CANCEL.equals(intent.getAction())) {
            StudioRuntime.cancelJobs();
            return START_NOT_STICKY;
        }
        synchronized (StudioService.class) {
            if (!ProcessingGate.studioBusy()) {
                this.expectedStop = true;
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            this.expectedStop = false;
            String message = intent == null ? "Processing video on this phone" : intent.getStringExtra("message");
            int type = Build.VERSION.SDK_INT >= 35 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                    | ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            try {
                startForeground(NOTIFICATION, notification(message), type);
                if (this.wakeLock == null) {
                    this.wakeLock = ((PowerManager) getSystemService(PowerManager.class)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Piksy:Studio");
                    this.wakeLock.setReferenceCounted(false);
                    this.wakeLock.acquire(TimeUnit.HOURS.toMillis(6L));
                }
            } catch (RuntimeException e) {
                StudioRuntime.cancelJobs();
                stopSelf();
            }
            return START_NOT_STICKY;
        }
    }

    private Notification notification(String message) {
        PendingIntent open = PendingIntent.getActivity(this, NOTIFICATION, new Intent(this, StudioActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent cancel = PendingIntent.getService(this, 12, new Intent(this, StudioService.class).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_upload).setContentTitle("Piksy Studio").setContentText(message).setContentIntent(open).setOngoing(true).addAction(new Notification.Action.Builder((Icon) null, "Cancel", cancel).build()).build();
    }

    public void update(String message) {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            ((NotificationManager) getSystemService(NotificationManager.class)).notify(NOTIFICATION, notification(message));
        }
    }

    // Android 15+ ends long foreground work; stop cleanly instead of being killed.
    @Override public void onTimeout(int startId, int fgsType) {
        StudioRuntime.cancelJobs();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        synchronized (StudioService.class) {
            if (owner == this) {
                owner = null;
            }
        }
        if (!this.expectedStop && ProcessingGate.studioBusy()) {
            StudioRuntime.cancelJobs();
        }
        if (this.wakeLock != null && this.wakeLock.isHeld()) {
            this.wakeLock.release();
        }
        this.wakeLock = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
