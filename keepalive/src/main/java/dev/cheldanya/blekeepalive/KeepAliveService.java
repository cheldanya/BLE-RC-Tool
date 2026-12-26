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
    private static final UUID BATTERY_SERVICE =
            UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID BATTERY_LEVEL =
            UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");

    private static final long POLL_INTERVAL_MS = 30L * 60L * 1000L;
    private static final long RETRY_DELAY_MS = 2L * 60L * 1000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic batteryCharacteristic;
    private WindowManager windowManager;
    private View recoveryOverlay;
    private boolean recoveryVisible = false;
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
                if (state == BluetoothAdapter.STATE_ON && gatt == null &&
                        !connectionInProgress && !recoveryRequired && reconnectAttempts == 0) {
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
                    if (state == BluetoothDevice.BOND_BONDED) {
                        log("Пульт снова сопряжён пользователем; запускаю одну попытку соединения.");
                        hideRecoveryOverlay();
                        recoveryRequired = false;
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
        log("Сервис запущен. Без BLE scan; только GATT READ 0x2A19 раз в 30 минут.");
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
            showRecoveryOverlay("Экран восстановления открыт пользователем.");
        } else if (ACTION_RETRY.equals(action)) {
            retryFromUserAction();
        } else if (gatt == null && !connectionInProgress && !recoveryRequired) {
            connectToRemote();
        }
        return START_STICKY;
    }

    private void connectToRemote() {
        if (gatt != null || connectionInProgress || recoveryRequired) return;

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
                recoveryRequired = true;
                log("Пульт сейчас не сопряжён с телевизором. Не удаляю и не создаю bond автоматически.");
                showRecoveryOverlay("Пульт не найден среди сопряжённых устройств.");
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
            recoveryRequired = true;
            showRecoveryOverlay("Android не разрешил подключение к пульту.");
        } catch (IllegalArgumentException e) {
            connectionInProgress = false;
            log("Некорректный адрес сопряжённого устройства: " + e);
            recoveryRequired = true;
            showRecoveryOverlay("Не удалось найти сохранённое устройство пульта.");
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

                reconnectAttempts = 0;
                recoveryRequired = false;
                hideRecoveryOverlay();
                updateNotification(false);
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
            log("Одна автоматическая повторная попытка через 2 минуты; бесконечного цикла нет.");
            handler.removeCallbacks(retryTask);
            handler.postDelayed(retryTask, RETRY_DELAY_MS);
        } else {
            recoveryRequired = true;
            log("Автоматические попытки исчерпаны. Показываю экран восстановления; bond и Bluetooth не трогаю.");
            showRecoveryOverlay(reason);
        }
    }

    private void retryFromUserAction() {
        log("Пользователь запросил повторное подключение.");
        handler.removeCallbacks(retryTask);
        reconnectAttempts = 0;
        recoveryRequired = false;
        hideRecoveryOverlay();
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

    private void showRecoveryOverlay(String reason) {
        recoveryRequired = true;
        updateNotification(true);
        log("Экран восстановления: " + reason);

        if (recoveryOverlay != null) return;
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            log("SYSTEM_ALERT_WINDOW недоступно; экран не показан. Проверь appops grant в Magisk-модуле.");
            return;
        }

        try {
            FrameLayout scrim = new FrameLayout(this);
            scrim.setBackgroundColor(Color.argb(224, 5, 9, 16));
            scrim.setFocusable(true);
            scrim.setFocusableInTouchMode(true);

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(dp(26), dp(20), dp(26), dp(22));
            GradientDrawable cardBackground = new GradientDrawable();
            cardBackground.setColor(Color.rgb(22, 31, 46));
            cardBackground.setCornerRadius(dp(22));
            cardBackground.setStroke(dp(1), Color.rgb(62, 87, 105));
            card.setBackground(cardBackground);

            int cardWidth = Math.min(dp(560),
                    (int) (getResources().getDisplayMetrics().widthPixels * 0.90f));
            FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(
                    cardWidth, WindowManager.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            scrim.addView(card, cardParams);

            FrameLayout illustrationFrame = new FrameLayout(this);
            LinearLayout.LayoutParams illustrationParams = new LinearLayout.LayoutParams(
                    dp(130), dp(154));
            illustrationParams.gravity = Gravity.CENTER_HORIZONTAL;
            illustrationParams.bottomMargin = dp(4);
            RemoteIllustrationView illustration = new RemoteIllustrationView(this);
            illustrationFrame.addView(illustration, new FrameLayout.LayoutParams(
                    dp(130), dp(154), Gravity.CENTER));
            card.addView(illustrationFrame, illustrationParams);

            TextView eyebrow = textView("SONY TV VRC 001", 12, Color.rgb(105, 207, 204), true);
            eyebrow.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams eyebrowParams = wrapCenter();
            eyebrowParams.topMargin = dp(2);
            card.addView(eyebrow, eyebrowParams);

            TextView heading = textView("Восстановление пульта", 23, Color.WHITE, true);
            heading.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams headingParams = wrapCenter();
            headingParams.topMargin = dp(8);
            card.addView(heading, headingParams);

            TextView explanation = textView(
                    "Служебное BLE-соединение не восстановилось. Это не удаляет сопряжение и не перезапускает Bluetooth. Проверь кнопки пульта: отказ GATT сам по себе ещё не доказывает, что HID-ввод пропал.",
                    15, Color.rgb(211, 221, 231), false);
            explanation.setGravity(Gravity.CENTER);
            explanation.setLineSpacing(dp(3), 1.0f);
            LinearLayout.LayoutParams explanationParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            explanationParams.topMargin = dp(12);
            card.addView(explanation, explanationParams);

            TextView instruction = textView(
                    "Для повторного сопряжения зажми на пульте Assistant + Volume −, затем выбери Sony TV VRC 001 в настройках Bluetooth телевизора.",
                    15, Color.WHITE, true);
            instruction.setGravity(Gravity.CENTER);
            instruction.setLineSpacing(dp(3), 1.0f);
            LinearLayout.LayoutParams instructionParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            instructionParams.topMargin = dp(14);
            card.addView(instruction, instructionParams);

            Button retryButton = makeButton("Повторить подключение",
                    Color.rgb(0, 137, 142), this::retryFromUserAction);
            LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
            buttonParams.topMargin = dp(20);
            card.addView(retryButton, buttonParams);

            Button settingsButton = makeButton("Открыть настройки Bluetooth",
                    Color.rgb(49, 67, 87), () -> {
                        hideRecoveryOverlay();
                        try {
                            Intent settings = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
                            settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(settings);
                        } catch (Exception e) {
                            log("Не удалось открыть настройки Bluetooth: " + e);
                            showRecoveryOverlay("Открой Bluetooth вручную в настройках телевизора.");
                        }
                    });
            LinearLayout.LayoutParams settingsParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
            settingsParams.topMargin = dp(9);
            card.addView(settingsButton, settingsParams);

            Button dismissButton = makeButton("Скрыть экран",
                    Color.rgb(37, 48, 64), this::hideRecoveryOverlay);
            LinearLayout.LayoutParams dismissParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
            dismissParams.topMargin = dp(8);
            card.addView(dismissButton, dismissParams);

            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN |
                            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.CENTER;
            params.dimAmount = 0.35f;
            params.setTitle("Sony remote recovery");

            windowManager.addView(scrim, params);
            recoveryOverlay = scrim;
            recoveryVisible = true;
            scrim.requestFocus();
            retryButton.requestFocus();
            log("Полноэкранный экран восстановления показан поверх интерфейса ТВ.");
        } catch (SecurityException e) {
            log("Не удалось показать overlay: " + e);
        } catch (Exception e) {
            log("Ошибка создания экрана восстановления: " + e);
        }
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
            setContentDescription("Схема пульта Sony с кнопкой Assistant и кнопками громкости");
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float scale = Math.min(getWidth() / 260f, getHeight() / 400f);
            canvas.save();
            canvas.translate((getWidth() - 260f * scale) / 2f,
                    (getHeight() - 400f * scale) / 2f);
            canvas.scale(scale, scale);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.rgb(6, 10, 17));
            canvas.drawRoundRect(new RectF(81, 8, 179, 392), 46, 46, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3);
            paint.setColor(Color.rgb(105, 125, 145));
            canvas.drawRoundRect(new RectF(81, 8, 179, 392), 46, 46, paint);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.rgb(67, 82, 99));
            canvas.drawRoundRect(new RectF(112, 28, 148, 33), 3, 3, paint);

            paint.setColor(Color.rgb(28, 42, 59));
            canvas.drawCircle(130, 102, 23, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(4);
            paint.setColor(Color.rgb(98, 221, 213));
            canvas.drawCircle(130, 102, 23, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.rgb(98, 221, 213));
            canvas.drawCircle(130, 102, 5, paint);

            paint.setColor(Color.rgb(34, 49, 67));
            canvas.drawCircle(130, 183, 41, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(4);
            paint.setColor(Color.rgb(121, 145, 165));
            canvas.drawCircle(130, 183, 41, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.rgb(121, 145, 165));
            canvas.drawCircle(130, 183, 15, paint);
            canvas.drawRoundRect(new RectF(126, 147, 134, 164), 4, 4, paint);
            canvas.drawRoundRect(new RectF(126, 202, 134, 219), 4, 4, paint);
            canvas.drawRoundRect(new RectF(94, 179, 111, 187), 4, 4, paint);
            canvas.drawRoundRect(new RectF(149, 179, 166, 187), 4, 4, paint);

            paint.setColor(Color.rgb(98, 221, 213));
            canvas.drawRoundRect(new RectF(112, 253, 148, 277), 12, 12, paint);
            paint.setColor(Color.rgb(240, 246, 250));
            paint.setTextSize(19);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            canvas.drawText("+", 123, 271, paint);
            paint.setColor(Color.rgb(98, 221, 213));
            canvas.drawRoundRect(new RectF(112, 288, 148, 312), 12, 12, paint);
            paint.setColor(Color.rgb(240, 246, 250));
            canvas.drawText("−", 123, 306, paint);

            paint.setColor(Color.rgb(72, 91, 109));
            canvas.drawCircle(130, 345, 5, paint);
            canvas.restore();
        }
    }
}