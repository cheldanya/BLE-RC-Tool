package dev.cheldanya.blekeepalive;

import android.app.AlarmManager;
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
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.graphics.Bitmap;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.content.SharedPreferences;
import android.hardware.input.InputManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.lang.reflect.Method;

public final class KeepAliveService extends Service {
    private static final String TAG = "SonyBleKeepAlive";
    private static final String CHANNEL_ID = "sony_ble_keepalive";
    private static final String RECOVERY_CHANNEL_ID = "sony_ble_recovery";
    private static final int NOTIFICATION_ID = 18019;

    private static final String ACTION_SHOW_RECOVERY =
            "dev.cheldanya.blekeepalive.SHOW_RECOVERY";
    private static final String ACTION_RETRY =
            "dev.cheldanya.blekeepalive.RETRY";
    public static final String ACTION_INTERVAL_DUE =
            "dev.cheldanya.blekeepalive.INTERVAL_DUE";

    private static final String TIMER_PREFS = "keepalive_timer";
    private static final String PREF_DUE_ELAPSED = "next_due_elapsed";
    private static final String PREF_BOOT_COUNT = "boot_count";
    private static final String PREF_FAILURE_PENDING = "gatt_failure_pending";
    private static final String PREF_FAILURE_DISMISSED = "gatt_failure_dismissed";
    private static final String PREF_FAILURE_ELIGIBLE = "gatt_failure_eligible";
    private static final String PREF_HID_REPORT_MAP_BOOT_ID = "hid_report_map_boot_id";
    private static final int INTERVAL_ALARM_REQUEST = 18030;

    // Previously confirmed paired Sony remote. No BLE scan is performed.
    private static final String REMOTE_MAC = "08:34:35:EB:AA:65";
    private static final int REMOTE_VENDOR_ID = 0x054c;
    private static final int REMOTE_PRODUCT_ID = 0x0c99;
    private static final long HID_DISCONNECT_GRACE_MS = 2500L;
    private static final long HID_CONNECTED_STABLE_MS = 5_000L;
    private static final long PAIRING_BOND_TIMEOUT_MS = 60_000L;
    private static final long PAIRING_POST_BOND_HID_WAIT_MS = 12_000L;
    private static final long PAIRING_RETRY_BASE_MS = 5_000L;
    private static final long PAIRING_RETRY_MAX_MS = 30_000L;
    private static final String PREF_PAIRING_REMOTE_MAC = "pairing_remote_mac";
    private static final int MAX_INTERVAL_CYCLE_ATTEMPTS = 2;
    private static final UUID BATTERY_SERVICE =
            UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID BATTERY_LEVEL =
            UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");
    private static final UUID HID_SERVICE =
            UUID.fromString("00001812-0000-1000-8000-00805f9b34fb");
    private static final UUID HID_REPORT_MAP =
            UUID.fromString("00002a4b-0000-1000-8000-00805f9b34fb");
    private static final UUID HID_CONTROL_POINT =
            UUID.fromString("00002a4c-0000-1000-8000-00805f9b34fb");
    private static final UUID HID_REPORT =
            UUID.fromString("00002a4d-0000-1000-8000-00805f9b34fb");
    private static final UUID HID_REPORT_REFERENCE =
            UUID.fromString("00002908-0000-1000-8000-00805f9b34fb");
    private static final byte HID_EXIT_SUSPEND = 0x01;
    private static final long HID_PROBE_TIMEOUT_MS = 15_000L;
    private static final long HID_CONTROL_POINT_CALLBACK_TIMEOUT_MS = 2_000L;

    private static final long POLL_INTERVAL_MS = 30L * 60L * 1000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private AlarmManager alarmManager;
    private SharedPreferences timerPrefs;
    private long nextIntervalDeadlineElapsed = 0L;
    private int lastGattErrorStatus = -1;
    private String lastGattErrorReason = "GATT-соединение ещё не установлено";
    private View failureOverlay;
    private boolean failureOverlayVisible = false;
    private boolean intervalCycleActive = false;
    private boolean intervalRetryScheduled = false;
    private boolean intervalConnectPendingRead = false;
    private int intervalCycleAttempts = 0;
    private boolean hidStableCheckPending = false;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic batteryCharacteristic;
    private BluetoothGattCharacteristic pendingHidReportMapRead;
    private BluetoothGattDescriptor pendingHidReportReferenceRead;
    private boolean hidProbeActive = false;
    private boolean hidProbeReadReportMap = false;
    private boolean hidReportMapAttemptedThisProcess = false;
    private boolean hidControlPointWritePending = false;
    private final Runnable hidProbeTimeoutTask = () -> {
        if (hidProbeActive) {
            log("HID probe timeout; завершаю дополнительную диагностику без HID Output write.");
            finishHidProbe();
        }
    };
    private final Runnable hidControlPointCallbackTimeoutTask = () -> {
        if (hidProbeActive && hidControlPointWritePending) {
            hidControlPointWritePending = false;
            log("Нет callback для HID Control Point Write Without Response; продолжаю чтение Report Map.");
            continueHidKeepaliveProbe();
        }
    };
    private WindowManager windowManager;
    private InputManager inputManager;
    private View recoveryOverlay;
    private ProgressBar recoveryProgressIndicator;
    private boolean inputListenerRegistered = false;
    private boolean recoveryVisible = false;
    private String pendingHidCheckReason = "startup";

    // Boot-time re-bond recovery. The pairing UI remains visible until HID is stable.
    private boolean pairingRecoveryRequested = false;
    private boolean pairingRecoveryActive = false;
    private boolean pairingRemovalPending = false;
    private boolean pairingAttemptInFlight = false;
    private int pairingCleanupAttempts = 0;
    private BluetoothLeScanner pairingScanner;
    private ScanCallback pairingScanCallback;
    private final Set<String> pairingScanSeen = new HashSet<>();
    private final Runnable pairingScanTimeoutTask = () -> {
        stopPairingScan();
        schedulePairingRetry("за 15 секунд сканирования подходящий пульт не найден");
    };
    private int pairingAttemptCount = 0;
    private int hidReconnectAttemptCount = 0;
    private boolean hidHostProxyPending = false;
    private static final int HID_HOST_PROFILE = 4; // BluetoothProfile.INPUT_DEVICE / HID_HOST
    private final Runnable hidHostProxyTimeoutTask = () -> {
        if (hidHostProxyPending) {
            hidHostProxyPending = false;
            log("Тайм-аут ожидания HID Host profile proxy; повторю запрос позже, bond сохраняю.");
        }
    };

    private final Runnable pairingRetryTask = this::preparePairingAttempt;
    private final Runnable pairingBondTimeoutTask = this::handlePairingBondTimeout;
    private final Runnable pairingCleanupTimeoutTask = this::handlePairingCleanupTimeout;
    private final Runnable pairingPostBondTask = this::verifyHidAfterBond;

    private final Runnable hidConnectedStableTask = () -> {
        hidStableCheckPending = false;
        if (!isRemoteInputConnected()) {
            log("HID не продержался весь интервал подтверждения; экран сопряжения оставляю открытым.");
            return;
        }
        if (pairingRecoveryActive) {
            completePairingRecovery();
        }
        if (recoveryVisible) {
            log("HID стабилен; закрываю экран восстановления.");
            recoveryRequired = false;
            hideRecoveryOverlay();
            updateNotification(false);
        }
        if (timerPrefs != null &&
                timerPrefs.getBoolean(PREF_FAILURE_PENDING, false) &&
                timerPrefs.getBoolean(PREF_FAILURE_ELIGIBLE, false) &&
                !timerPrefs.getBoolean(PREF_FAILURE_DISMISSED, false) &&
                !intervalCycleActive) {
            showGattFailureOverlay();
        }
    };


    private final Runnable hidStateCheckTask = () -> {
        boolean connected = isRemoteInputConnected();
        if (connected) {
            if (recoveryVisible || pairingRecoveryActive) {
                if (recoveryVisible && recoveryProgressIndicator != null &&
                        recoveryProgressIndicator.getVisibility() != View.VISIBLE) {
                    recoveryProgressIndicator.setVisibility(View.VISIBLE);
                    log("HID обнаружен; показываю индикатор подключения до закрытия экрана.");
                }
                if (!hidStableCheckPending) {
                    hidStableCheckPending = true;
                    log("HID появился; жду стабильного соединения " +
                            (HID_CONNECTED_STABLE_MS / 1000L) +
                            " секунд, чтобы не мигать экраном при первом обрыве.");
                    handler.postDelayed(hidConnectedStableTask, HID_CONNECTED_STABLE_MS);
                }
            } else {
                log("HID-пульт подключён (VID:PID 054c:0c99).");
                if (!pairingRecoveryActive) pairingRecoveryRequested = false;
                recoveryRequired = false;
                updateNotification(false);
                scheduleInitialGattIfNeeded();
            }
        } else {
            handler.removeCallbacks(hidConnectedStableTask);
            hidStableCheckPending = false;
            recoveryRequired = true;
            if (!recoveryVisible) {
                showRecoveryOverlay("Пульт не подключён как HID-устройство (" +
                        pendingHidCheckReason + ").");
            } else {
                log("HID всё ещё отсутствует; экран сопряжения уже открыт.");
            }
            if (!pairingRecoveryActive) {
                pairingRecoveryRequested = true;
                beginPairingRecovery();
            }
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
    private final Runnable pollTask = () -> handleIntervalDue("Handler elapsedRealtime");
    private final Runnable initialConnectTask = this::connectToRemote;
    private final Runnable intervalRetryTask = () -> {
        intervalRetryScheduled = false;
        if (!intervalCycleActive) return;
        if (gatt != null && batteryCharacteristic != null && !connectionInProgress) {
            log("Немедленный повтор: GATT ещё подключён, повторяю READ 0x2A19.");
            readBattery();
        } else {
            log("Немедленный повтор: GATT отсутствует, создаю одну новую LE-сессию.");
            connectToRemote(true);
        }
    };

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();

            if (Intent.ACTION_SCREEN_ON.equals(action) ||
                    Intent.ACTION_USER_PRESENT.equals(action)) {
                handler.post(() -> handleIntervalDue("screen wake"));
                return;
            }

            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_ON) {
                    scheduleHidStateCheck("Bluetooth STATE_ON", 1000L);
                }
                if (state == BluetoothAdapter.STATE_ON && gatt == null &&
                        !connectionInProgress && !gattAttempted &&
                        !pairingRecoveryRequested && !pairingRecoveryActive) {
                    log("Bluetooth включён; выполняю единственную начальную GATT-попытку.");
                    handler.removeCallbacks(initialConnectTask);
                    handler.postDelayed(initialConnectTask, 1500L);
                } else if (state == BluetoothAdapter.STATE_TURNING_OFF ||
                        state == BluetoothAdapter.STATE_OFF) {
                    handler.removeCallbacks(initialConnectTask);
                    batteryCharacteristic = null;
                    lastGattErrorStatus = -1;
                    lastGattErrorReason = "Bluetooth выключен во время мониторинга";
                    timerPrefs.edit().putBoolean(PREF_FAILURE_PENDING, true).apply();
                    closeGattClientOnly();
                    log("Bluetooth выключается/выключен; GATT-клиент закрыт. 30-минутный срок не сбрасываю.");
                    if (intervalCycleActive) {
                        handleGattAttemptFailure(lastGattErrorReason, -1);
                    }
                    scheduleHidStateCheck("Bluetooth STATE_OFF", 500L);
                }
                return;
            }

