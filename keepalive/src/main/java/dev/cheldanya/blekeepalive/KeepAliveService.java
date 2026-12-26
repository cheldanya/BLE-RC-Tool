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

    private static final long POLL_INTERVAL_MS = 5L * 60L * 1000L;
    private static final long RETRY_DELAY_MS = 2L * 60L * 1000L;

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
    private int reconnectAttempts = 0;
    private boolean receiverRegistered = false;

    private final Runnable readTimeoutTask = () -> {
        if (readInFlight) {
            readInFlight = false;
            log("READ 0x2A19 timeout (30 s); закрываю GATT-клиент и запускаю ограниченное восстановление.");
            retryOnce("Battery Level read timeout");
        }
    };
    private final Runnable phaseTimeoutTask = () -> {
        if (gatt != null && batteryCharacteristic == null) {
            retryOnce("GATT connection/service discovery timeout");
        }
    };
    private final Runnable pollTask = this::readBattery;
    private final Runnable retryTask = this::connectToRemote;

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();

            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_ON) {
                    scheduleHidStateCheck("Bluetooth STATE_ON", 1000L);
                }
                if (state == BluetoothAdapter.STATE_ON && gatt == null &&
                        !connectionInProgress && reconnectAttempts == 0) {
                    log("Bluetooth снова включён; одна штатная попытка через Android API.");
                    handler.removeCallbacks(retryTask);
                    handler.postDelayed(retryTask, 1500L);
                } else if (state == BluetoothAdapter.STATE_TURNING_OFF ||
                        state == BluetoothAdapter.STATE_OFF) {
                    handler.removeCallbacks(pollTask);
                    handler.removeCallbacks(retryTask);
                    batteryCharacteristic = null;
                    closeGattClientOnly();
                    if (!recoveryRequired) reconnectAttempts = 0;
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
                        reconnectAttempts = 0;
                        handler.removeCallbacks(retryTask);
                        handler.postDelayed(retryTask, 1500L);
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
        if (gatt != null || connectionInProgress) return;

        try {
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("Bluetooth пока недоступен/выключен; ожидаю системное событие STATE_ON.");
                return;
            }

            BluetoothDevice remote = adapter.getRemoteDevice(REMOTE_MAC);
            if (remote.getBondState() != BluetoothDevice.BOND_BONDED) {
                reconnectAttempts = 1;
                log("Пульт сейчас не сопряжён с телевизором. Не удаляю и не создаю bond автоматически; экран определяется по HID-состоянию.");
                return;
            }

            connectionInProgress = true;
            log("Одна LE-попытка к ранее сопряжённому пульту " + REMOTE_MAC +
                    ". BLE scan и циклические подключения отключены.");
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

                reconnectAttempts = 0;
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
                log("Отправлен штатный GATT READ 0x2A19; следующий опрос через 5 минут после ответа.");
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
            log("Одна автоматическая повторная попытка через 2 минуты; бесконечного цикла нет.");
            handler.removeCallbacks(retryTask);
            handler.postDelayed(retryTask, RETRY_DELAY_MS);
        } else {
            log("Автоматические GATT-попытки исчерпаны. HID-экран не зависит от GATT; bond и Bluetooth не трогаю.");
        }
    }

    private void retryFromUserAction() {
        log("Пользователь запросил повторное подключение.");
        handler.removeCallbacks(retryTask);
        reconnectAttempts = 0;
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
            scrim.setBackgroundColor(Color.rgb(5, 9, 16));
            scrim.setFocusable(false);
            scrim.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN |
                            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
                            View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
                            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION |
                            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);

            LinearLayout content = new LinearLayout(this);
            content.setOrientation(LinearLayout.VERTICAL);
            content.setGravity(Gravity.CENTER_HORIZONTAL);
            content.setPadding(dp(40), dp(24), dp(40), dp(24));
            scrim.addView(content, new FrameLayout.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT));

            TextView eyebrow = textView("SONY · BLUETOOTH", 14,
                    Color.rgb(105, 207, 204), true);
            eyebrow.setGravity(Gravity.CENTER);
            content.addView(eyebrow, wrapCenter());

            TextView heading = textView("Подключение пульта", 30, Color.WHITE, true);
            heading.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams headingParams = wrapCenter();
            headingParams.topMargin = dp(8);
            content.addView(heading, headingParams);

            TextView subtitle = textView(
                    "Чтобы подключить пульт, одновременно зажмите две кнопки:",
                    18, Color.rgb(203, 215, 228), false);
            subtitle.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams subtitleParams = wrapCenter();
            subtitleParams.topMargin = dp(8);
            content.addView(subtitle, subtitleParams);

            RemoteIllustrationView illustration = new RemoteIllustrationView(this);
            LinearLayout.LayoutParams illustrationParams = new LinearLayout.LayoutParams(
                    dp(230), 0, 1.0f);
            illustrationParams.gravity = Gravity.CENTER_HORIZONTAL;
            illustrationParams.topMargin = dp(8);
            illustrationParams.bottomMargin = dp(8);
            content.addView(illustration, illustrationParams);

            LinearLayout keys = new LinearLayout(this);
            keys.setOrientation(LinearLayout.HORIZONTAL);
            keys.setGravity(Gravity.CENTER);
            TextView assistant = keyChip("GOOGLE ASSISTANT");
            TextView plus = textView("+", 24, Color.WHITE, true);
            plus.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams plusParams = new LinearLayout.LayoutParams(
                    dp(42), dp(58));
            TextView volume = keyChip("VOLUME  −");
            LinearLayout.LayoutParams keyParams = new LinearLayout.LayoutParams(
                    dp(250), dp(58));
            keys.addView(assistant, keyParams);
            keys.addView(plus, plusParams);
            keys.addView(volume, new LinearLayout.LayoutParams(dp(210), dp(58)));
            content.addView(keys, wrapCenter());

            TextView footer = textView(
                    "Удерживайте обе кнопки. Телевизор попробует подключить пульт автоматически.",
                    17, Color.rgb(203, 215, 228), false);
            footer.setGravity(Gravity.CENTER);
            footer.setLineSpacing(dp(3), 1.0f);
            LinearLayout.LayoutParams footerParams = wrapCenter();
            footerParams.topMargin = dp(18);
            content.addView(footer, footerParams);

            TextView status = textView(
                    "Ожидаю подключение… Экран закроется сам, когда пульт появится в системе.",
                    14, Color.rgb(105, 207, 204), true);
            status.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams statusParams = wrapCenter();
            statusParams.topMargin = dp(12);
            content.addView(status, statusParams);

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
            log("Полноэкранная инструкция показана; overlay не перехватывает кнопки/нажатия.");
        } catch (SecurityException e) {
            log("Не удалось показать overlay: " + e);
        } catch (Exception e) {
            log("Ошибка создания экрана подключения: " + e);
        }
    }

    private TextView keyChip(String label) {
        TextView view = textView(label, 16, Color.WHITE, true);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.rgb(25, 50, 63));
        background.setCornerRadius(dp(14));
        background.setStroke(dp(2), Color.rgb(98, 221, 213));
        view.setBackground(background);
        return view;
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
            setContentDescription("Sony voice remote; highlighted Google Assistant and Volume minus buttons");
        }

        private void fill(Canvas canvas, int color) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            paint.setStrokeWidth(1);
        }

        private void outline(Canvas canvas, int color, float width) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(width);
            paint.setColor(color);
        }

        private void label(Canvas canvas, String text, float x, float y, float size, int color) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setTextSize(size);
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(text, x, y, paint);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float scale = Math.min(getWidth() / 260f, getHeight() / 560f);
            canvas.save();
            canvas.translate((getWidth() - 260f * scale) / 2f,
                    (getHeight() - 560f * scale) / 2f);
            canvas.scale(scale, scale);

            // Slim RMF-TX800P-style front silhouette.
            fill(canvas, Color.rgb(9, 13, 20));
            canvas.drawRoundRect(new RectF(83, 7, 177, 553), 42, 42, paint);
            outline(canvas, Color.rgb(101, 119, 137), 3);
            canvas.drawRoundRect(new RectF(83, 7, 177, 553), 42, 42, paint);

            fill(canvas, Color.rgb(52, 65, 80));
            canvas.drawCircle(159, 42, 11, paint);
            fill(canvas, Color.rgb(111, 209, 157));
            canvas.drawCircle(159, 42, 5, paint);

            fill(canvas, Color.rgb(36, 48, 63));
            canvas.drawCircle(108, 91, 13, paint);
            canvas.drawCircle(132, 91, 11, paint);
            canvas.drawCircle(159, 91, 13, paint);
            label(canvas, "TV", 108, 95, 10, Color.WHITE);
            fill(canvas, Color.rgb(90, 106, 123));
            canvas.drawCircle(132, 91, 4, paint);
            label(canvas, "⚙", 159, 95, 12, Color.WHITE);

            fill(canvas, Color.rgb(36, 48, 63));
            canvas.drawCircle(108, 139, 13, paint);
            canvas.drawCircle(159, 139, 13, paint);
            label(canvas, "↪", 108, 143, 12, Color.WHITE);
            label(canvas, "123", 159, 143, 9, Color.WHITE);

            // Direction pad.
            fill(canvas, Color.rgb(30, 42, 57));
            canvas.drawCircle(130, 224, 52, paint);
            outline(canvas, Color.rgb(104, 124, 145), 3);
            canvas.drawCircle(130, 224, 52, paint);
            fill(canvas, Color.rgb(82, 98, 116));
            canvas.drawCircle(130, 224, 21, paint);
            label(canvas, "＋", 130, 231, 19, Color.WHITE);
            label(canvas, "▲", 130, 183, 12, Color.rgb(190, 202, 215));
            label(canvas, "▼", 130, 271, 12, Color.rgb(190, 202, 215));
            label(canvas, "◀", 89, 229, 12, Color.rgb(190, 202, 215));
            label(canvas, "▶", 171, 229, 12, Color.rgb(190, 202, 215));

            fill(canvas, Color.rgb(38, 51, 67));
            canvas.drawCircle(108, 294, 13, paint);
            canvas.drawCircle(158, 294, 13, paint);
            label(canvas, "↶", 108, 299, 13, Color.WHITE);
            label(canvas, "⌂", 158, 299, 14, Color.WHITE);

            // Microphone and highlighted Google Assistant key.
            fill(canvas, Color.rgb(94, 110, 128));
            canvas.drawRoundRect(new RectF(126, 321, 134, 337), 4, 4, paint);
            outline(canvas, Color.rgb(94, 110, 128), 3);
            canvas.drawArc(new RectF(119, 323, 141, 345), 0, 180, false, paint);
            fill(canvas, Color.rgb(25, 39, 54));
            canvas.drawCircle(130, 371, 20, paint);
            outline(canvas, Color.rgb(98, 221, 213), 5);
            canvas.drawCircle(130, 371, 25, paint);
            fill(canvas, Color.rgb(66, 133, 244));
            canvas.drawCircle(130, 364, 5, paint);
            fill(canvas, Color.rgb(52, 168, 83));
            canvas.drawCircle(137, 371, 5, paint);
            fill(canvas, Color.rgb(251, 188, 5));
            canvas.drawCircle(130, 378, 5, paint);
            fill(canvas, Color.rgb(234, 67, 53));
            canvas.drawCircle(123, 371, 5, paint);

            // Volume and channel rockers; the lower left segment is Volume minus.
            fill(canvas, Color.rgb(31, 45, 61));
            canvas.drawRoundRect(new RectF(94, 397, 119, 461), 11, 11, paint);
            canvas.drawRoundRect(new RectF(142, 397, 167, 461), 11, 11, paint);
            label(canvas, "+", 106, 419, 17, Color.WHITE);
            label(canvas, "−", 106, 451, 18, Color.WHITE);
            label(canvas, "CH", 154, 430, 10, Color.WHITE);
            label(canvas, "+", 154, 414, 14, Color.WHITE);
            label(canvas, "−", 154, 451, 14, Color.WHITE);
            outline(canvas, Color.rgb(98, 221, 213), 4);
            canvas.drawRoundRect(new RectF(91, 429, 122, 464), 12, 12, paint);

            fill(canvas, Color.rgb(49, 64, 81));
            canvas.drawCircle(130, 477, 10, paint);
            canvas.drawCircle(105, 493, 10, paint);
            canvas.drawCircle(155, 493, 10, paint);
            label(canvas, "▶", 130, 481, 9, Color.WHITE);
            label(canvas, "Ⅱ", 105, 497, 10, Color.WHITE);
            label(canvas, "≡", 155, 497, 10, Color.WHITE);

            fill(canvas, Color.rgb(42, 55, 71));
            canvas.drawRoundRect(new RectF(94, 515, 166, 529), 6, 6, paint);
            label(canvas, "YouTube   Netflix", 130, 525, 8, Color.WHITE);

            // Callout rings mark the two buttons to hold together.
            outline(canvas, Color.rgb(98, 221, 213), 2);
            canvas.drawCircle(130, 371, 31, paint);
            canvas.drawRoundRect(new RectF(88, 426, 125, 468), 13, 13, paint);
            canvas.restore();
        }
    }

}