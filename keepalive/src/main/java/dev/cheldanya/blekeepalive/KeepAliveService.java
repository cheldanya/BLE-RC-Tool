package dev.cheldanya.blekeepalive;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;

public final class KeepAliveService extends Service {
    private static final String TAG = "SonyBleKeepAlive";
    private static final String CHANNEL_ID = "sony_ble_keepalive";
    private static final int NOTIFICATION_ID = 18019;

    // Previously confirmed paired Sony remote. No BLE scan is performed.
    private static final String REMOTE_MAC = "08:34:35:EB:AA:65";
    private static final UUID BATTERY_SERVICE =
            UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID BATTERY_LEVEL =
            UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");

    private static final long POLL_INTERVAL_MS = 30L * 60L * 1000L;
    private static final long RETRY_DELAY_MS = 2L * 60L * 1000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic batteryCharacteristic;
    private boolean readInFlight = false;
    private final Runnable readTimeoutTask = () -> {
        if (readInFlight) {
            readInFlight = false;
            log("READ 0x2A19 timeout (30 s); закрываю зависший GATT-клиент и использую ограниченную процедуру восстановления.");
            retryOnce("Battery Level read timeout");
        }
    };
    private boolean connectionInProgress = false;
    private int reconnectAttempts = 0;
    private final Runnable phaseTimeoutTask = () -> {
        if (gatt != null && batteryCharacteristic == null) {
            retryOnce("GATT connection/service discovery timeout (30 s)");
        }
    };
    private boolean receiverRegistered = false;

    private final Runnable pollTask = this::readBattery;
    private final Runnable retryTask = this::connectToRemote;

