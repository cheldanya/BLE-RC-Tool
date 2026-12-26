package dev.cheldanya.blekeepalive;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * Receives the non-wakeup elapsed-realtime deadline.
 * ELAPSED_REALTIME alarms are delivered after Android wakes; they never wake the TV.
 */
public final class IntervalAlarmReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        Log.i("SonyBleKeepAlive", "Non-wakeup 30-minute GATT deadline delivered.");
        Intent service = new Intent(context, KeepAliveService.class);
        service.setAction(KeepAliveService.ACTION_INTERVAL_DUE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(service);
        } else {
            context.startService(service);
        }
    }
}
