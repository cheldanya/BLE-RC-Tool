package dev.cheldanya.blekeepalive;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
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
import android.hardware.input.InputManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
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
    private static final String RECOVERY_CHANNEL_ID = "sony_ble_recovery";
    private static final int NOTIFICATION_ID = 18019;

    private static final String ACTION_SHOW_RECOVERY =
            "dev.cheldanya.blekeepalive.SHOW_RECOVERY";
    private static final String ACTION_RETRY =
            "dev.cheldanya.blekeepalive.RETRY";

    // Previously confirmed paired Sony remote. No BLE scan is performed.
    private static final String REMOTE_MAC = "08:34:35:EB:AA:65";
    private static final int REMOTE_VENDOR_ID = 0x054c;
    private static final int REMOTE_PRODUCT_ID = 0x0c99;
    private static final long HID_DISCONNECT_GRACE_MS = 2500L;
    private static final UUID BATTERY_SERVICE =
            UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID BATTERY_LEVEL =
            UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");

    private static final long POLL_INTERVAL_MS = 30L * 60L * 1000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic batteryCharacteristic;
    private WindowManager windowManager;
    private InputManager inputManager;
    private View recoveryOverlay;
    private boolean inputListenerRegistered = false;
    private boolean recoveryVisible = false;
    private String pendingHidCheckReason = "startup";

    private final Runnable hidStateCheckTask = () -> {
        boolean connected = isRemoteInputConnected();
        if (connected) {
            if (recoveryVisible) {
                log("HID-пульт появился в Android InputManager; закрываю экран восстановления.");
            } else {
                log("HID-пульт подключён (VID:PID 054c:0c99).");
            }
            recoveryRequired = false;
            hideRecoveryOverlay();
            updateNotification(false);
        } else {
            recoveryRequired = true;
            showRecoveryOverlay("Пульт не подключён как HID-устройство (" +
                    pendingHidCheckReason + ").");
        }
    };

    private final InputManager.InputDeviceListener inputDeviceListener =
            new InputManager.InputDeviceListener() {
                @Override public void onInputDeviceAdded(int deviceId) {
                    scheduleHidStateCheck("InputManager: device added", 700L);
                }

                @Override public void onInputDeviceRemoved(int deviceId) {
                    scheduleHidStateCheck("InputManager: device removed", HID_DISCONNECT_GRACE_MS);
                }

                @Override public void onInputDeviceChanged(int deviceId) {
                    scheduleHidStateCheck("InputManager: device changed", 700L);
                }
            };
    private boolean recoveryRequired = false;
    private boolean readInFlight = false;
    private boolean connectionInProgress = false;
    private boolean gattAttempted = false;
    private boolean receiverRegistered = false;

    private final Runnable readTimeoutTask = () -> {
        if (readInFlight) {
            readInFlight = false;
            log("READ 0x2A19 timeout (30 s); закрываю GATT-клиент без автоматического переподключения.");
            finishGattSession("Battery Level read timeout");
        }
    };
    private final Runnable phaseTimeoutTask = () -> {
        if (gatt != null && batteryCharacteristic == null) {
            finishGattSession("GATT connection/service discovery timeout");
        }
    };
    private final Runnable pollTask = this::readBattery;
    private final Runnable initialConnectTask = this::connectToRemote;

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();

            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_ON) {
                    scheduleHidStateCheck("Bluetooth STATE_ON", 1000L);
                }
                if (state == BluetoothAdapter.STATE_ON && gatt == null &&
                        !connectionInProgress && !gattAttempted) {
                    log("Bluetooth включён; выполняю единственную начальную GATT-попытку.");
                    handler.removeCallbacks(initialConnectTask);
                    handler.postDelayed(initialConnectTask, 1500L);
                } else if (state == BluetoothAdapter.STATE_TURNING_OFF ||
                        state == BluetoothAdapter.STATE_OFF) {
                    handler.removeCallbacks(pollTask);
                    handler.removeCallbacks(initialConnectTask);
                    batteryCharacteristic = null;
                    closeGattClientOnly();
                    log("Bluetooth выключается/выключен; GATT-клиент закрыт без raw HCI-команд.");
                    scheduleHidStateCheck("Bluetooth STATE_OFF", 500L);
                }
                return;
            }

            if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (device == null) return;
                try {
                    if (!REMOTE_MAC.equalsIgnoreCase(device.getAddress())) return;
                    int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE,
                            BluetoothAdapter.ERROR);
                    scheduleHidStateCheck("bond state changed", 1000L);
                    if (state == BluetoothDevice.BOND_BONDED) {
                        log("Пульт снова сопряжён пользователем; запускаю одну попытку GATT-соединения.");
                        handler.removeCallbacks(initialConnectTask);
                        if (!gattAttempted) {
                            handler.postDelayed(initialConnectTask, 1500L);
                        }
                    }
                } catch (SecurityException e) {
                    log("Не удалось проверить событие сопряжения: " + e);
                }
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        createNotificationChannels();
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);

        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            // These Bluetooth actions are protected system broadcasts; accept them from the Bluetooth system process.
            registerReceiver(systemReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(systemReceiver, filter);
        }
        receiverRegistered = true;

        inputManager = (InputManager) getSystemService(Context.INPUT_SERVICE);
        if (inputManager != null) {
            try {
                inputManager.registerInputDeviceListener(inputDeviceListener, handler);
                inputListenerRegistered = true;
                log("Подписался на Android InputManager для HID-пульта VID:PID 054c:0c99.");
            } catch (Exception e) {
                log("Не удалось подписаться на InputManager: " + e);
            }
        } else {
            log("InputManager недоступен; HID-подключение будет проверяться при старте.");
        }

        log("Сервис запущен. Экран восстановления управляется HID-состоянием, GATT-монитор отдельно.");
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Notification notification = buildNotification(recoveryRequired);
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

        String action = intent == null ? null : intent.getAction();
        if (ACTION_SHOW_RECOVERY.equals(action)) {
            scheduleHidStateCheck("notification action", 0L);
        } else if (ACTION_RETRY.equals(action)) {
            retryFromUserAction();
        } else if (gatt == null && !connectionInProgress) {
            connectToRemote();
        }

        // Magisk service.sh starts this service in late_start after boot_completed.
        // Check real HID presence immediately; do not wait for GATT timeouts/retries.
        scheduleHidStateCheck("service startup", 900L);
        return START_STICKY;
    }

    private void connectToRemote() {
        if (gattAttempted || gatt != null || connectionInProgress) {
            if (gattAttempted) log("Единственная автоматическая GATT-попытка уже использована; автоповтор запрещён.");
            return;
        }

        try {
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("Bluetooth пока недоступен/выключен; ожидаю системное событие STATE_ON.");
                return;
            }

            BluetoothDevice remote = adapter.getRemoteDevice(REMOTE_MAC);
            if (remote.getBondState() != BluetoothDevice.BOND_BONDED) {
                log("Пульт сейчас не сопряжён с телевизором. Не удаляю и не создаю bond автоматически; экран определяется по HID-состоянию.");
                return;
            }

            gattAttempted = true;
            connectionInProgress = true;
            log("Единственная автоматическая LE-попытка к ранее сопряжённому пульту " + REMOTE_MAC +
                    ". BLE scan и автоматические повторы отключены.");
            gatt = remote.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) {
                connectionInProgress = false;
                finishGattSession("connectGatt вернул null");
            } else {
                handler.removeCallbacks(phaseTimeoutTask);
                handler.postDelayed(phaseTimeoutTask, 30_000L);
            }
        } catch (SecurityException e) {
            connectionInProgress = false;
            log("BLUETOOTH_CONNECT не выдан: " + e);
            log("GATT-монитор не получил доступ; состояние экрана определяется отдельно по HID.");
        } catch (IllegalArgumentException e) {
            connectionInProgress = false;
            log("Некорректный адрес сопряжённого устройства: " + e);
            log("GATT-монитор не нашёл устройство; состояние экрана определяется отдельно по HID.");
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
                    log("GATT подключён. Запрашиваю Battery Service; HID-службу не читаю.");
                    handler.postDelayed(phaseTimeoutTask, 20_000L);
                    boolean started;
                    try {
                        started = source.discoverServices();
                    } catch (SecurityException e) {
                        log("discoverServices запрещён: " + e);
                        finishGattSession("ошибка доступа discoverServices");
                        return;
                    }
                    if (!started) finishGattSession("discoverServices не запустился");
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    finishGattSession("GATT отключён, status=" + status);
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt source, int status) {
            handler.post(() -> {
                if (source != gatt) return;
                handler.removeCallbacks(phaseTimeoutTask);
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    finishGattSession("ошибка обнаружения GATT-сервисов, status=" + status);
                    return;
                }

                BluetoothGattService service = source.getService(BATTERY_SERVICE);
                batteryCharacteristic = service == null ? null :
                        service.getCharacteristic(BATTERY_LEVEL);

                if (batteryCharacteristic == null ||
                        (batteryCharacteristic.getProperties() &
                                BluetoothGattCharacteristic.PROPERTY_READ) == 0) {
                    finishGattSession("Battery Service/READ 0x2A19 не найден");
                    return;
                }

                log("Battery Service 0x180F и READ 0x2A19 найдены. Первое чтение; HID-экран не меняю.");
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
                            String.format(Locale.US, "%02X", level) +
                            ", bytes=" + copy.length + ").");
                } else {
                    log("READ 0x2A19 вернул нестандартное значение: " + level + ".");
                }
            } else {
                log("READ 0x2A19 завершился ошибкой, GATT status=" + status +
                        "; соединение не сбрасываю, следующий опрос по расписанию.");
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
                log("Отправлен штатный GATT READ 0x2A19; следующий опрос через 30 минут после ответа.");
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

    private void finishGattSession(String reason) {
        log(reason + ".");
        handler.removeCallbacks(phaseTimeoutTask);
        handler.removeCallbacks(readTimeoutTask);
        handler.removeCallbacks(pollTask);
        batteryCharacteristic = null;
        readInFlight = false;
        closeGattClientOnly();
        log("GATT-монитор остановлен. Автоматических повторов в этом запуске не будет; HID-контроль продолжает работать.");
    }

    private void retryFromUserAction() {
        log("Пользователь вручную запросил одну новую GATT-попытку.");
        handler.removeCallbacks(initialConnectTask);
        closeGattClientOnly();
        gattAttempted = false;
        connectToRemote();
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

    private void scheduleHidStateCheck(String reason, long delayMs) {
        pendingHidCheckReason = reason;
        handler.removeCallbacks(hidStateCheckTask);
        handler.postDelayed(hidStateCheckTask, Math.max(0L, delayMs));
    }

    private boolean isRemoteInputConnected() {
        if (inputManager == null) return false;
        try {
            for (int deviceId : inputManager.getInputDeviceIds()) {
                InputDevice device = inputManager.getInputDevice(deviceId);
                if (device != null &&
                        device.getVendorId() == REMOTE_VENDOR_ID &&
                        device.getProductId() == REMOTE_PRODUCT_ID) {
                    return true;
                }
            }
        } catch (SecurityException e) {
            log("Не удалось прочитать список HID-устройств: " + e);
        } catch (Exception e) {
            log("Ошибка проверки HID-подключения: " + e);
        }
        return false;
    }

    private void showRecoveryOverlay(String reason) {
        recoveryRequired = true;
        updateNotification(true);
        log("Полноэкранный экран подключения: " + reason);

        if (recoveryOverlay != null) return;
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            log("SYSTEM_ALERT_WINDOW недоступно; экран не показан. Проверь appops grant в Magisk-модуле.");
            return;
        }

        try {
            FrameLayout scrim = new FrameLayout(this);
            GradientDrawable backdrop = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[] { Color.rgb(16, 23, 32), Color.rgb(7, 11, 17), Color.rgb(13, 19, 27) });
            scrim.setBackground(backdrop);
            scrim.setFocusable(false);
            scrim.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN |
                            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
                            View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
                            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION |
                            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);

            LinearLayout layout = new LinearLayout(this);
            layout.setOrientation(LinearLayout.HORIZONTAL);
            layout.setGravity(Gravity.CENTER);
            layout.setPadding(dp(42), dp(24), dp(42), dp(24));
            scrim.addView(layout, new FrameLayout.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT));

            RemoteIllustrationView illustration = new RemoteIllustrationView(this);
            LinearLayout.LayoutParams remoteParams = new LinearLayout.LayoutParams(dp(300),
                    LinearLayout.LayoutParams.MATCH_PARENT);
            remoteParams.rightMargin = dp(36);
            layout.addView(illustration, remoteParams);

            LinearLayout glass = new LinearLayout(this);
            glass.setOrientation(LinearLayout.VERTICAL);
            glass.setGravity(Gravity.CENTER_VERTICAL);
            glass.setPadding(dp(32), dp(24), dp(32), dp(24));
            GradientDrawable glassBackground = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[] { Color.argb(62, 225, 233, 241), Color.argb(38, 160, 178, 195) });
            glassBackground.setCornerRadius(dp(30));
            glassBackground.setStroke(dp(1), Color.argb(78, 237, 243, 248));
            glass.setBackground(glassBackground);
            if (Build.VERSION.SDK_INT >= 21) glass.setElevation(dp(18));

            LinearLayout.LayoutParams glassParams = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
            glassParams.topMargin = dp(28);
            glassParams.bottomMargin = dp(28);
            layout.addView(glass, glassParams);

            LinearLayout header = new LinearLayout(this);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            TextView eyebrow = textView("SONY  ·  BLUETOOTH", 13,
                    Color.rgb(190, 201, 213), true);
            eyebrow.setGravity(Gravity.CENTER_VERTICAL);
            header.addView(eyebrow, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
            TextView statusPill = textView("PAIRING", 11,
                    Color.rgb(207, 194, 165), true);
            statusPill.setGravity(Gravity.CENTER);
            statusPill.setPadding(dp(13), dp(8), dp(13), dp(8));
            GradientDrawable pill = new GradientDrawable();
            pill.setColor(Color.argb(36, 215, 200, 172));
            pill.setCornerRadius(dp(20));
            pill.setStroke(dp(1), Color.argb(62, 220, 207, 181));
            statusPill.setBackground(pill);
            header.addView(statusPill);
            glass.addView(header, wrapCenter());

            TextView heading = textView("Подключение пульта", 31,
                    Color.rgb(246, 247, 249), true);
            heading.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams headingParams = wrapCenter();
            headingParams.topMargin = dp(20);
            glass.addView(heading, headingParams);

            TextView subtitle = textView(
                    "Возьмите пульт и одновременно удерживайте две выделенные кнопки.",
                    18, Color.rgb(202, 210, 219), false);
            subtitle.setGravity(Gravity.CENTER_VERTICAL);
            subtitle.setLineSpacing(dp(3), 1.0f);
            LinearLayout.LayoutParams subtitleParams = wrapCenter();
            subtitleParams.topMargin = dp(9);
            glass.addView(subtitle, subtitleParams);

            LinearLayout keys = new LinearLayout(this);
            keys.setOrientation(LinearLayout.HORIZONTAL);
            keys.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams keysParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(96));
            keysParams.topMargin = dp(24);
            glass.addView(keys, keysParams);

            LinearLayout assistantCard = createGlassKeyCard("ЦВЕТНАЯ КНОПКА",
                    "Google Assistant", "держать", true);
            LinearLayout volumeCard = createGlassKeyCard("ЛЕВЫЙ РЕГУЛЯТОР",
                    "Volume −", "держать", false);
            LinearLayout.LayoutParams keyCardParams = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
            keyCardParams.rightMargin = dp(12);
            keys.addView(assistantCard, keyCardParams);
            LinearLayout.LayoutParams volumeParams = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
            keys.addView(volumeCard, volumeParams);

            TextView duration = textView("Удерживайте обе кнопки около 2 секунд.",
                    16, Color.rgb(230, 233, 237), true);
            duration.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams durationParams = wrapCenter();
            durationParams.topMargin = dp(19);
            glass.addView(duration, durationParams);

            View separator = new View(this);
            separator.setBackgroundColor(Color.argb(38, 230, 237, 243));
            LinearLayout.LayoutParams separatorParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
            separatorParams.topMargin = dp(22);
            separatorParams.bottomMargin = dp(17);
            glass.addView(separator, separatorParams);

            LinearLayout footer = new LinearLayout(this);
            footer.setOrientation(LinearLayout.HORIZONTAL);
            footer.setGravity(Gravity.CENTER_VERTICAL);
            TextView dot = textView("●", 13, Color.rgb(178, 190, 203), true);
            dot.setGravity(Gravity.CENTER);
            footer.addView(dot, new LinearLayout.LayoutParams(dp(24), dp(28)));
            TextView waiting = textView(
                    "Ожидание подключения… Экран исчезнет автоматически, когда пульт подключится.",
                    14, Color.rgb(185, 196, 207), false);
            waiting.setGravity(Gravity.CENTER_VERTICAL);
            footer.addView(waiting, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
            glass.addView(footer, wrapCenter());

            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN |
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS |
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE |
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.OPAQUE);
            params.gravity = Gravity.CENTER;
            params.setTitle("Sony remote recovery");

            windowManager.addView(scrim, params);
            recoveryOverlay = scrim;
            recoveryVisible = true;
            log("Полноэкранный iOS-style glass экран показан; сам пульт отрисован матовым чёрным и непрозрачным.");
        } catch (SecurityException e) {
            log("Не удалось показать overlay: " + e);
        } catch (Exception e) {
            log("Ошибка создания экрана подключения: " + e);
        }
    }

    private LinearLayout createGlassKeyCard(String overline, String title,
            String note, boolean assistant) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(42, 226, 234, 241));
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1), Color.argb(42, 244, 247, 250));
        card.setBackground(bg);

        TextView top = textView(overline, 10, Color.rgb(175, 186, 198), true);
        top.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(top, wrapCenter());

        TextView main = textView(title, 19, Color.rgb(247, 247, 248), true);
        main.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams mainParams = wrapCenter();
        mainParams.topMargin = dp(6);
        card.addView(main, mainParams);

        TextView bottom = textView(note, 12, Color.rgb(194, 201, 209), false);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams bottomParams = wrapCenter();
        bottomParams.topMargin = dp(3);
        card.addView(bottom, bottomParams);
        return card;
    }

    private void hideRecoveryOverlay() {
        if (recoveryOverlay != null && windowManager != null) {
            try {
                windowManager.removeViewImmediate(recoveryOverlay);
            } catch (Exception e) {
                log("Ошибка закрытия recovery overlay: " + e);
            }
        }
        recoveryOverlay = null;
        recoveryVisible = false;
    }

    private TextView textView(String value, int sizeSp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setGravity(Gravity.CENTER);
        view.setIncludeFontPadding(true);
        return view;
    }

    private LinearLayout.LayoutParams wrapCenter() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.CENTER_HORIZONTAL;
        return params;
    }

    private Button makeButton(String label, int backgroundColor, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setTextColor(Color.WHITE);
        button.setAllCaps(false);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setFocusable(true);
        button.setFocusableInTouchMode(true);
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(backgroundColor);
        normal.setCornerRadius(dp(12));
        normal.setStroke(dp(1), Color.rgb(84, 111, 130));
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(Color.rgb(27, 105, 112));
        focused.setCornerRadius(dp(12));
        focused.setStroke(dp(3), Color.rgb(126, 238, 230));
        button.setBackground(normal);
        button.setOnFocusChangeListener((view, hasFocus) ->
                button.setBackground(hasFocus ? focused : normal));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private PendingIntent serviceAction(String action, int requestCode) {
        Intent intent = new Intent(this, KeepAliveService.class);
        intent.setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getForegroundService(this, requestCode, intent, flags);
    }

    private Notification buildNotification(boolean recovery) {
        String channel = recovery ? RECOVERY_CHANNEL_ID : CHANNEL_ID;
        String content = recovery
                ? "Пульт требует внимания · нажми, чтобы открыть экран восстановления"
                : "BLE monitor · GATT READ 0x2A19 раз в 30 минут";
        Notification.Builder builder = new Notification.Builder(this, channel)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(recovery ? "Восстановление пульта" : "Bluetooth remote monitor")
                .setContentText(content)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(serviceAction(ACTION_SHOW_RECOVERY, 1))
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_rotate, "Повторить",
                        serviceAction(ACTION_RETRY, 2)).build());
        if (recovery) {
            builder.setPriority(Notification.PRIORITY_HIGH);
        }
        return builder.build();
    }

    private void updateNotification(boolean recovery) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.notify(NOTIFICATION_ID, buildNotification(recovery));
    }

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager == null) return;

            NotificationChannel quiet = new NotificationChannel(
                    CHANNEL_ID, "Bluetooth connection monitor",
                    NotificationManager.IMPORTANCE_MIN);
            quiet.setDescription("Тихий системный индикатор фонового BLE-подключения.");
            quiet.setShowBadge(false);
            quiet.setSound(null, null);
            quiet.enableVibration(false);
            manager.createNotificationChannel(quiet);

            NotificationChannel recovery = new NotificationChannel(
                    RECOVERY_CHANNEL_ID, "Sony remote recovery",
                    NotificationManager.IMPORTANCE_HIGH);
            recovery.setDescription("Сообщение, когда требуется восстановить сопряжение пульта.");
            recovery.setShowBadge(false);
            recovery.setSound(null, null);
            recovery.enableVibration(false);
            manager.createNotificationChannel(recovery);
        }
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
        if (inputListenerRegistered && inputManager != null) {
            try {
                inputManager.unregisterInputDeviceListener(inputDeviceListener);
            } catch (Exception ignored) {}
            inputListenerRegistered = false;
        }
        if (receiverRegistered) {
            try { unregisterReceiver(systemReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        hideRecoveryOverlay();
        batteryCharacteristic = null;
        closeGattClientOnly();
        stopForeground(STOP_FOREGROUND_REMOVE);
        log("Сервис остановлен.");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    private static final class RemoteIllustrationView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        RemoteIllustrationView(Context context) {
            super(context);
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            setContentDescription("Непрозрачный чёрный пульт Sony с выделенными цветной кнопкой Assistant и Volume минус");
        }

        private void fill(int color) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            paint.setStrokeWidth(1);
            paint.clearShadowLayer();
        }

        private void stroke(int color, float width) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(width);
            paint.setColor(color);
            paint.clearShadowLayer();
        }

        private void text(Canvas canvas, String value, float x, float y,
                float size, int color, boolean bold) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            paint.setTextSize(size);
            paint.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(value, x, y, paint);
        }

        private void button(Canvas canvas, float x, float y, float radius,
                String label, int labelColor) {
            fill(Color.rgb(27, 30, 35));
            canvas.drawCircle(x, y, radius, paint);
            stroke(Color.rgb(65, 70, 77), 2.0f);
            canvas.drawCircle(x, y, radius, paint);
            text(canvas, label, x, y + 6, radius * 0.86f, labelColor, true);
        }

        private void roundedKey(Canvas canvas, RectF bounds, float radius, String label,
                float textSize, int textColor) {
            fill(Color.rgb(30, 33, 38));
            canvas.drawRoundRect(bounds, radius, radius, paint);
            stroke(Color.rgb(64, 69, 76), 1.5f);
            canvas.drawRoundRect(bounds, radius, radius, paint);
            if (label != null && !label.isEmpty()) {
                text(canvas, label, bounds.centerX(), bounds.centerY() + textSize * 0.34f,
                        textSize, textColor, true);
            }
        }

        private void triangle(Canvas canvas, float cx, float cy, float size,
                int color, int direction) {
            float[] p;
            if (direction == 0) {
                p = new float[] {cx, cy-size, cx-size, cy+size*0.8f, cx+size, cy+size*0.8f};
            } else if (direction == 1) {
                p = new float[] {cx+size, cy, cx-size*0.8f, cy-size, cx-size*0.8f, cy+size};
            } else if (direction == 2) {
                p = new float[] {cx, cy+size, cx-size, cy-size*0.8f, cx+size, cy-size*0.8f};
            } else {
                p = new float[] {cx-size, cy, cx+size*0.8f, cy-size, cx+size*0.8f, cy+size};
            }
            android.graphics.Path path = new android.graphics.Path();
            path.moveTo(p[0], p[1]);
            path.lineTo(p[2], p[3]);
            path.lineTo(p[4], p[5]);
            path.close();
            fill(color);
            canvas.drawPath(path, paint);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float scale = Math.min(getWidth() / 300f, getHeight() / 1000f);
            canvas.save();
            canvas.translate((getWidth() - 300f * scale) / 2f,
                    (getHeight() - 1000f * scale) / 2f);
            canvas.scale(scale, scale);
            canvas.scale(300f / 280f, 1.0f);

            // Matte black, fully opaque body. Transparency belongs only to the glass UI.
            fill(Color.rgb(13, 15, 18));
            canvas.drawRoundRect(new RectF(22, 8, 258, 992), 17, 17, paint);
            stroke(Color.rgb(82, 88, 96), 3);
            canvas.drawRoundRect(new RectF(22, 8, 258, 992), 17, 17, paint);
            fill(Color.rgb(23, 26, 31));
            canvas.drawRoundRect(new RectF(28, 14, 252, 986), 14, 14, paint);

            button(canvas, 205, 64, 17, "⏻", Color.rgb(166, 177, 157));
            button(canvas, 91, 150, 21, "TV", Color.rgb(224, 226, 229));
            button(canvas, 146, 150, 16, "○", Color.rgb(100, 107, 116));
            button(canvas, 202, 150, 21, "⚙", Color.rgb(222, 224, 227));
            button(canvas, 91, 235, 21, "↪", Color.rgb(218, 222, 226));
            button(canvas, 202, 235, 21, "123", Color.rgb(218, 222, 226));

            fill(Color.rgb(28, 31, 36));
            canvas.drawCircle(146, 375, 91, paint);
            stroke(Color.rgb(71, 77, 85), 2.5f);
            canvas.drawCircle(146, 375, 91, paint);
            fill(Color.rgb(39, 43, 49));
            canvas.drawCircle(146, 375, 69, paint);
            stroke(Color.rgb(69, 75, 83), 1.5f);
            canvas.drawCircle(146, 375, 69, paint);
            triangle(canvas, 146, 322, 11, Color.rgb(177, 183, 190), 0);
            triangle(canvas, 146, 428, 11, Color.rgb(177, 183, 190), 2);
            triangle(canvas, 93, 375, 11, Color.rgb(177, 183, 190), 1);
            triangle(canvas, 199, 375, 11, Color.rgb(177, 183, 190), 3);
            fill(Color.rgb(47, 51, 58));
            canvas.drawCircle(146, 375, 34, paint);
            stroke(Color.rgb(84, 90, 98), 1.5f);
            canvas.drawCircle(146, 375, 34, paint);
            text(canvas, "✣", 146, 382, 24, Color.rgb(231, 233, 236), true);

            button(canvas, 91, 548, 25, "↶", Color.rgb(227, 229, 232));
            button(canvas, 202, 548, 25, "⌂", Color.rgb(227, 229, 232));

            // Microphone icon and coloured Assistant key are separate physical controls.
            fill(Color.rgb(224, 228, 233));
            canvas.drawRoundRect(new RectF(140, 584, 152, 609), 6, 6, paint);
            stroke(Color.rgb(224, 228, 233), 3);
            canvas.drawArc(new RectF(132, 592, 160, 622), 0, 180, false, paint);
            fill(Color.rgb(224, 228, 233));
            canvas.drawLine(146, 622, 146, 628, paint);
            canvas.drawLine(136, 628, 156, 628, paint);

            // Opaque dark round key; the four coloured points sit on its surface.
            fill(Color.rgb(29, 32, 37));
            canvas.drawCircle(146, 679, 23, paint);
            stroke(Color.rgb(70, 75, 82), 1.5f);
            canvas.drawCircle(146, 679, 23, paint);
            // Google Assistant's four subdued coloured points, on its own physical key.
            fill(Color.rgb(48, 105, 171));
            canvas.drawCircle(137, 671, 8, paint);
            fill(Color.rgb(71, 151, 110));
            canvas.drawCircle(155, 679, 7, paint);
            fill(Color.rgb(184, 74, 65));
            canvas.drawCircle(155, 663, 6, paint);
            fill(Color.rgb(203, 158, 74));
            canvas.drawCircle(155, 695, 6, paint);
            stroke(Color.rgb(185, 168, 139), 3);
            canvas.drawCircle(146, 679, 29, paint);

            // Volume rocker on the left; channel rocker on the right.
            roundedKey(canvas, new RectF(72, 716, 111, 847), 18, "", 12, Color.WHITE);
            roundedKey(canvas, new RectF(181, 716, 220, 847), 18, "", 12, Color.WHITE);
            text(canvas, "+", 91, 747, 30, Color.rgb(224, 227, 231), true);
            text(canvas, "◁", 91, 785, 16, Color.rgb(170, 177, 185), true);
            text(canvas, "−", 91, 831, 29, Color.rgb(224, 227, 231), true);
            text(canvas, "+", 200, 747, 30, Color.rgb(224, 227, 231), true);
            text(canvas, "CH", 200, 790, 18, Color.rgb(216, 220, 225), true);
            text(canvas, "−", 200, 831, 29, Color.rgb(224, 227, 231), true);
            stroke(Color.rgb(185, 168, 139), 3);
            canvas.drawRoundRect(new RectF(68, 808, 115, 851), 13, 13, paint);

            button(canvas, 146, 875, 26, "×", Color.rgb(223, 226, 230));
            button(canvas, 91, 927, 17, "▶", Color.rgb(220, 224, 228));
            roundedKey(canvas, new RectF(132, 911, 160, 943), 5, "Ⅱ", 17,
                    Color.rgb(224, 227, 231));
            roundedKey(canvas, new RectF(182, 911, 220, 943), 5, "▤", 17,
                    Color.rgb(224, 227, 231));
            text(canvas, "YouTube", 100, 973, 12, Color.rgb(201, 204, 209), true);
            text(canvas, "NETFLIX", 185, 973, 12, Color.rgb(178, 91, 82), true);

            canvas.restore();
        }
    }



}