    private final BroadcastReceiver adapterStateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) return;
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (state == BluetoothAdapter.STATE_ON && gatt == null && !connectionInProgress) {
                log("Bluetooth снова включён; одна попытка подключения через штатный Android API.");
                handler.postDelayed(retryTask, 1500L);
            } else if (state == BluetoothAdapter.STATE_TURNING_OFF ||
                    state == BluetoothAdapter.STATE_OFF) {
                handler.removeCallbacks(pollTask);
                batteryCharacteristic = null;
                closeGattClientOnly();
                log("Bluetooth выключается/выключен; GATT-клиент закрыт без raw HCI-команд.");
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(adapterStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(adapterStateReceiver, filter);
        }
        receiverRegistered = true;
        log("Сервис запущен. Режим: без сканирования, только GATT READ 0x2A19 каждые 30 минут.");
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Notification notification = buildNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (SecurityException e) {
            log("Не удалось запустить connectedDevice foreground service: " + e);
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        if (gatt == null && !connectionInProgress) connectToRemote();
        return START_STICKY;
    }

    private void connectToRemote() {
        if (gatt != null || connectionInProgress) return;

        try {
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("Bluetooth пока недоступен/выключен; ожидаю системное событие STATE_ON.");
                return;
            }

            BluetoothDevice remote = adapter.getRemoteDevice(REMOTE_MAC);
            connectionInProgress = true;
            log("Одна попытка LE-подключения к сопряжённому пульту " + REMOTE_MAC +
                    ". BLE scan и повторные циклы подключения отключены.");
            gatt = remote.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) {
                connectionInProgress = false;
                retryOnce("connectGatt вернул null");
            } else {
                handler.removeCallbacks(phaseTimeoutTask);
                handler.postDelayed(phaseTimeoutTask, 30_000L);
            }
        } catch (SecurityException e) {
            connectionInProgress = false;
            log("BLUETOOTH_CONNECT не выдан: " + e);
            stopSelf();
        } catch (IllegalArgumentException e) {
            connectionInProgress = false;
            log("Некорректный адрес сопряжённого устройства: " + e);
            stopSelf();
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt source, int status, int newState) {
            handler.post(() -> {
                if (source != gatt) return;
                connectionInProgress = false;
                handler.removeCallbacks(phaseTimeoutTask);

                if (status == BluetoothGatt.GATT_SUCCESS &&
                        newState == BluetoothProfile.STATE_CONNECTED) {
                    log("GATT подключён. Запрашиваю список сервисов; HID-службу не читаю.");
                    handler.postDelayed(phaseTimeoutTask, 20_000L);
                    boolean started;
                    try {
                        started = source.discoverServices();
                    } catch (SecurityException e) {
                        log("discoverServices запрещён: " + e);
                        retryOnce("ошибка доступа discoverServices");
                        return;
                    }
                    if (!started) retryOnce("discoverServices не запустился");
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    retryOnce("GATT отключён, status=" + status);
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt source, int status) {
            handler.post(() -> {
                if (source != gatt) return;
                handler.removeCallbacks(phaseTimeoutTask);
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    retryOnce("ошибка обнаружения GATT-сервисов, status=" + status);
                    return;
                }

                BluetoothGattService service = source.getService(BATTERY_SERVICE);
                batteryCharacteristic = service == null ? null :
                        service.getCharacteristic(BATTERY_LEVEL);

                if (batteryCharacteristic == null ||
                        (batteryCharacteristic.getProperties() &
                                BluetoothGattCharacteristic.PROPERTY_READ) == 0) {
                    retryOnce("Battery Service/READ 0x2A19 не найден");
                    return;
                }

                log("Battery Service 0x180F и READ 0x2A19 найдены. Первое чтение.");
                readBattery();
            });
        }

        @Override public void onCharacteristicRead(BluetoothGatt source,
                BluetoothGattCharacteristic characteristic, int status) {
            byte[] value = characteristic == null ? null : characteristic.getValue();
            handleBatteryRead(source, characteristic, value, status);
        }

        @Override public void onCharacteristicRead(BluetoothGatt source,
                BluetoothGattCharacteristic characteristic, byte[] value, int status) {
            handleBatteryRead(source, characteristic, value, status);
        }
    };

    private void handleBatteryRead(BluetoothGatt source,
            BluetoothGattCharacteristic characteristic, byte[] value, int status) {
        byte[] copy = value == null ? null : value.clone();
        handler.post(() -> {
            if (source != gatt || characteristic == null ||
                    !BATTERY_LEVEL.equals(characteristic.getUuid())) return;

            readInFlight = false;
            handler.removeCallbacks(readTimeoutTask);
            if (status == BluetoothGatt.GATT_SUCCESS && copy != null && copy.length > 0) {
                int level = copy[0] & 0xFF;
                if (level <= 100) {
                    log("READ 0x2A19 успешно: " + level + "% (hex=" +
                            String.format(Locale.US, "%02X", level) + ").");
                } else {
                    log("READ 0x2A19 вернул нестандартное значение: " + level + ".");
                }
            } else {
                log("READ 0x2A19 завершился ошибкой, GATT status=" + status + ".");
            }
            scheduleNextRead();
        });
    }

    private void readBattery() {
        if (gatt == null || batteryCharacteristic == null || readInFlight) return;
        try {
            readInFlight = gatt.readCharacteristic(batteryCharacteristic);
            if (readInFlight) {
                handler.removeCallbacks(readTimeoutTask);
                handler.postDelayed(readTimeoutTask, 30_000L);
                log("Отправлен один штатный GATT READ 0x2A19.");
            } else {
                log("Android не принял READ 0x2A19; повторю только по расписанию.");
                scheduleNextRead();
            }
        } catch (SecurityException e) {
            readInFlight = false;
            log("READ запрещён системой: " + e);
            scheduleNextRead();
        }
    }

    private void scheduleNextRead() {
        handler.removeCallbacks(pollTask);
        if (gatt != null && batteryCharacteristic != null) {
            handler.postDelayed(pollTask, POLL_INTERVAL_MS);
        }
    }

    private void retryOnce(String reason) {
        log(reason + ".");
        handler.removeCallbacks(phaseTimeoutTask);
        handler.removeCallbacks(readTimeoutTask);
        handler.removeCallbacks(pollTask);
        batteryCharacteristic = null;
        readInFlight = false;
        closeGattClientOnly();

        if (reconnectAttempts == 0) {
            reconnectAttempts = 1;
            log("Допускаю ровно одну повторную попытку через 2 минуты; бесконечного reconnect-цикла нет.");
            handler.removeCallbacks(retryTask);
            handler.postDelayed(retryTask, RETRY_DELAY_MS);
        } else {
            log("Повторная попытка исчерпана. Останавливаю сервис, Bluetooth/HID не трогаю.");
            stopSelf();
        }
    }

    private void closeGattClientOnly() {
        handler.removeCallbacks(phaseTimeoutTask);
        handler.removeCallbacks(readTimeoutTask);
        readInFlight = false;
        BluetoothGatt old = gatt;
        gatt = null;
        connectionInProgress = false;
        if (old != null) {
            try {
                // Intentionally do not call disconnect(); Android owns the shared BLE link.
                old.close();
            } catch (Exception e) {
                log("Ошибка закрытия только GATT-клиента: " + e);
            }
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Bluetooth connection monitor",
                    NotificationManager.IMPORTANCE_MIN);
            channel.setDescription("Тихий системный индикатор фонового BLE-подключения.");
            channel.setShowBadge(false);
            channel.setSound(null, null);
            channel.enableVibration(false);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            return new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setContentTitle("Bluetooth remote monitor")
                    .setContentText("GATT READ 0x2A19 · интервал 30 минут")
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build();
        }
        return new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Bluetooth remote monitor")
                .setContentText("GATT READ 0x2A19 · интервал 5 минут")
                .setOngoing(true)
                .build();
    }

    private void log(String message) {
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date());
        String line = stamp + "  " + message;
        Log.i(TAG, line);
        try {
            File file = new File(getFilesDir(), "keepalive.log");
            try (FileOutputStream stream = new FileOutputStream(file, true)) {
                stream.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "File log failed", e);
        }
    }

    @Override public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (receiverRegistered) {
            try { unregisterReceiver(adapterStateReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        batteryCharacteristic = null;
        closeGattClientOnly();
        stopForeground(STOP_FOREGROUND_REMOVE);
        log("Сервис остановлен.");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
