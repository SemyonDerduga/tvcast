package net.tvcast.receiver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** Keeps the receiver listening while the screen activity is closed, so the Mac can connect any time. */
public class ListenService extends Service {
    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("listen", "Трансляция", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, "listen")
                .setContentTitle("Трансляция")
                .setContentText("Готов принимать трансляцию")
                .setSmallIcon(android.R.drawable.ic_menu_slideshow)
                .build();
        startForeground(1, n);
        Receiver.get(this).start();
        RemoteServer.get().start(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) { return START_STICKY; }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