            if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (device == null) return;
                try {
                    String targetMac = timerPrefs == null
                            ? REMOTE_MAC
                            : timerPrefs.getString(PREF_PAIRING_REMOTE_MAC, REMOTE_MAC);
                    if (!targetMac.equalsIgnoreCase(device.getAddress())) return;
                    int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE,
                            BluetoothAdapter.ERROR);
                    scheduleHidStateCheck("bond state changed", 1000L);
                    if (pairingRecoveryActive) {
                        handlePairingBondState(state);
                    } else if (state == BluetoothDevice.BOND_BONDED) {
                        log("Пульт уже сопряжён; запускаю одну контрольную GATT-попытку.");
                        handler.removeCallbacks(initialConnectTask);
                        if (!gattAttempted) {
                            handler.postDelayed(initialConnectTask, 1500L);
                        }
                    }
                } catch (SecurityException e) {
                    log("Не удалось обработать событие сопряжения: " + e);
                }
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        createNotificationChannels();
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        alarmManager = (AlarmManager) getSystemService(ALARM_SERVICE);
        timerPrefs = getSharedPreferences(TIMER_PREFS, MODE_PRIVATE);

        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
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

        log("Сервис запущен. HID-контроль независим; таймер GATT использует elapsedRealtime с учётом сна.");
        log("Контроль каждые " + POLL_INTERVAL_MS / 60000L +
                " минут: Battery READ + HID Exit Suspend; Report Map читается один раз за загрузку Android.");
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
        if (action == null) {
            pairingRecoveryRequested = true;
            log("Первый запуск сервиса после старта Android: сначала проверю HID и при необходимости перепривяжу пульт.");
        }
        if (ACTION_INTERVAL_DUE.equals(action)) {
            handleIntervalDue("AlarmManager (ELAPSED_REALTIME)");
        } else {
            ensureIntervalDeadline();
        }
        if (ACTION_INTERVAL_DUE.equals(action)) {
            // Deadline handler above already performed the due check.
        } else if (ACTION_SHOW_RECOVERY.equals(action)) {
            scheduleHidStateCheck("notification action", 0L);
        } else if (ACTION_RETRY.equals(action)) {
            retryFromUserAction();
        } else if (!pairingRecoveryRequested && gatt == null && !connectionInProgress) {
            connectToRemote();
        }

        // Magisk service.sh starts this service in late_start after boot_completed.
        // Check real HID presence immediately; do not wait for GATT timeouts/retries.
        scheduleHidStateCheck("service startup", 900L);
        return START_STICKY;
    }

    private void scheduleInitialGattIfNeeded() {
        if (!pairingRecoveryActive && gatt == null &&
                !connectionInProgress && !gattAttempted) {
            handler.removeCallbacks(initialConnectTask);
            handler.postDelayed(initialConnectTask, 1500L);
            log("HID уже присутствует после старта системы; запускаю начальную GATT-диагностику.");
        }
    }

    private void connectToRemote() {
        connectToRemote(false);
    }

    private void connectToRemote(boolean intervalRecovery) {
        if (gatt != null || connectionInProgress) return;
        if (!intervalRecovery && gattAttempted) {
            log("Стартовая GATT-попытка уже использована; до первого 30-минутного срока автоповтор запрещён.");
            return;
        }
        if (intervalRecovery) {
            if (!intervalCycleActive) return;
            if (intervalCycleAttempts >= MAX_INTERVAL_CYCLE_ATTEMPTS) {
                failIntervalCycle(lastGattErrorReason, lastGattErrorStatus);
                return;
            }
            intervalCycleAttempts++;
            intervalConnectPendingRead = true;
        }

        try {
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                if (intervalRecovery) {
                    intervalConnectPendingRead = false;
                    handleGattAttemptFailure("Bluetooth выключен или адаптер недоступен во время контрольной попытки", -1);
                } else {
                    log("Bluetooth пока недоступен/выключен; ожидаю системное событие STATE_ON.");
                }
                return;
            }

            BluetoothDevice remote = adapter.getRemoteDevice(REMOTE_MAC);
            if (remote.getBondState() != BluetoothDevice.BOND_BONDED) {
                intervalConnectPendingRead = false;
                handleGattAttemptFailure("Пульт сейчас не сопряжён с телевизором", -1);
                return;
            }

            gattAttempted = true;
            connectionInProgress = true;
            if (intervalRecovery) {
                log("Контрольная LE-попытка " + intervalCycleAttempts + "/" +
                        MAX_INTERVAL_CYCLE_ATTEMPTS + " к ранее сопряжённому пульту " + REMOTE_MAC + ".");
            } else {
                log("Единственная стартовая LE-попытка к ранее сопряжённому пульту " + REMOTE_MAC +
                        ". До первого 30-минутного срока автопереподключений не будет.");
            }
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
            intervalConnectPendingRead = false;
            handleGattAttemptFailure("BLUETOOTH_CONNECT не выдан: " + e.getClass().getSimpleName(), -1);
        } catch (IllegalArgumentException e) {
            connectionInProgress = false;
            intervalConnectPendingRead = false;
            handleGattAttemptFailure("Некорректный адрес сопряжённого устройства", -1);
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
                    finishGattSession("GATT отключён, status=" + status, status);
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt source, int status) {
            handler.post(() -> {
                if (source != gatt) return;
                handler.removeCallbacks(phaseTimeoutTask);
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    finishGattSession("ошибка обнаружения GATT-сервисов, status=" + status, status);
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
            routeCharacteristicRead(source, characteristic, value, status);
        }

        @Override public void onCharacteristicRead(BluetoothGatt source,
                BluetoothGattCharacteristic characteristic, byte[] value, int status) {
            routeCharacteristicRead(source, characteristic, value, status);
        }

        @Override public void onCharacteristicWrite(BluetoothGatt source,
                BluetoothGattCharacteristic characteristic, int status) {
            if (characteristic == null ||
                    !HID_CONTROL_POINT.equals(characteristic.getUuid())) return;
            handler.post(() -> {
                if (source != gatt || !hidProbeActive || !hidControlPointWritePending) return;
                hidControlPointWritePending = false;
                handler.removeCallbacks(hidControlPointCallbackTimeoutTask);
                log("HID Control Point Exit Suspend write callback: status=" + status +
                        " (0x" + String.format(Locale.US, "%02X", status) + ").");
                continueHidKeepaliveProbe();
            });
        }

        @Override public void onDescriptorRead(BluetoothGatt source,
                BluetoothGattDescriptor descriptor, int status) {
            byte[] value = descriptor == null ? null : descriptor.getValue();
            handleHidReportReferenceRead(source, descriptor, value, status);
        }

        @Override public void onDescriptorRead(BluetoothGatt source,
                BluetoothGattDescriptor descriptor, int status, byte[] value) {
            handleHidReportReferenceRead(source, descriptor, value, status);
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
                    lastGattErrorStatus = -1;
                    lastGattErrorReason = "";
                    timerPrefs.edit()
                            .putBoolean(PREF_FAILURE_PENDING, false)
                            .putBoolean(PREF_FAILURE_ELIGIBLE, false)
                            .putBoolean(PREF_FAILURE_DISMISSED, false)
                            .apply();
                    hideGattFailureOverlay();
                    beginHidKeepaliveProbe();
                } else {
                    handleGattAttemptFailure("READ 0x2A19 вернул нестандартное значение " + level, -1);
                }
            } else {
                handleGattAttemptFailure(
                        "READ 0x2A19 завершился ошибкой, GATT status=" + status, status);
            }
        });
    }

    private void routeCharacteristicRead(BluetoothGatt source,
            BluetoothGattCharacteristic characteristic, byte[] value, int status) {
        if (characteristic != null && HID_REPORT_MAP.equals(characteristic.getUuid())) {
            handleHidReportMapRead(source, characteristic, value, status);
        } else {
            handleBatteryRead(source, characteristic, value, status);
        }
    }

    /**
     * Run Exit Suspend after every successful 30-minute battery read.
     * HID Report Map and Output Report Reference are captured only once per boot.
     * Exit Suspend is a protocol command, not a keypress or synthetic HID Input.
     */
    private void beginHidKeepaliveProbe() {
        if (hidProbeActive) return;
        if (gatt == null) {
            log("HID probe пропущен: GATT-клиент отсутствует.");
            if (intervalCycleActive) completeIntervalCycle();
            return;
        }
        BluetoothGattService hidService = gatt.getService(HID_SERVICE);
        if (hidService == null) {
            log("HID Service 0x1812 не найдена в этом GATT-сеансе; дополнительный HID probe пропущен.");
            if (intervalCycleActive) completeIntervalCycle();
            return;
        }

        hidProbeActive = true;
        hidProbeReadReportMap = shouldReadHidReportMapThisBoot();
        handler.removeCallbacks(hidProbeTimeoutTask);
        handler.postDelayed(hidProbeTimeoutTask, HID_PROBE_TIMEOUT_MS);

        if (!hidProbeReadReportMap) {
            log("HID Report Map уже запрашивалась в этой загрузке Android; повторно её не читаю.");
        }

        BluetoothGattCharacteristic controlPoint =
                hidService.getCharacteristic(HID_CONTROL_POINT);
        if (controlPoint != null) {
            int properties = controlPoint.getProperties();
            boolean writeNoResponse =
                    (properties & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
            boolean writeWithResponse =
                    (properties & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0;
            if (writeNoResponse || writeWithResponse) {
                try {
                    controlPoint.setWriteType(writeNoResponse
                            ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                            : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                    controlPoint.setValue(new byte[] { HID_EXIT_SUSPEND });
                    boolean started = gatt.writeCharacteristic(controlPoint);
                    if (started) {
                        hidControlPointWritePending = true;
                        log("Отправлен HID Control Point 0x2A4C: Exit Suspend (01). " +
                                "Это стандартная команда пробуждения HID, не нажатие кнопки.");
                        handler.removeCallbacks(hidControlPointCallbackTimeoutTask);
                        handler.postDelayed(hidControlPointCallbackTimeoutTask,
                                HID_CONTROL_POINT_CALLBACK_TIMEOUT_MS);
                        return;
                    }
                    log("Android не принял HID Control Point Exit Suspend.");
                } catch (Exception e) {
                    log("HID Control Point Exit Suspend не отправлен: " +
                            e.getClass().getSimpleName() + " — " + e.getMessage());
                }
            } else {
                log("HID Control Point 0x2A4C найден, но не имеет свойства WRITE.");
            }
        } else {
            log("HID Control Point 0x2A4C отсутствует.");
        }
        continueHidKeepaliveProbe();
    }

    private void continueHidKeepaliveProbe() {
        if (!hidProbeActive) return;
        if (hidProbeReadReportMap) {
            readHidReportMap();
        } else {
            finishHidProbe();
        }
    }

    private String currentBootIdentity() {
        try (BufferedReader reader = new BufferedReader(
                new FileReader("/proc/sys/kernel/random/boot_id"))) {
            String id = reader.readLine();
            if (id != null && !id.trim().isEmpty()) return "boot-id:" + id.trim();
        } catch (Exception ignored) {
            // Fall back to Android's monotonically increasing boot counter below.
        }
        int count = currentBootCount();
        return count >= 0 ? "boot-count:" + count : null;
    }

    private boolean shouldReadHidReportMapThisBoot() {
        if (hidReportMapAttemptedThisProcess) return false;
        String bootId = currentBootIdentity();
        if (bootId == null) {
            log("Не удалось определить ID загрузки; ограничу чтение Report Map одним запросом за время жизни сервиса.");
            return true;
        }
        String saved = timerPrefs == null ? "" :
                timerPrefs.getString(PREF_HID_REPORT_MAP_BOOT_ID, "");
        return !bootId.equals(saved);
    }

    private void markHidReportMapAttemptedThisBoot() {
        hidReportMapAttemptedThisProcess = true;
        String bootId = currentBootIdentity();
        if (bootId != null && timerPrefs != null) {
            timerPrefs.edit().putString(PREF_HID_REPORT_MAP_BOOT_ID, bootId).apply();
        }
    }

    private void readHidReportMap() {
        if (!hidProbeActive || gatt == null) return;
        if (!hidProbeReadReportMap) {
            finishHidProbe();
            return;
        }
        // Persist the attempt before starting the ATT operation, so service restarts
        // cannot repeatedly query the same map during this Android boot.
        markHidReportMapAttemptedThisBoot();

        BluetoothGattService hidService = gatt.getService(HID_SERVICE);
        BluetoothGattCharacteristic reportMap = hidService == null
                ? null : hidService.getCharacteristic(HID_REPORT_MAP);
        if (reportMap == null ||
                (reportMap.getProperties() & BluetoothGattCharacteristic.PROPERTY_READ) == 0) {
            String reason = "HID Report Map 0x2A4B отсутствует или не поддерживает READ.";
            log(reason);
            saveHidReportMapText(reason + "\n");
            readHidOutputReportReference();
            return;
        }

        pendingHidReportMapRead = reportMap;
        try {
            if (gatt.readCharacteristic(reportMap)) {
                log("Отправлен privileged GATT READ HID Report Map 0x2A4B; результат сохраню в hid-report-map.txt.");
            } else {
                pendingHidReportMapRead = null;
                String reason = "Android не принял READ HID Report Map 0x2A4B.";
                log(reason);
                saveHidReportMapText(reason + "\n");
                readHidOutputReportReference();
            }
        } catch (Exception e) {
            pendingHidReportMapRead = null;
            String reason = "READ HID Report Map exception: " +
                    e.getClass().getSimpleName() + " — " + e.getMessage();
            log(reason);
            saveHidReportMapText(reason + "\n");
            readHidOutputReportReference();
        }
    }

    private void handleHidReportMapRead(BluetoothGatt source,
            BluetoothGattCharacteristic characteristic, byte[] value, int status) {
        byte[] copy = value == null ? null : value.clone();
        handler.post(() -> {
            if (source != gatt || !hidProbeActive ||
                    characteristic != pendingHidReportMapRead) return;
            pendingHidReportMapRead = null;
            if (status == BluetoothGatt.GATT_SUCCESS && copy != null && copy.length > 0) {
                int limit = Math.min(copy.length, 256);
                StringBuilder hex = new StringBuilder(limit * 3);
                for (int i = 0; i < limit; i++) {
                    if (i > 0) hex.append(' ');
                    hex.append(String.format(Locale.US, "%02X", copy[i] & 0xFF));
                }
                log("HID Report Map READ OK: " + copy.length + " bytes; HEX=" + hex +
                        (copy.length > limit ? " … (подробная карта сохранена в файле)" : ""));
                saveHidReportMap(copy);
            } else {
                String reason = "HID Report Map READ error: status=" + status +
                        " (0x" + String.format(Locale.US, "%02X", status) + ").";
                log(reason);
                saveHidReportMapText(reason + "\n");
            }
            readHidOutputReportReference();
        });
    }

    private void readHidOutputReportReference() {
        if (!hidProbeActive || gatt == null) return;
        BluetoothGattService hidService = gatt.getService(HID_SERVICE);
        BluetoothGattDescriptor reportReference = null;
        BluetoothGattCharacteristic writableReport = null;
        if (hidService != null) {
            for (BluetoothGattCharacteristic candidate : hidService.getCharacteristics()) {
                if (!HID_REPORT.equals(candidate.getUuid())) continue;
                int properties = candidate.getProperties();
                if ((properties & (BluetoothGattCharacteristic.PROPERTY_WRITE |
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) == 0) continue;
                writableReport = candidate;
                reportReference = candidate.getDescriptor(HID_REPORT_REFERENCE);
                break;
            }
        }

        if (writableReport == null) {
            log("Writable HID Report 0x2A4D не найден; Output Report не отправляю.");
            finishHidProbe();
            return;
        }
        log("Найден writable HID Report 0x2A4D, instanceId=0x" +
                String.format(Locale.US, "%04X", writableReport.getInstanceId()) +
                ", properties=0x" + String.format(Locale.US, "%02X", writableReport.getProperties()) + ".");
        if (reportReference == null) {
            log("У writable HID Report нет дескриптора Report Reference 0x2908; " +
                    "формат Output Report пока не установлен, запись запрещена.");
            finishHidProbe();
            return;
        }

        pendingHidReportReferenceRead = reportReference;
        try {
            if (gatt.readDescriptor(reportReference)) {
                log("Отправлен READ Report Reference 0x2908 для writable HID Report.");
            } else {
                pendingHidReportReferenceRead = null;
                log("Android не принял READ Report Reference 0x2908.");
                finishHidProbe();
            }
        } catch (Exception e) {
            pendingHidReportReferenceRead = null;
            log("READ Report Reference завершился исключением: " +
                    e.getClass().getSimpleName() + " — " + e.getMessage());
            finishHidProbe();
        }
    }

    private void handleHidReportReferenceRead(BluetoothGatt source,
            BluetoothGattDescriptor descriptor, byte[] value, int status) {
        byte[] copy = value == null ? null : value.clone();
        handler.post(() -> {
            if (source != gatt || !hidProbeActive ||
                    descriptor != pendingHidReportReferenceRead) return;
            pendingHidReportReferenceRead = null;
            if (status == BluetoothGatt.GATT_SUCCESS && copy != null && copy.length >= 2) {
                int reportId = copy[0] & 0xFF;
                int reportType = copy[1] & 0xFF;
                String type = reportType == 1 ? "Input" :
                        reportType == 2 ? "Output" :
                        reportType == 3 ? "Feature" : "unknown";
                String detail = "HID Report Reference 0x2908: reportId=" + reportId +
                        ", reportType=" + reportType + " (" + type + "), raw=" +
                        String.format(Locale.US, "%02X %02X", copy[0] & 0xFF, copy[1] & 0xFF) + ".";
                log(detail);
                appendHidReportMapDetails(detail + "\n");
            } else {
                String detail = "READ Report Reference error: status=" + status +
                        ", bytes=" + (copy == null ? 0 : copy.length) + ".";
                log(detail);
                appendHidReportMapDetails(detail + "\n");
            }
            log("HID Output Report не записываю до анализа Report Map: неизвестные байты могут изменить состояние пульта.");
            finishHidProbe();
        });
    }

    private void saveHidReportMap(byte[] map) {
        if (map == null) return;
        StringBuilder hex = new StringBuilder(map.length * 3);
        for (int i = 0; i < map.length; i++) {
            if (i > 0) hex.append(' ');
            hex.append(String.format(Locale.US, "%02X", map[i] & 0xFF));
        }
        String timestamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date());
        String content = "Sony VRC 001 HID Report Map\n" +
                "Captured: " + timestamp + "\n" +
                "Remote: " + REMOTE_MAC + "\n" +
                "Characteristic: 0x2A4B\n" +
                "Length: " + map.length + " bytes\n" +
                "HEX:\n" + hex + "\n";
        saveHidReportMapText(content);
        try {
            File raw = new File(getFilesDir(), "hid-report-map.bin");
            try (FileOutputStream stream = new FileOutputStream(raw, false)) {
                stream.write(map);
            }
            log("Полная HID Report Map сохранена: raw=" + raw.getAbsolutePath() + ".");
        } catch (Exception e) {
            log("Не удалось сохранить бинарную HID Report Map: " + e.getClass().getSimpleName());
        }
    }

    private void saveHidReportMapText(String content) {
        try {
            File file = new File(getFilesDir(), "hid-report-map.txt");
            try (FileOutputStream stream = new FileOutputStream(file, false)) {
                stream.write(content.getBytes(StandardCharsets.UTF_8));
            }
            log("Файл HID Report Map: " + file.getAbsolutePath() + ".");
        } catch (Exception e) {
            log("Не удалось сохранить HID Report Map TXT: " + e.getClass().getSimpleName());
        }
    }

    private void appendHidReportMapDetails(String content) {
        try {
            File file = new File(getFilesDir(), "hid-report-map.txt");
            try (FileOutputStream stream = new FileOutputStream(file, true)) {
                stream.write(content.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            log("Не удалось добавить Report Reference в TXT: " + e.getClass().getSimpleName());
        }
    }

    private void finishHidProbe() {
        handler.removeCallbacks(hidProbeTimeoutTask);
        handler.removeCallbacks(hidControlPointCallbackTimeoutTask);
        hidProbeActive = false;
        hidControlPointWritePending = false;
        pendingHidReportMapRead = null;
        pendingHidReportReferenceRead = null;
        hidProbeReadReportMap = false;
        if (intervalCycleActive) {
            log("Дополнительный HID probe завершён; следующий 30-минутный цикл назначен.");
            completeIntervalCycle();
        }
    }

    private void readBattery() {
        if (readInFlight) return;
        if (gatt == null || batteryCharacteristic == null) {
            if (intervalCycleActive) {
                handleGattAttemptFailure("Нельзя прочитать батарею: GATT или характеристика отсутствует", -1);
            }
            return;
        }

        if (intervalCycleActive && !intervalConnectPendingRead) {
            intervalCycleAttempts++;
        }
        intervalConnectPendingRead = false;

        try {
            readInFlight = gatt.readCharacteristic(batteryCharacteristic);
            if (readInFlight) {
                handler.removeCallbacks(readTimeoutTask);
                handler.postDelayed(readTimeoutTask, 30_000L);
                log("Отправлен штатный GATT READ 0x2A19" +
                        (intervalCycleActive ? " (попытка " + intervalCycleAttempts +
                                "/" + MAX_INTERVAL_CYCLE_ATTEMPTS + ")." : " (стартовый запрос)."));
            } else {
                handleGattAttemptFailure("Android не принял READ 0x2A19", -1);
            }
        } catch (SecurityException e) {
            readInFlight = false;
            handleGattAttemptFailure(
                    "READ запрещён системой: " + e.getClass().getSimpleName(), -1);
        }
    }

    private void handleGattAttemptFailure(String reason, int status) {
        lastGattErrorStatus = status;
        lastGattErrorReason = reason;
        timerPrefs.edit().putBoolean(PREF_FAILURE_PENDING, true).apply();
        log(reason + (status >= 0
                ? " (GATT status=" + status + ", 0x" +
                        String.format(Locale.US, "%02X", status) + ")."
                : "."));
        if (intervalCycleActive) {
            scheduleIntervalRetry();
        } else {
            log("Это стартовая GATT-сессия: не переподключаюсь немедленно; контрольная попытка будет только по первому 30-минутному сроку.");
        }
    }

    private void scheduleIntervalRetry() {
        if (!intervalCycleActive) return;
        if (intervalCycleAttempts >= MAX_INTERVAL_CYCLE_ATTEMPTS) {
            failIntervalCycle(lastGattErrorReason, lastGattErrorStatus);
            return;
        }
        if (intervalRetryScheduled) return;
        intervalRetryScheduled = true;
        log("Повторяю GATT немедленно один раз после сбоя текущего 30-минутного контроля.");
        handler.postDelayed(intervalRetryTask, 500L);
    }

    private void completeIntervalCycle() {
        intervalCycleActive = false;
        intervalRetryScheduled = false;
        intervalConnectPendingRead = false;
        intervalCycleAttempts = 0;
        handler.removeCallbacks(intervalRetryTask);
        log("Контрольный GATT READ успешен; следующий цикл через 30 минут.");
        scheduleNextRead();
    }

    private void failIntervalCycle(String reason, int status) {
        intervalCycleActive = false;
        intervalRetryScheduled = false;
        intervalConnectPendingRead = false;
        handler.removeCallbacks(intervalRetryTask);
        lastGattErrorStatus = status;
        lastGattErrorReason = reason;
        timerPrefs.edit()
                .putBoolean(PREF_FAILURE_PENDING, true)
                .putBoolean(PREF_FAILURE_ELIGIBLE, true)
                .putBoolean(PREF_FAILURE_DISMISSED, false)
                .apply();
        log("Обе попытки контрольного GATT-цикла не удались. " + reason +
                (status >= 0 ? " (status=" + status + ")." : "."));
        scheduleIntervalDeadline(SystemClock.elapsedRealtime() + POLL_INTERVAL_MS,
                "следующий контроль после ошибки");
        showGattFailureOverlay();
    }

    private void scheduleNextRead() {
        scheduleIntervalDeadline(SystemClock.elapsedRealtime() + POLL_INTERVAL_MS,
                "после завершения READ 0x2A19");
    }

    private int currentBootCount() {
        try {
            return Settings.Global.getInt(getContentResolver(), "boot_count", -1);
        } catch (Exception e) {
            log("Не удалось прочитать boot_count: " + e.getClass().getSimpleName());
            return -1;
        }
    }

    private void ensureIntervalDeadline() {
        if (timerPrefs == null) return;
        long now = SystemClock.elapsedRealtime();
        long savedDue = timerPrefs.getLong(PREF_DUE_ELAPSED, 0L);
        int bootCount = currentBootCount();
        int savedBoot = timerPrefs.getInt(PREF_BOOT_COUNT, -1);
        boolean rebooted = bootCount >= 0 && savedBoot >= 0 && bootCount != savedBoot;

        if (rebooted) {
            if (timerPrefs.getBoolean(PREF_FAILURE_PENDING, false)) {
                timerPrefs.edit()
                        .putBoolean(PREF_FAILURE_PENDING, false)
                        .putBoolean(PREF_FAILURE_ELIGIBLE, false)
                        .putBoolean(PREF_FAILURE_DISMISSED, false)
                        .apply();
            }
            scheduleIntervalDeadline(now + POLL_INTERVAL_MS,
                    "после перезагрузки Android");
            return;
        }
        if (savedDue <= 0L) {
            if (timerPrefs.getBoolean(PREF_FAILURE_PENDING, false)) {
                log("Предыдущая GATT-ошибка уже зафиксирована; новый таймер начнётся только после ручного повтора.");
                return;
            }
            scheduleIntervalDeadline(now + POLL_INTERVAL_MS, "первый запуск сервиса");
            return;
        }

        nextIntervalDeadlineElapsed = savedDue;
        if (bootCount >= 0) timerPrefs.edit().putInt(PREF_BOOT_COUNT, bootCount).apply();

        if (savedDue <= now) {
            log("Восстановленный срок GATT уже наступил после сна/перезапуска процесса.");
            handler.removeCallbacks(pollTask);
            handler.post(pollTask);
        } else {
            armIntervalDeadline(savedDue);
            log("Восстановлен остаток таймера GATT: " +
                    Math.max(0L, (savedDue - now) / 1000L) + " секунд.");
        }
    }

    private PendingIntent intervalAlarmPendingIntent() {
        Intent alarmIntent = new Intent(this, IntervalAlarmReceiver.class);
        alarmIntent.setAction(ACTION_INTERVAL_DUE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(this, INTERVAL_ALARM_REQUEST, alarmIntent, flags);
    }

    private void scheduleIntervalDeadline(long dueElapsed, String reason) {
        nextIntervalDeadlineElapsed = dueElapsed;
        int bootCount = currentBootCount();
        SharedPreferences.Editor editor = timerPrefs.edit()
                .putLong(PREF_DUE_ELAPSED, dueElapsed);
        if (bootCount >= 0) editor.putInt(PREF_BOOT_COUNT, bootCount);
        editor.apply();

        handler.removeCallbacks(pollTask);
        armIntervalDeadline(dueElapsed);
        log("Таймер GATT назначен на +" +
                Math.max(0L, (dueElapsed - SystemClock.elapsedRealtime()) / 60000L) +
                " мин (" + reason + ", elapsedRealtime=" + dueElapsed + ").");
    }

    private void armIntervalDeadline(long dueElapsed) {
        long delay = Math.max(0L, dueElapsed - SystemClock.elapsedRealtime());
        handler.removeCallbacks(pollTask);
        handler.postDelayed(pollTask, delay);

        if (alarmManager != null) {
            try {
                // Non-wakeup alarm: counts deep sleep, but never wakes the TV.
                alarmManager.set(AlarmManager.ELAPSED_REALTIME, dueElapsed,
                        intervalAlarmPendingIntent());
            } catch (Exception e) {
                log("Не удалось назначить non-wakeup AlarmManager: " + e);
            }
        }
    }

    private void handleIntervalDue(String source) {
        long now = SystemClock.elapsedRealtime();
        if (pairingRecoveryRequested || pairingRecoveryActive) {
            log("Контрольный GATT-срок перенесён: сейчас выполняется повторное BLE-сопряжение.");
            scheduleIntervalDeadline(now + POLL_INTERVAL_MS, "после завершения pairing recovery");
            return;
        }
        long due = timerPrefs == null ? 0L :
                timerPrefs.getLong(PREF_DUE_ELAPSED, nextIntervalDeadlineElapsed);

        if (due <= 0L) {
            if (intervalCycleActive) {
                log("Контрольный GATT-цикл уже выполняется; повторный сигнал таймера игнорирую.");
            } else {
                ensureIntervalDeadline();
            }
            return;
        }
        if (now < due) {
            armIntervalDeadline(due);
            return;
        }

        if (alarmManager != null) {
            try { alarmManager.cancel(intervalAlarmPendingIntent()); }
            catch (Exception e) { log("Не удалось снять просроченный AlarmManager: " + e); }
        }
        log("Наступил 30-минутный контроль GATT (источник: " + source +
                ", просрочка=" + (now - due) / 1000L + " сек).");

        timerPrefs.edit()
                .putLong(PREF_DUE_ELAPSED, 0L)
                .putBoolean(PREF_FAILURE_DISMISSED, false)
                .putBoolean(PREF_FAILURE_ELIGIBLE, false)
                .apply();
        nextIntervalDeadlineElapsed = 0L;
        intervalCycleActive = true;
        intervalCycleAttempts = 0;
        intervalConnectPendingRead = false;
        intervalRetryScheduled = false;

        if (gatt != null && batteryCharacteristic != null) {
            log("GATT-клиент подключён; выполняю контрольный READ.");
            readBattery();
        } else {
            log("GATT к контрольному сроку отсутствует; запускаю LE-попытку восстановления.");
            connectToRemote(true);
        }
    }

    private boolean isIntervalDeadlineReached() {
        long due = timerPrefs == null ? 0L : timerPrefs.getLong(PREF_DUE_ELAPSED, 0L);
        return due > 0L && SystemClock.elapsedRealtime() >= due;
    }

    private void showGattFailureOverlay() {
        if (failureOverlayVisible ||
                !timerPrefs.getBoolean(PREF_FAILURE_ELIGIBLE, false) ||
                timerPrefs.getBoolean(PREF_FAILURE_DISMISSED, false)) return;
        if (recoveryVisible) {
            log("GATT-диагностику откладываю: сейчас показана инструкция сопряжения; не накладываю второе окно.");
            return;
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            log("Не могу показать окно GATT-ошибки: отсутствует SYSTEM_ALERT_WINDOW.");
            return;
        }

        try {
            FrameLayout root = new FrameLayout(this);
            root.setBackgroundColor(Color.rgb(8, 12, 19));
            root.setFocusable(true);
            root.setFocusableInTouchMode(true);

            LinearLayout panel = new LinearLayout(this);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setGravity(Gravity.CENTER);
            panel.setPadding(dp(42), dp(34), dp(42), dp(34));
            GradientDrawable panelBg = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[] { Color.rgb(32, 43, 57), Color.rgb(18, 26, 37) });
            panelBg.setCornerRadius(dp(26));
            panelBg.setStroke(dp(1), Color.rgb(94, 111, 130));
            panel.setBackground(panelBg);

            FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(
                    dp(760), WindowManager.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            root.addView(panel, panelParams);

            TextView eyebrow = textView("BLUETOOTH  ·  ДИАГНОСТИКА", 14,
                    Color.rgb(190, 201, 213), true);
            panel.addView(eyebrow, wrapCenter());

            TextView title = textView("Не удалось удержать BLE-соединение", 29,
                    Color.WHITE, true);
            LinearLayout.LayoutParams titleParams = wrapCenter();
            titleParams.topMargin = dp(20);
            panel.addView(title, titleParams);

            TextView description = textView(
                    "Дополнительное GATT-соединение с пультом потеряно или не установлено. " +
                    "Сам пульт при этом может продолжать работать через Android HID.",
                    18, Color.rgb(219, 225, 233), false);
            description.setLineSpacing(dp(4), 1.0f);
            LinearLayout.LayoutParams descriptionParams = wrapCenter();
            descriptionParams.topMargin = dp(18);
            panel.addView(description, descriptionParams);

            String code = lastGattErrorStatus >= 0
                    ? String.format(Locale.US, "GATT status: %d (0x%02X)",
                            lastGattErrorStatus, lastGattErrorStatus)
                    : "Код: APP_TIMEOUT / GATT недоступен";
            TextView codeView = textView(code, 20, Color.rgb(230, 205, 157), true);
            LinearLayout.LayoutParams codeParams = wrapCenter();
            codeParams.topMargin = dp(24);
            panel.addView(codeView, codeParams);

            TextView reasonView = textView(lastGattErrorReason, 15,
                    Color.rgb(184, 197, 211), false);
            LinearLayout.LayoutParams reasonParams = wrapCenter();
            reasonParams.topMargin = dp(8);
            panel.addView(reasonView, reasonParams);

            TextView closeHint = textView("Нажмите BACK на пульте, чтобы закрыть это сообщение.",
                    16, Color.WHITE, true);
            LinearLayout.LayoutParams hintParams = wrapCenter();
            hintParams.topMargin = dp(28);
            panel.addView(closeHint, hintParams);

            root.setOnKeyListener((view, keyCode, event) -> {
                if (keyCode == KeyEvent.KEYCODE_BACK &&
                        event.getAction() == KeyEvent.ACTION_UP) {
                    timerPrefs.edit().putBoolean(PREF_FAILURE_DISMISSED, true).apply();
                    hideGattFailureOverlay();
                    log("Пользователь закрыл окно GATT-ошибки кнопкой BACK.");
                    return true;
                }
                return false;
            });

            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN |
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.OPAQUE);
            params.gravity = Gravity.CENTER;
            params.setTitle("BLE connection diagnostic");

            windowManager.addView(root, params);
            failureOverlay = root;
            failureOverlayVisible = true;
            root.requestFocus();
            log("Показано постоянное окно GATT-ошибки; закрытие только кнопкой BACK.");
        } catch (Exception e) {
            log("Не удалось создать окно GATT-ошибки: " + e);
        }
    }

    private void hideGattFailureOverlay() {
        if (failureOverlay != null && windowManager != null) {
            try {
                windowManager.removeViewImmediate(failureOverlay);
            } catch (Exception e) {
                log("Ошибка закрытия окна GATT-ошибки: " + e);
            }
        }
        failureOverlay = null;
        failureOverlayVisible = false;
    }

    private void finishGattSession(String reason) {
        finishGattSession(reason, -1);
    }

    private void finishGattSession(String reason, int status) {
        handler.removeCallbacks(phaseTimeoutTask);
        handler.removeCallbacks(readTimeoutTask);
        handler.removeCallbacks(hidProbeTimeoutTask);
        handler.removeCallbacks(hidControlPointCallbackTimeoutTask);
        hidProbeActive = false;
        hidControlPointWritePending = false;
        pendingHidReportMapRead = null;
        pendingHidReportReferenceRead = null;
        batteryCharacteristic = null;
        readInFlight = false;
        intervalConnectPendingRead = false;
        closeGattClientOnly();
        handleGattAttemptFailure(reason, status);
    }

    private void beginPairingRecovery() {
        if (pairingRecoveryActive || !pairingRecoveryRequested) return;
        if (isRemoteInputConnected()) {
            pairingRecoveryRequested = false;
            log("HID уже подключён; повторное сопряжение не требуется.");
            return;
        }

        pairingRecoveryActive = true;
        pairingAttemptCount = 0;
        hidReconnectAttemptCount = 0;
        pairingRemovalPending = false;
        pairingAttemptInFlight = false;
        gattAttempted = false;
        handler.removeCallbacks(initialConnectTask);
        terminateGattForPairingRecovery();
        pairingCleanupAttempts = 0;
        log("Запущено восстановление HID: сохраняю существующее сопряжение и не удаляю bond при потере связи.");
        BluetoothDevice staleRemote = getPairingRemote();
        if (staleRemote != null) {
            try {
                int state = staleRemote.getBondState();
                log("Состояние сохранённого bond перед восстановлением: " + state +
                        " (12=BONDED, 11=BONDING, 10=NONE).");
            } catch (SecurityException e) {
                log("Не удалось проверить сохранённый bond: " + e);
            }
        }
        preparePairingAttempt();
    }

    private BluetoothDevice getPairingRemote() {
        try {
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("Bluetooth выключен/недоступен; цикл сопряжения ждёт STATE_ON.");
                return null;
            }
            String mac = timerPrefs.getString(PREF_PAIRING_REMOTE_MAC, REMOTE_MAC);
            BluetoothDevice remote = adapter.getRemoteDevice(mac);
            // Keep the address before removeBond clears the bond database entry.
            timerPrefs.edit().putString(PREF_PAIRING_REMOTE_MAC, remote.getAddress()).apply();
            return remote;
        } catch (SecurityException e) {
            log("Нет BLUETOOTH_CONNECT для re-bond: " + e);
            return null;
        } catch (IllegalArgumentException e) {
            log("Сохранённый MAC пульта некорректен: " + e);
            return null;
        }
    }

    private void preparePairingAttempt() {
        if (!pairingRecoveryActive || isRemoteInputConnected()) return;
        if (pairingScanCallback != null) return;
        try {
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("Bluetooth выключен/недоступен; BLE-сканирование отложено.");
                schedulePairingRetry("ожидаю доступность Bluetooth");
                return;
            }
            BluetoothDevice bondedRemote = getPairingRemote();
            if (bondedRemote != null) {
                int bondState = bondedRemote.getBondState();
                if (bondState == BluetoothDevice.BOND_BONDED) {
                    log("Bond сохранён; запрашиваю штатное подключение HID Host без повторного сопряжения.");
                    requestHidHostConnect(bondedRemote);
                    schedulePairingRetry("ожидаю восстановления системного HID-профиля");
                    return;
                } else if (bondState == BluetoothDevice.BOND_BONDING) {
                    log("Сопряжение уже выполняется; не отменяю его и не удаляю запись.");
                    schedulePairingRetry("ожидаю завершения уже запущенного bond");
                    return;
                }
                log("Bond отсутствует; включаю BLE-сканирование только для обнаружения пульта в режиме сопряжения.");
            }

            pairingScanner = adapter.getBluetoothLeScanner();
            if (pairingScanner == null) {
                log("BluetoothLeScanner недоступен.");
                schedulePairingRetry("BLE scanner недоступен");
                return;
            }
            pairingScanSeen.clear();
            pairingScanCallback = new ScanCallback() {
                @Override public void onScanResult(int callbackType, ScanResult result) {
                    if (result != null) handler.post(() -> handlePairingScanResult(result));
                }
                @Override public void onBatchScanResults(java.util.List<ScanResult> results) {
                    if (results == null) return;
                    for (ScanResult result : results) {
                        if (result != null) handler.post(() -> handlePairingScanResult(result));
                    }
                }
                @Override public void onScanFailed(int errorCode) {
                    handler.post(() -> {
                        log("BLE-сканирование завершилось с ошибкой: " + errorCode);
                        stopPairingScan();
                        schedulePairingRetry("ошибка BLE-сканирования " + errorCode);
                    });
                }
            };
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setReportDelay(0L)
                    .build();
            pairingScanner.startScan(null, settings, pairingScanCallback);
            log("Запущено BLE-сканирование рядом с ТВ; ищу SONY TV VRC 001 / RMF-TX800P и ранее известный адрес.");
            handler.removeCallbacks(pairingScanTimeoutTask);
            handler.postDelayed(pairingScanTimeoutTask, 15_000L);
        } catch (SecurityException e) {
            stopPairingScan();
            log("Нет BLUETOOTH_SCAN для поиска пульта: " + e);
            schedulePairingRetry("нет разрешения BLUETOOTH_SCAN");
        } catch (Exception e) {
            stopPairingScan();
            log("Не удалось запустить BLE-сканирование: " + e);
            schedulePairingRetry("ошибка запуска BLE-сканирования");
        }
    }

    private void handlePairingScanResult(ScanResult result) {
        if (!pairingRecoveryActive || isRemoteInputConnected() || result == null) return;
        BluetoothDevice device = result.getDevice();
        if (device == null) return;
        ScanRecord record = result.getScanRecord();
        String deviceName = record == null ? null : record.getDeviceName();
        try {
            if (deviceName == null || deviceName.isEmpty()) deviceName = device.getName();
        } catch (SecurityException ignored) {}
        String address = device.getAddress();
        String key = address == null ? "unknown" : address.toUpperCase(Locale.US);
        boolean hasManufacturerData = record != null &&
                record.getManufacturerSpecificData() != null &&
                record.getManufacturerSpecificData().size() > 0;
        if (pairingScanSeen.add(key) && pairingScanSeen.size() <= 80) {
            log("BLE найден: name=" + deviceName + ", address=" + address +
                    ", RSSI=" + result.getRssi() + ", adv=" +
                    describePairingAdvertisement(record) + ".");
        }
        if (!isSonyRemoteCandidate(address, deviceName)) return;
        stopPairingScan();
        timerPrefs.edit().putString(PREF_PAIRING_REMOTE_MAC, address).apply();
        log("Найден целевой Sony-пульт по BLE-рекламе; использую адрес из ScanResult: " +
                address + ", name=" + deviceName + ", RSSI=" + result.getRssi() + ".");
        try {
            int state = device.getBondState();
            if (state == BluetoothDevice.BOND_BONDED) {
                timerPrefs.edit().putString(PREF_PAIRING_REMOTE_MAC, address).apply();
                log("Обнаружен уже сопряжённый Sony-пульт; сохраняю bond и запрашиваю HID Host connect.");
                requestHidHostConnect(device);
                schedulePairingRetry("целевой пульт найден, ожидаю HID-подключения");
            } else if (state == BluetoothDevice.BOND_BONDING) {
                log("Найденный пульт уже сопрягается; не отменяю BOND_BONDING.");
                schedulePairingRetry("ожидаю завершения сопряжения найденного пульта");
            } else {
                startBondAttempt(device);
            }
        } catch (SecurityException e) {
            log("Не удалось прочитать bond state найденного пульта: " + e);
            schedulePairingRetry("ошибка чтения bond найденного устройства");
        }
    }

    private boolean isSonyRemoteCandidate(String address, String name) {
        if (address != null && REMOTE_MAC.equalsIgnoreCase(address)) return true;
        if (name == null) return false;
        String normalized = name.toUpperCase(Locale.US).replaceAll("[^A-Z0-9]", "");
        return normalized.equals("SONYTVVRC001") ||
                normalized.contains("RMFTX800P") ||
                normalized.equals("VRC001");
    }

    private String describePairingAdvertisement(ScanRecord record) {
        if (record == null) return "no-record";
        StringBuilder value = new StringBuilder();
        try {
            android.util.SparseArray<byte[]> manufacturers = record.getManufacturerSpecificData();
            for (int i = 0; manufacturers != null && i < manufacturers.size(); i++) {
                if (value.length() > 0) value.append(",");
                value.append("mfg:").append(Integer.toHexString(manufacturers.keyAt(i))).append("=");
                byte[] data = manufacturers.valueAt(i);
                for (int j = 0; data != null && j < Math.min(data.length, 12); j++) {
                    value.append(String.format(Locale.US, "%02X", data[j] & 0xff));
                }
            }
            if (record.getServiceUuids() != null) value.append(" uuids:").append(record.getServiceUuids());
        } catch (Exception e) {
            value.append("parse-error:").append(e.getClass().getSimpleName());
        }
        return value.length() == 0 ? "no-manufacturer-or-service-data" : value.toString();
    }

    private void stopPairingScan() {
        handler.removeCallbacks(pairingScanTimeoutTask);
        BluetoothLeScanner scanner = pairingScanner;
        ScanCallback callback = pairingScanCallback;
        pairingScanCallback = null;
        if (scanner != null && callback != null) {
            try { scanner.stopScan(callback); }
            catch (Exception e) { log("Ошибка остановки BLE-сканирования: " + e); }
        }
        pairingScanner = null;
    }

    private void startBondAttempt(BluetoothDevice remote) {
        if (!pairingRecoveryActive || isRemoteInputConnected()) return;
        try {
            int currentBondState = remote.getBondState();
            if (currentBondState == BluetoothDevice.BOND_BONDED) {
                pairingAttemptInFlight = false;
                handler.removeCallbacks(pairingPostBondTask);
                handler.postDelayed(pairingPostBondTask, 1000L);
                log("Найденное BLE-устройство уже сопряжено; bond не удаляю.");
                return;
            }
            if (currentBondState == BluetoothDevice.BOND_BONDING) {
                pairingAttemptInFlight = true;
                log("Найденное BLE-устройство уже в BOND_BONDING; не запускаю второй createBond.");
                return;
            }
            pairingAttemptCount++;
            pairingRemovalPending = false;
            pairingAttemptInFlight = true;
            boolean started = remote.createBond();
            log("createBond() через штатный выбор транспорта, попытка #" + pairingAttemptCount +
                    ", результат запуска=" + started + ".");
            if (!started) {
                pairingAttemptInFlight = false;
                schedulePairingRetry("createBond вернул false");
                return;
            }
            handler.removeCallbacks(pairingBondTimeoutTask);
            handler.postDelayed(pairingBondTimeoutTask, PAIRING_BOND_TIMEOUT_MS);
        } catch (SecurityException e) {
            pairingAttemptInFlight = false;
            log("createBond запрещён системой: " + e);
            schedulePairingRetry("ошибка доступа createBond");
        }
    }

    private void handlePairingBondState(int state) {
        if (!pairingRecoveryActive) return;
        if (pairingRemovalPending && state != BluetoothDevice.BOND_NONE) {
            log("Старое Bluetooth-состояние ещё очищается; новое сопряжение не запускаю.");
            return;
        }
        if (state == BluetoothDevice.BOND_BONDING) {
            pairingAttemptInFlight = true;
            handler.removeCallbacks(pairingRetryTask);
            handler.removeCallbacks(pairingBondTimeoutTask);
            handler.postDelayed(pairingBondTimeoutTask, PAIRING_BOND_TIMEOUT_MS);
            log("BOND_BONDING получен; ожидаю успешное сопряжение (тайм-аут 60 секунд).");
            return;
        }

        if (state == BluetoothDevice.BOND_BONDED) {
            pairingAttemptInFlight = false;
            handler.removeCallbacks(pairingBondTimeoutTask);
            handler.removeCallbacks(pairingRetryTask);
            handler.removeCallbacks(pairingPostBondTask);
            handler.postDelayed(pairingPostBondTask, PAIRING_POST_BOND_HID_WAIT_MS);
            log("BOND_BONDED получен; жду HID до 12 секунд. Если HID не появится, разорву старую связь и перепривяжу пульт.");
            return;
        }

        if (state == BluetoothDevice.BOND_NONE) {
            handler.removeCallbacks(pairingBondTimeoutTask);
            pairingAttemptInFlight = false;
            if (pairingRemovalPending) {
                pairingRemovalPending = false;
                pairingCleanupAttempts = 0;
                handler.removeCallbacks(pairingCleanupTimeoutTask);
                log("Старое Bluetooth-состояние полностью очищено (BOND_NONE); запускаю BLE-поиск для новой привязки.");
                handler.removeCallbacks(pairingRetryTask);
                handler.postDelayed(pairingRetryTask, 800L);
            } else {
                log("Сопряжение завершилось без bond; поставлена следующая попытка.");
                schedulePairingRetry("BOND_NONE после неудачной попытки");
            }
        }
    }

    private void handlePairingBondTimeout() {
        if (!pairingRecoveryActive || isRemoteInputConnected()) return;
        BluetoothDevice remote = getPairingRemote();
        if (remote == null) {
            schedulePairingRetry("Bluetooth недоступен по тайм-ауту");
            return;
        }

        try {
            int state = remote.getBondState();
            if (state == BluetoothDevice.BOND_BONDED) {
                pairingAttemptInFlight = false;
                handler.removeCallbacks(pairingPostBondTask);
                handler.postDelayed(pairingPostBondTask, 1500L);
            } else if (state == BluetoothDevice.BOND_BONDING) {
                log("BOND_BONDING длится дольше тайм-аута; не удаляю bond и не вызываю cancelBondProcess.");
                pairingAttemptInFlight = false;
                schedulePairingRetry("ожидаю завершения сопряжения без разрушения bond");
            } else {
                pairingAttemptInFlight = false;
                schedulePairingRetry("тайм-аут без BOND_BONDED");
            }
        } catch (SecurityException e) {
            log("Ошибка проверки bond после тайм-аута: " + e);
            schedulePairingRetry("ошибка проверки bond после тайм-аута");
        }
    }

    private void verifyHidAfterBond() {
        if (!pairingRecoveryActive || isRemoteInputConnected()) return;
        BluetoothDevice remote = getPairingRemote();
        if (remote == null) {
            schedulePairingRetry("Bluetooth недоступен после BOND_BONDED");
            return;
        }
        try {
            int state = remote.getBondState();
            if (state == BluetoothDevice.BOND_BONDED) {
                pairingAttemptInFlight = false;
                log("Bond сохранён, но HID ещё отсутствует; повторяю штатный HID Host connect без удаления сопряжения.");
                requestHidHostConnect(remote);
                schedulePairingRetry("HID пока не появился после BOND_BONDED");
            } else if (state == BluetoothDevice.BOND_NONE) {
                pairingAttemptInFlight = false;
                schedulePairingRetry("bond отсутствует; ожидаю обнаружения пульта в режиме сопряжения");
            } else {
                pairingAttemptInFlight = false;
                log("Пульт остаётся в BOND_BONDING; не отменяю текущее сопряжение.");
                schedulePairingRetry("ожидаю завершения BOND_BONDING");
            }
        } catch (SecurityException e) {
            log("Ошибка проверки HID/bond после сопряжения: " + e);
            schedulePairingRetry("ошибка проверки состояния после сопряжения");
        }
    }

    private void schedulePairingRetry(String reason) {
        if (!pairingRecoveryActive) return;
        long multiplier = 1L << Math.min(hidReconnectAttemptCount, 3);
        long delay = Math.min(PAIRING_RETRY_BASE_MS * multiplier, PAIRING_RETRY_MAX_MS);
        hidReconnectAttemptCount = Math.min(hidReconnectAttemptCount + 1, 4);
        handler.removeCallbacks(pairingRetryTask);
        handler.postDelayed(pairingRetryTask, delay);
        log("Следующая попытка HID recovery через " + (delay / 1000L) + " с: " + reason + ".");
    }

    private void terminateGattForPairingRecovery() {
        // Detach only our battery-monitor GATT client. Do not disconnect the shared
        // LE ACL: Android HID Host / AtvRemote may still be using the same link.
        batteryCharacteristic = null;
        readInFlight = false;
        closeGattClientOnly();
        log("Собственный GATT-клиент закрыт без disconnect(); общее BLE-соединение HID не трогаю.");
    }

    private void requestHidHostConnect(BluetoothDevice remote) {
        if (!pairingRecoveryActive || remote == null || hidHostProxyPending) return;
        try {
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("HID Host connect отложен: Bluetooth adapter недоступен.");
                return;
            }

            hidHostProxyPending = true;
            handler.removeCallbacks(hidHostProxyTimeoutTask);
            handler.postDelayed(hidHostProxyTimeoutTask, 8000L);
            boolean requested = adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    handler.post(() -> {
                        handler.removeCallbacks(hidHostProxyTimeoutTask);
                        try {
                            int state = proxy.getConnectionState(remote);
                            if (state == BluetoothProfile.STATE_CONNECTED) {
                                log("HID Host уже сообщает STATE_CONNECTED; ожидаю регистрацию устройства в InputManager.");
                                scheduleHidStateCheck("HID Host already connected", 500L);
                            } else if (state == BluetoothProfile.STATE_CONNECTING ||
                                    state == BluetoothProfile.STATE_DISCONNECTING) {
                                log("HID Host уже выполняет переход состояния (state=" + state + "); второй connect не отправляю.");
                            } else {
                                Method connect = proxy.getClass().getMethod(
                                        "connect", BluetoothDevice.class);
                                Object result = connect.invoke(proxy, remote);
                                log("Запрошен штатный HID Host connect(" + remote.getAddress() +
                                        "), state=" + state + ", result=" + result + ".");
                            }
                        } catch (Exception e) {
                            log("Не удалось запросить HID Host connect: " +
                                    e.getClass().getSimpleName() +
                                    (e.getMessage() == null ? "" : " — " + e.getMessage()));
                        } finally {
                            hidHostProxyPending = false;
                            handler.removeCallbacks(hidHostProxyTimeoutTask);
                            try { adapter.closeProfileProxy(profile, proxy); }
                            catch (Exception e) { log("Ошибка закрытия HID Host proxy: " + e); }
                        }
                    });
                }

                @Override public void onServiceDisconnected(int profile) {
                    hidHostProxyPending = false;
                    handler.removeCallbacks(hidHostProxyTimeoutTask);
                    log("HID Host profile service отключился во время запроса connect.");
                }
            }, HID_HOST_PROFILE);
            log("Запрос HID Host profile proxy для подключения: " + requested + ".");
            if (!requested) {
                hidHostProxyPending = false;
                handler.removeCallbacks(hidHostProxyTimeoutTask);
            }
        } catch (SecurityException e) {
            hidHostProxyPending = false;
            handler.removeCallbacks(hidHostProxyTimeoutTask);
            log("Нет доступа к HID Host profile connect: " + e);
        } catch (Exception e) {
            hidHostProxyPending = false;
            handler.removeCallbacks(hidHostProxyTimeoutTask);
            log("Ошибка запроса HID Host profile connect: " + e);
        }
    }

    private void requestHidHostDisconnect(BluetoothDevice remote) {
        if (remote == null) return;
        try {
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("HID Host disconnect пропущен: Bluetooth adapter недоступен.");
                return;
            }
            boolean accepted = adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    try {
                        int state = proxy.getConnectionState(remote);
                        if (state == BluetoothProfile.STATE_CONNECTED ||
                                state == BluetoothProfile.STATE_CONNECTING ||
                                state == BluetoothProfile.STATE_DISCONNECTING) {
                            Method disconnect = proxy.getClass().getMethod(
                                    "disconnect", BluetoothDevice.class);
                            Object result = disconnect.invoke(proxy, remote);
                            log("HID Host profile disconnect(" + remote.getAddress() +
                                    ") state=" + state + ", result=" + result + ".");
                        } else {
                            log("HID Host profile уже не подключён для " + remote.getAddress() +
                                    " (state=" + state + ").");
                        }
                    } catch (Exception e) {
                        log("Не удалось вызвать HID Host disconnect: " +
                                e.getClass().getSimpleName() +
                                (e.getMessage() == null ? "" : " — " + e.getMessage()));
                    } finally {
                        try { adapter.closeProfileProxy(profile, proxy); }
                        catch (Exception e) { log("Ошибка закрытия HID Host proxy: " + e); }
                    }
                }

                @Override public void onServiceDisconnected(int profile) {
                    log("HID Host profile service отключился во время teardown.");
                }
            }, 4 /* INPUT_DEVICE / HID_HOST */);
            log("Запрос HID Host profile proxy для принудительного disconnect: " + accepted + ".");
        } catch (SecurityException e) {
            log("Нет доступа к HID Host profile disconnect: " + e);
        } catch (Exception e) {
            log("Ошибка запроса HID Host profile disconnect: " + e);
        }
    }

    private boolean requestPairingTeardown(BluetoothDevice remote, String reason) {
        if (!pairingRecoveryActive || remote == null) return false;
        requestHidHostDisconnect(remote);
        try {
            int state = remote.getBondState();
            if (state == BluetoothDevice.BOND_NONE) {
                pairingRemovalPending = false;
                handler.removeCallbacks(pairingCleanupTimeoutTask);
                return false;
            }
            stopPairingScan();
            pairingRemovalPending = true;
            pairingAttemptInFlight = false;
            handler.removeCallbacks(pairingRetryTask);
            handler.removeCallbacks(pairingBondTimeoutTask);
            handler.removeCallbacks(pairingPostBondTask);
            handler.removeCallbacks(pairingCleanupTimeoutTask);
            String operation = state == BluetoothDevice.BOND_BONDING
                    ? "cancelBondProcess" : "removeBond";
            boolean requested = invokeBondMethod(remote, operation);
            log("Полный teardown старой записи (" + reason + "): " + operation +
                    "=" + requested + ", address=" + remote.getAddress() +
                    ", bondState=" + state + ".");
            handler.postDelayed(pairingCleanupTimeoutTask, 4000L);
            return true;
        } catch (SecurityException e) {
            log("Не удалось прочитать/очистить старую bond-запись: " + e);
            pairingRemovalPending = true;
            handler.postDelayed(pairingCleanupTimeoutTask, 4000L);
            return true;
        }
    }

    private void handlePairingCleanupTimeout() {
        if (!pairingRecoveryActive || !pairingRemovalPending) return;
        BluetoothDevice remote = getPairingRemote();
        if (remote == null) {
            handler.postDelayed(pairingCleanupTimeoutTask, 5000L);
            return;
        }
        try {
            int state = remote.getBondState();
            if (state == BluetoothDevice.BOND_NONE) {
                pairingRemovalPending = false;
                pairingCleanupAttempts = 0;
                log("Проверка teardown: bond удалён; перехожу к новому BLE-сканированию.");
                handler.removeCallbacks(pairingRetryTask);
                handler.postDelayed(pairingRetryTask, 800L);
                return;
            }
            pairingCleanupAttempts++;
            String operation = state == BluetoothDevice.BOND_BONDING
                    ? "cancelBondProcess" : "removeBond";
            boolean requested = invokeBondMethod(remote, operation);
            log("Старая Bluetooth-запись ещё существует (state=" + state +
                    "); повтор teardown #" + pairingCleanupAttempts + ": " +
                    operation + "=" + requested + ".");
            handler.postDelayed(pairingCleanupTimeoutTask, 5000L);
        } catch (SecurityException e) {
            log("Ошибка проверки завершения teardown: " + e);
            handler.postDelayed(pairingCleanupTimeoutTask, 5000L);
        }
    }

    private boolean invokeBondMethod(BluetoothDevice remote, String methodName) {
        try {
            Method method = BluetoothDevice.class.getMethod(methodName);
            Object result = method.invoke(remote);
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            log("BluetoothDevice." + methodName + "() недоступен: " + e.getClass().getSimpleName() +
                    (e.getMessage() == null ? "" : " — " + e.getMessage()));
            return false;
        }
    }

    private void completePairingRecovery() {
        if (!pairingRecoveryActive) return;
        stopPairingScan();
        pairingRecoveryActive = false;
        pairingRecoveryRequested = false;
        pairingRemovalPending = false;
        pairingAttemptInFlight = false;
        handler.removeCallbacks(pairingRetryTask);
        handler.removeCallbacks(pairingBondTimeoutTask);
        handler.removeCallbacks(pairingCleanupTimeoutTask);
        handler.removeCallbacks(pairingPostBondTask);
        pairingCleanupAttempts = 0;
        log("HID стабилен " + (HID_CONNECTED_STABLE_MS / 1000L) +
                " секунд: цикл восстановления завершён успешно.");
        hidReconnectAttemptCount = 0;
        gattAttempted = false;
        handler.removeCallbacks(initialConnectTask);
        handler.postDelayed(initialConnectTask, 1500L);
    }

    private void retryFromUserAction() {
        log("Пользователь вручную запросил одну новую GATT-попытку.");
        handler.removeCallbacks(initialConnectTask);
        handler.removeCallbacks(intervalRetryTask);
        closeGattClientOnly();
        intervalCycleActive = false;
        intervalRetryScheduled = false;
        intervalConnectPendingRead = false;
        intervalCycleAttempts = 0;
        lastGattErrorStatus = -1;
        lastGattErrorReason = "Ожидается результат ручной GATT-попытки";
        timerPrefs.edit()
                .putBoolean(PREF_FAILURE_PENDING, false)
                .putBoolean(PREF_FAILURE_ELIGIBLE, false)
                .putBoolean(PREF_FAILURE_DISMISSED, false)
                .apply();
        gattAttempted = false;
        scheduleIntervalDeadline(SystemClock.elapsedRealtime() + POLL_INTERVAL_MS,
                "после ручной попытки");
        hideGattFailureOverlay();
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

    /**
     * Pause the currently playing Android media session when recovery UI appears.
     * Fall back to the system MEDIA_PAUSE key when no controllable session is found.
     */
    private void pauseActiveMediaPlayback() {
        boolean sessionCommandSent = false;
        try {
            MediaSessionManager sessionManager =
                    getSystemService(MediaSessionManager.class);
            if (sessionManager != null) {
                List<MediaController> sessions = sessionManager.getActiveSessions(null);
                for (MediaController controller : sessions) {
                    PlaybackState state = controller.getPlaybackState();
                    if (state == null ||
                            state.getState() != PlaybackState.STATE_PLAYING) continue;

                    String packageName = controller.getPackageName();
                    controller.getTransportControls().pause();
                    sessionCommandSent = true;
                    log("Отправлен MediaSession pause() приложению " + packageName +
                            "; состояние до команды: PLAYING.");
                    handler.postDelayed(() -> {
                        try {
                            PlaybackState after = controller.getPlaybackState();
                            if (after == null) {
                                log("Проверка MediaSession после паузы: PlaybackState отсутствует.");
                            } else if (after.getState() == PlaybackState.STATE_PLAYING) {
                                log("Проверка MediaSession: приложение всё ещё сообщает PLAYING.");
                            } else {
                                log("Проверка MediaSession: состояние после pause() = " +
                                        after.getState() + ".");
                            }
                        } catch (Exception e) {
                            log("Не удалось проверить результат MediaSession pause(): " +
                                    e.getClass().getSimpleName());
                        }
                    }, 1200L);
                    break;
                }
            }
        } catch (SecurityException e) {
            log("Нет доступа к активным MediaSession: " + e.getClass().getSimpleName() +
                    "; пробую системное событие MEDIA_PAUSE.");
        } catch (Exception e) {
            log("Ошибка поиска MediaSession для паузы: " +
                    e.getClass().getSimpleName() + "; пробую MEDIA_PAUSE.");
        }

        if (sessionCommandSent) return;
        try {
            AudioManager audioManager =
                    (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (audioManager == null) {
                log("AudioManager недоступен; MEDIA_PAUSE не отправлена.");
                return;
            }

            long eventTime = SystemClock.uptimeMillis();
            KeyEvent down = new KeyEvent(eventTime, eventTime,
                    KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0);
            KeyEvent up = new KeyEvent(eventTime, eventTime + 1,
                    KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0);
            audioManager.dispatchMediaKeyEvent(down);
            audioManager.dispatchMediaKeyEvent(up);
            log("События MEDIA_PAUSE переданы AudioManager; результат для плеера не подтверждён.");
        } catch (Exception e) {
            log("Не удалось отправить MEDIA_PAUSE: " + e);
        }
    }

    private Bitmap createOpaquePairingIllustration() {
        Bitmap source = android.graphics.BitmapFactory.decodeResource(getResources(), R.drawable.pairing_guide);
        if (source == null) {
            log("Не удалось декодировать pairing_guide.");
            return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        }
        int width = source.getWidth(), height = source.getHeight();
        int[] pixels = new int[width * height];
        source.getPixels(pixels, 0, width, 0, 0, width, height);
        int left = width, top = height, right = -1, bottom = -1;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (Color.alpha(pixels[y * width + x]) > 8) {
                    left = Math.min(left, x); right = Math.max(right, x);
                    top = Math.min(top, y); bottom = Math.max(bottom, y);
                }
            }
        }
        if (right < left || bottom < top) {
            left = 0; top = 0; right = width - 1; bottom = height - 1;
        }
        int outWidth = right - left + 1, outHeight = bottom - top + 1;
        int[] outputPixels = new int[outWidth * outHeight];
        for (int y = 0; y < outHeight; y++) {
            for (int x = 0; x < outWidth; x++) {
                int pixel = pixels[(top + y) * width + left + x];
                // Keep genuinely empty pixels transparent; make every visible pixel fully opaque.
                outputPixels[y * outWidth + x] = Color.alpha(pixel) > 8
                        ? Color.rgb(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
                        : Color.TRANSPARENT;
            }
        }
        Bitmap output = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888);
        output.setPixels(outputPixels, 0, outWidth, 0, 0, outWidth, outHeight);
        source.recycle();
        log("Иллюстрация обрезана по видимому содержимому; видимые пиксели непрозрачные, пустые области прозрачные: " +
                outWidth + "x" + outHeight + ".");
        return output;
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
                    new int[] { Color.argb(232, 9, 14, 21), Color.argb(238, 6, 10, 16), Color.argb(232, 10, 16, 24) });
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

            ImageView illustration = new ImageView(this);
            illustration.setImageBitmap(createOpaquePairingIllustration());
            // Flatten transparency inside the bitmap bounds; no oversized ImageView background.
            illustration.setBackground(null);
            illustration.setImageAlpha(255);
            illustration.setScaleType(ImageView.ScaleType.FIT_CENTER);
            illustration.setAdjustViewBounds(true);
            illustration.setContentDescription(
                    "Иллюстрация подключения пульта: держите его примерно в 20 см от телевизора и одновременно зажмите Google Assistant и кнопку уменьшения громкости.");
            LinearLayout.LayoutParams remoteParams = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 1.35f);
            remoteParams.rightMargin = dp(28);
            layout.addView(illustration, remoteParams);

            LinearLayout glass = new LinearLayout(this);
            glass.setOrientation(LinearLayout.VERTICAL);
            glass.setGravity(Gravity.CENTER_VERTICAL);
            glass.setPadding(dp(24), dp(18), dp(24), dp(18));
            GradientDrawable glassBackground = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[] { Color.argb(226, 31, 40, 51), Color.argb(218, 24, 32, 42) });
            glassBackground.setCornerRadius(dp(30));
            glassBackground.setStroke(dp(1), Color.argb(125, 190, 204, 218));
            glass.setBackground(glassBackground);
            if (Build.VERSION.SDK_INT >= 21) glass.setElevation(dp(18));

            LinearLayout.LayoutParams glassParams = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
            glassParams.topMargin = dp(16);
            glassParams.bottomMargin = dp(16);
            layout.addView(glass, glassParams);

            LinearLayout header = new LinearLayout(this);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            TextView eyebrow = textView("BLUETOOTH  ·  ПОДКЛЮЧЕНИЕ", 13,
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
            ProgressBar progress = new ProgressBar(this, null,
                    android.R.attr.progressBarStyleSmall);
            progress.setIndeterminate(true);
            if (Build.VERSION.SDK_INT >= 21) {
                progress.setIndeterminateTintList(
                        android.content.res.ColorStateList.valueOf(Color.rgb(104, 211, 235)));
            }
            progress.setVisibility(View.GONE);
            LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(dp(28), dp(28));
            progressParams.leftMargin = dp(12);
            header.addView(progress, progressParams);
            glass.addView(header, wrapCenter());

            TextView heading = textView("Подключение пульта", 25,
                    Color.rgb(246, 247, 249), true);
            heading.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams headingParams = wrapCenter();
            headingParams.topMargin = dp(12);
            glass.addView(heading, headingParams);

            TextView subtitle = textView(
                    "Пульт — примерно в 20 см от ТВ. Одновременно зажмите Assistant и Volume −.",
                    16, Color.rgb(202, 210, 219), false);
            subtitle.setGravity(Gravity.CENTER_VERTICAL);
            subtitle.setLineSpacing(dp(3), 1.0f);
            LinearLayout.LayoutParams subtitleParams = wrapCenter();
            subtitleParams.topMargin = dp(9);
            glass.addView(subtitle, subtitleParams);

            LinearLayout keys = new LinearLayout(this);
            keys.setOrientation(LinearLayout.HORIZONTAL);
            keys.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams keysParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(82));
            keysParams.topMargin = dp(16);
            glass.addView(keys, keysParams);

            LinearLayout assistantCard = createGlassKeyCard("ЦВЕТНАЯ КНОПКА",
                    "Assistant", "зажать", true);
            LinearLayout volumeCard = createGlassKeyCard("ГРОМКОСТЬ −",
                    "Volume −", "зажать", false);
            LinearLayout.LayoutParams keyCardParams = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
            keyCardParams.rightMargin = dp(12);
            keys.addView(assistantCard, keyCardParams);
            LinearLayout.LayoutParams volumeParams = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
            keys.addView(volumeCard, volumeParams);

            TextView duration = textView("Зажмите обе кнопки примерно на 2 секунды.",
                    15, Color.rgb(230, 233, 237), true);
            duration.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams durationParams = wrapCenter();
            durationParams.topMargin = dp(12);
            glass.addView(duration, durationParams);

            View separator = new View(this);
            separator.setBackgroundColor(Color.argb(38, 230, 237, 243));
            LinearLayout.LayoutParams separatorParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
            separatorParams.topMargin = dp(14);
            separatorParams.bottomMargin = dp(10);
            glass.addView(separator, separatorParams);

            LinearLayout footer = new LinearLayout(this);
            footer.setOrientation(LinearLayout.HORIZONTAL);
            footer.setGravity(Gravity.CENTER_VERTICAL);
            TextView dot = textView("●", 13, Color.rgb(178, 190, 203), true);
            dot.setGravity(Gravity.CENTER);
            footer.addView(dot, new LinearLayout.LayoutParams(dp(24), dp(28)));
            TextView waiting = textView(
                    "Ожидание HID-подключения…",
                    13, Color.rgb(185, 196, 207), false);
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
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.CENTER;
            if (Build.VERSION.SDK_INT >= 31) {
                params.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
                params.setBlurBehindRadius(dp(96));
            }
            params.setTitle("Bluetooth remote recovery");

            windowManager.addView(scrim, params);
            // Pause only after the overlay was successfully attached.
            // MEDIA_PAUSE is idempotent and never toggles playback back on.
            pauseActiveMediaPlayback();
            recoveryOverlay = scrim;
            recoveryProgressIndicator = progress;
            recoveryVisible = true;
            log("Экран подключения показан: непрозрачная Gemini-иллюстрация, Assistant + Volume −, короткая инструкция.");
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
        bg.setColor(Color.argb(205, 43, 53, 65));
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1), Color.argb(105, 175, 190, 205));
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
        recoveryProgressIndicator = null;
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
        stopPairingScan();
        handler.removeCallbacks(pairingCleanupTimeoutTask);
        pairingRecoveryActive = false;
        pairingRecoveryRequested = false;
        handler.removeCallbacksAndMessages(null);
        if (alarmManager != null) {
            try { alarmManager.cancel(intervalAlarmPendingIntent()); }
            catch (Exception ignored) {}
        }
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
        hideGattFailureOverlay();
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