package dev.cheldanya.blerctool;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public class MainActivity extends Activity {
    private static final int REQ_CONNECT = 7001;
    private static final int REQ_SAVE_REPORT = 7002;

    private Spinner devices;
    private TextView statusView;
    private ProgressBar readProgress;
    private MaterialButton refreshButton;
    private MaterialButton connectButton;
    private MaterialButton uapiButton;
    private MaterialButton batteryMonitorButton;
    private MaterialButton saveButton;
    private MaterialButton copyButton;
    private final List<BluetoothDevice> bonded = new ArrayList<>();
    private final ArrayDeque<BluetoothGattCharacteristic> readQueue = new ArrayDeque<>();
    private BluetoothGatt gatt;
    private final StringBuilder report = new StringBuilder();
    private String pendingReport;
    private boolean reading = false;
    private boolean uapiMode = false;
    private SonyUapiReader uapiReader;
    private int readTotal = 0;
    private int readFinished = 0;
    private int readSucceeded = 0;
    private int readSkipped = 0;

    private static final UUID BATTERY_SERVICE_UUID =
        UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID BATTERY_LEVEL_UUID =
        UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");
    private static final long BATTERY_POLL_INTERVAL_MS = 5 * 60 * 1000L;
    private final Handler batteryHandler = new Handler(Looper.getMainLooper());
    private boolean batteryMonitorMode = false;
    private BluetoothGattCharacteristic batteryLevelCharacteristic;
    private final Runnable batteryPoll = () -> {
        if (!batteryMonitorMode || gatt == null || batteryLevelCharacteristic == null) return;
        log("Плановый опрос заряда пульта…");
        try {
            if (!gatt.readCharacteristic(batteryLevelCharacteristic)) {
                log("Не удалось начать READ уровня заряда; повторю через 5 минут.");
                scheduleBatteryPoll();
            }
        } catch (SecurityException e) {
            log("Нет разрешения для READ уровня заряда: " + e.getMessage());
            scheduleBatteryPoll();
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(getColor(R.color.md_background));
        getWindow().setNavigationBarColor(getColor(R.color.md_background));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getColor(R.color.md_background));
        root.setPadding(dp(24), dp(20), dp(24), dp(18));

        TextView title = new TextView(this);
        title.setText("BLE RC Tool");
        title.setTextColor(getColor(R.color.md_on_background));
        title.setTextSize(27);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Sony BLE Remote · GATT READ + UAPI READ ONLY");
        subtitle.setTextColor(getColor(R.color.md_secondary));
        subtitle.setTextSize(14);
        LinearLayout.LayoutParams subtitleLp = new LinearLayout.LayoutParams(-1, -2);
        subtitleLp.topMargin = dp(4);
        subtitleLp.bottomMargin = dp(16);
        root.addView(subtitle, subtitleLp);

        MaterialCardView statusCard = card();
        LinearLayout statusContent = column();
        statusContent.setPadding(dp(16), dp(12), dp(16), dp(12));
        statusView = new TextView(this);
        statusView.setText("Ожидание подключения");
        statusView.setTextColor(getColor(R.color.md_on_surface));
        statusView.setTextSize(15);
        statusView.setTypeface(null, android.graphics.Typeface.BOLD);
        statusContent.addView(statusView);
        readProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        readProgress.setIndeterminate(false);
        readProgress.setMax(100);
        readProgress.setProgress(0);
        LinearLayout.LayoutParams progressLp = new LinearLayout.LayoutParams(-1, dp(8));
        progressLp.topMargin = dp(10);
        statusContent.addView(readProgress, progressLp);
        statusCard.addView(statusContent);
        root.addView(statusCard, withBottomMargin(statusCard, 14));

        MaterialCardView deviceCard = card();
        LinearLayout deviceContent = column();
        deviceContent.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView deviceLabel = new TextView(this);
        deviceLabel.setText("СОПРЯЖЁННОЕ УСТРОЙСТВО");
        deviceLabel.setTextColor(getColor(R.color.md_secondary));
        deviceLabel.setTextSize(12);
        deviceContent.addView(deviceLabel);

        devices = new Spinner(this);
        devices.setFocusable(true);
        devices.setFocusableInTouchMode(true);
        LinearLayout.LayoutParams spinnerLp = new LinearLayout.LayoutParams(-1, dp(52));
        spinnerLp.topMargin = dp(6);
        deviceContent.addView(devices, spinnerLp);
        deviceCard.addView(deviceContent);
        root.addView(deviceCard, withBottomMargin( deviceCard, 14));

        refreshButton = button("Обновить список устройств", false);
        root.addView(refreshButton, withBottomMargin(refreshButton, 8));
        refreshButton.setOnClickListener(v -> refreshBonded());

        connectButton = button("Подключить и прочитать GATT", true);
        root.addView(connectButton, withBottomMargin(connectButton, 8));
        connectButton.setOnClickListener(v -> connectSelected());

        batteryMonitorButton = button("Мониторить заряд · 5 мин", false);
        root.addView(batteryMonitorButton, withBottomMargin(batteryMonitorButton, 8));
        batteryMonitorButton.setOnClickListener(v -> {
            if (batteryMonitorMode) stopBatteryMonitor(true);
            else connectBatteryMonitor();
        });

        uapiButton = button("Безопасная проверка UAPI", false);
        root.addView(uapiButton, withBottomMargin(uapiButton, 8));
        uapiButton.setOnClickListener(v -> startUapiRead());

        LinearLayout reportActions = new LinearLayout(this);
        reportActions.setOrientation(LinearLayout.HORIZONTAL);

        saveButton = button("Сохранить отчёт", false);
        copyButton = button("Копировать отчёт", false);
        copyButton.setEnabled(false);

        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(0, -2, 1);
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(0, -2, 1);
        copyLp.leftMargin = dp(8);
        reportActions.addView(saveButton, saveLp);
        reportActions.addView(copyButton, copyLp);
        root.addView(reportActions, withBottomMargin(reportActions, 14));

        saveButton.setOnClickListener(v -> saveReport());
        copyButton.setOnClickListener(v -> copyReport());

        setContentView(root);
        log("BLE RC Tool " + BuildConfig.VERSION_NAME + " (code " + BuildConfig.VERSION_CODE +
            ") · Android " + Build.VERSION.RELEASE + " / API " + Build.VERSION.SDK_INT);

        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_CONNECT);
        } else {
            refreshBonded();
        }
    }

    private MaterialCardView card() {
        MaterialCardView card = new MaterialCardView(this);
        card.setCardBackgroundColor(getColor(R.color.md_surface_container));
        card.setStrokeColor(getColor(R.color.md_outline));
        card.setStrokeWidth(dp(1));
        card.setRadius(dp(18));
        card.setUseCompatPadding(false);
        return card;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private MaterialButton button(String text, boolean primary) {
        MaterialButton button = new MaterialButton(this);
        button.setText(text);
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setCornerRadius(dp(16));
        button.setMinHeight(dp(52));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        button.setFocusable(true);
        button.setFocusableInTouchMode(true);
        int normal = getColor(primary ? R.color.md_primary_container : R.color.md_surface_container_high);
        int focused = getColor(primary ? R.color.md_primary : R.color.md_secondary);
        int pressed = getColor(primary ? R.color.md_primary : R.color.md_outline);
        int disabled = getColor(R.color.md_surface_container);
        int[][] states = new int[][] {
            new int[] { android.R.attr.state_enabled, android.R.attr.state_pressed },
            new int[] { android.R.attr.state_enabled, android.R.attr.state_focused },
            new int[] { -android.R.attr.state_enabled },
            new int[] {}
        };
        int[] colors = new int[] { pressed, focused, disabled, normal };
        button.setBackgroundTintList(new ColorStateList(states, colors));
        button.setTextColor(new ColorStateList(states, primary
            ? new int[] { getColor(R.color.md_on_primary), getColor(R.color.md_on_primary),
                getColor(R.color.md_secondary), getColor(R.color.md_on_primary_container) }
            : new int[] { getColor(R.color.md_background), getColor(R.color.md_background),
                getColor(R.color.md_secondary), getColor(R.color.md_on_surface) }));
        button.setStrokeWidth(dp(2));
        button.setStrokeColor(new ColorStateList(states, new int[] {
            getColor(R.color.md_primary), getColor(R.color.md_primary),
            getColor(R.color.md_outline), getColor(R.color.md_outline)
        }));
        button.setRippleColor(ColorStateList.valueOf(getColor(R.color.md_primary)));
        button.setElevation(dp(2));
        return button;
    }

    private LinearLayout.LayoutParams withBottomMargin(View view, int marginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(marginDp);
        return lp;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_CONNECT && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            refreshBonded();
        } else {
            log("Нет разрешения Nearby devices / BLUETOOTH_CONNECT.");
        }
    }

    private void refreshBonded() {
        try {
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("Bluetooth выключен или адаптер недоступен.");
                return;
            }
            bonded.clear();
            for (BluetoothDevice d : adapter.getBondedDevices()) bonded.add(d);
            List<String> labels = new ArrayList<>();
            for (BluetoothDevice d : bonded) {
                String name;
                try { name = d.getName(); } catch (SecurityException e) { name = null; }
                labels.add((name == null ? "(без имени)" : name) + "  [" + d.getAddress() + "]");
            }
            if (labels.isEmpty()) labels.add("Нет сопряжённых устройств");
            ArrayAdapter<String> adapterView = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, labels);
            adapterView.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            devices.setAdapter(adapterView);
            log("Найдено сопряжённых устройств: " + bonded.size() + ". BLE-сканирование не выполнялось.");
        } catch (SecurityException e) {
            log("Нет BLUETOOTH_CONNECT: " + e);
        }
    }

    private void connectSelected() {
        if (bonded.isEmpty() || devices.getSelectedItemPosition() >= bonded.size()) {
            log("Сначала выбери сопряжённый пульт.");
            return;
        }
        closeGatt();
        resetReadCounters();
        setOperationState("Подключение к пульту…", 0, true);
        BluetoothDevice device = bonded.get(devices.getSelectedItemPosition());
        try {
            log("Подключение к " + device.getAddress() + " (LE transport)...");
            gatt = device.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) setOperationState("Не удалось создать GATT-подключение", 0, false);
        } catch (SecurityException e) {
            log("Ошибка доступа Bluetooth: " + e);
            setOperationState("Ошибка доступа Bluetooth", 0, false);
        }
    }

    private void connectBatteryMonitor() {
        if (bonded.isEmpty() || devices.getSelectedItemPosition() >= bonded.size()) {
            log("Сначала выбери сопряжённый пульт.");
            return;
        }
        closeGatt();
        resetReadCounters();
        batteryMonitorMode = true;
        batteryLevelCharacteristic = null;
        setOperationState("Мониторинг заряда · подключение…", 0, true);
        BluetoothDevice device = bonded.get(devices.getSelectedItemPosition());
        try {
            log("\n=== BATTERY KEEP-ALIVE TEST ===");
            log("Подключение к " + device.getAddress() +
                "; только READ стандартной характеристики 0x2A19 каждые 5 минут.");
            gatt = device.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) {
                batteryMonitorMode = false;
                setOperationState("Не удалось создать GATT-подключение", 0, false);
            }
        } catch (SecurityException e) {
            batteryMonitorMode = false;
            setOperationState("Нет разрешения Bluetooth", 0, false);
            log("Battery monitor connection permission error: " + e);
        }
    }

    private void scheduleBatteryPoll() {
        batteryHandler.removeCallbacks(batteryPoll);
        if (batteryMonitorMode && gatt != null && batteryLevelCharacteristic != null) {
            batteryHandler.postDelayed(batteryPoll, BATTERY_POLL_INTERVAL_MS);
            setOperationState("Мониторинг заряда · следующий опрос через 5 минут", 100, false);
        }
    }

    private void handleBatteryRead(byte[] value, int status) {
        batteryHandler.removeCallbacks(batteryPoll);
        if (status == BluetoothGatt.GATT_SUCCESS && value != null && value.length > 0) {
            int level = value[0] & 0xFF;
            if (level <= 100) {
                log("BATTERY READ 0x2A19 status=0 value=" + hex(value) + " → " + level + "%");
                setOperationState("Пульт подключён · заряд " + level +
                    "% · следующий опрос через 5 минут", 100, false);
            } else {
                log("BATTERY READ: необычное значение " + hex(value));
                setOperationState("Пульт подключён · получено нестандартное значение заряда", 100, false);
            }
        } else {
            log("BATTERY READ ошибка · GATT status=" + status);
            setOperationState("Ошибка чтения заряда · повтор через 5 минут", 0, false);
        }
        scheduleBatteryPoll();
    }

    private void stopBatteryMonitor(boolean disconnect) {
        batteryMonitorMode = false;
        batteryHandler.removeCallbacks(batteryPoll);
        batteryLevelCharacteristic = null;
        if (disconnect && gatt != null) {
            try { gatt.disconnect(); gatt.close(); } catch (SecurityException ignored) {}
            gatt = null;
        }
        if (batteryMonitorButton != null) {
            batteryMonitorButton.setText("Мониторить заряд · 5 мин");
        }
        setOperationState("Мониторинг заряда остановлен", 0, false);
        log("Мониторинг заряда остановлен.");
    }

    private void startUapiRead() {
        if (bonded.isEmpty() || devices.getSelectedItemPosition() >= bonded.size()) {
            log("Сначала выбери сопряжённый пульт.");
            return;
        }
        closeGatt();
        resetReadCounters();
        reading = true;
        uapiMode = true;
        uapiReader = null;
        setOperationState("UAPI READ ONLY · подключение…", 0, true);
        BluetoothDevice device = bonded.get(devices.getSelectedItemPosition());
        try {
            log("\n=== STRICT UAPI READ-ONLY ===");
            log("Подключение к " + device.getAddress() + "; никаких UAPI-команд до проверки UUG/CCCD.");
            gatt = device.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) {
                uapiMode = false;
                reading = false;
                setOperationState("Не удалось создать UAPI GATT-подключение", 0, false);
            }
        } catch (SecurityException e) {
            uapiMode = false;
            reading = false;
            setOperationState("Нет разрешения Bluetooth", 0, false);
            log("UAPI connection permission error: " + e);
        }
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt source, int status, int newState) {
            runOnUiThread(() -> {
                log("Connection state: status=" + status + ", state=" + stateName(newState));
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("GATT connection failed.");
                    if (batteryMonitorMode) {
                        stopBatteryMonitor(false);
                        setOperationState("Ошибка подключения · GATT " + status, 0, false);
                    } else if (uapiMode && uapiReader != null) {
                        uapiReader.onDisconnected();
                    } else {
                        reading = false;
                        uapiMode = false;
                        setOperationState("Ошибка подключения · GATT " + status, 0, false);
                    }
                    return;
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    setOperationState(uapiMode ? "UAPI · поиск службы Sony UUG…" : "Подключено · поиск GATT-служб…", 0, true);
                    log("Подключено. Запрашиваю обнаружение служб...");
                    if (!source.discoverServices()) {
                        if (uapiMode && uapiReader != null) uapiReader.onDisconnected();
                        else {
                            reading = false;
                            uapiMode = false;
                            setOperationState("Не удалось запустить обнаружение GATT-служб", 0, false);
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    readQueue.clear();
                    if (batteryMonitorMode) {
                        stopBatteryMonitor(false);
                        setOperationState("Пульт отключился · мониторинг остановлен", 0, false);
                    } else if (uapiMode && uapiReader != null) {
                        uapiReader.onDisconnected();
                    } else {
                        reading = false;
                        uapiMode = false;
                        setOperationState("Соединение разорвано", readProgress == null ? 0 : readProgress.getProgress(), false);
                    }
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt source, int status) {
            runOnUiThread(() -> {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Service discovery error: " + status);
                    if (uapiMode && uapiReader != null) uapiReader.onDisconnected();
                    else {
                        reading = false;
                        uapiMode = false;
                        setOperationState("Ошибка обнаружения служб · " + status, 0, false);
                    }
                    return;
                }
                if (batteryMonitorMode) {
                    BluetoothGattService batteryService = source.getService(BATTERY_SERVICE_UUID);
                    batteryLevelCharacteristic = batteryService == null ? null :
                        batteryService.getCharacteristic(BATTERY_LEVEL_UUID);
                    if (batteryLevelCharacteristic == null ||
                            (batteryLevelCharacteristic.getProperties() &
                                BluetoothGattCharacteristic.PROPERTY_READ) == 0) {
                        log("Battery Service 0x180F / READ 0x2A19 не найдены. Мониторинг невозможен.");
                        stopBatteryMonitor(true);
                        return;
                    }
                    log("Battery Service найдена. Начинаю чтение 0x2A19.");
                    try {
                        if (!source.readCharacteristic(batteryLevelCharacteristic)) {
                            log("Не удалось начать первое чтение уровня заряда.");
                            scheduleBatteryPoll();
                        }
                    } catch (SecurityException e) {
                        log("Ошибка доступа к чтению заряда: " + e.getMessage());
                        stopBatteryMonitor(true);
                    }
                    return;
                }
                if (uapiMode) {
                    BluetoothGattService uug = source.getService(UUID.fromString(
                        "2141e100-213a-11e6-b67b-9e71128cae77"));
                    uapiReader = new SonyUapiReader(new SonyUapiReader.Listener() {
                        @Override public void onLog(String message) {
                            log(message);
                        }
                        @Override public void onComplete(boolean success, String message) {
                            runOnUiThread(() -> {
                                reading = false;
                                uapiMode = false;
                                setOperationState(message, success ? 100 : 0, false);
                            });
                        }
                    });
                    if (uug == null) {
                        log("UAPI остановлен: служба Sony UUG 2141e100 не обнаружена.");
                    }
                    uapiReader.start(source, uug);
                    return;
                }
                log("\n=== GATT SERVICES ===");
                readQueue.clear();
                for (BluetoothGattService service : source.getServices()) {
                    log("SERVICE " + service.getUuid() + " instance=0x" + String.format(Locale.US, "%04X", service.getInstanceId()) + " type=" + service.getType());
                    if (service.getUuid().equals(UUID.fromString(
                            "00001812-0000-1000-8000-00805f9b34fb"))) {
                        log("  HID READs исключены: Android требует BLUETOOTH_PRIVILEGED.");
                    }
                    for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                        int p = c.getProperties();
                        log("  CHAR " + c.getUuid() + " instance=0x" + String.format(Locale.US, "%04X", c.getInstanceId()) + " properties=" + properties(p));

                        // Android protects parts of the HID service (0x1812) with
                        // BLUETOOTH_PRIVILEGED. Attempting these reads can leave the
                        // GATT client unable to start subsequent reads on some stacks.
                        UUID serviceUuid = service.getUuid();
                        if (serviceUuid.equals(UUID.fromString(
                                "00001812-0000-1000-8000-00805f9b34fb"))) {
                            if ((p & BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
                                log("  SKIP READ " + c.getUuid() +
                                    " — HID service is Android-privileged.");
                            }
                            continue;
                        }

                        // ATVV is a voice-control transport, not a static configuration store.
                        // Reading its vendor characteristics triggered BLUETOOTH_PRIVILEGED
                        // on this Android build and prevented later generic READ requests.
                        if (serviceUuid.equals(UUID.fromString(
                                "ab5e0001-5a21-4f05-bc7d-af01f617b664"))) {
                            if ((p & BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
                                log("  SKIP READ " + c.getUuid() +
                                    " — ATVV voice transport is excluded from generic reads.");
                            }
                            continue;
                        }

                        if ((p & BluetoothGattCharacteristic.PROPERTY_READ) != 0) readQueue.add(c);
                    }
                }
                log("\n=== READ-ONLY CHARACTERISTIC READS ===");
                readTotal = readQueue.size();
                readFinished = 0;
                readSucceeded = 0;
                readSkipped = 0;
                log("В очереди READ-характеристик: " + readTotal);
                reading = true;
                setOperationState(readTotal == 0 ? "Чтение завершено · доступных READ нет" :
                    "Чтение GATT · 0 из " + readTotal, 0, true);
                readNext();
            });
        }

        @Override public void onDescriptorWrite(BluetoothGatt source,
                BluetoothGattDescriptor descriptor, int status) {
            runOnUiThread(() -> {
                if (uapiMode && uapiReader != null) uapiReader.onDescriptorWrite(descriptor, status);
            });
        }

        @Override public void onCharacteristicWrite(BluetoothGatt source,
                BluetoothGattCharacteristic characteristic, int status) {
            runOnUiThread(() -> {
                if (uapiMode && uapiReader != null) uapiReader.onCharacteristicWrite(characteristic, status);
            });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt source,
                BluetoothGattCharacteristic characteristic) {
            byte[] value = characteristic.getValue();
            byte[] copy = value == null ? null : value.clone();
            runOnUiThread(() -> {
                if (uapiMode && uapiReader != null) {
                    if (characteristic != null && !characteristic.getUuid().toString().equals(
                            "2141e101-213a-11e6-b67b-9e71128cae77")) {
                        log("UAPI callback от другой характеристики: " + characteristic.getUuid());
                    }
                    uapiReader.onCharacteristicChanged(characteristic, copy);
                }
            });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt source,
                BluetoothGattCharacteristic characteristic, byte[] value) {
            byte[] copy = value == null ? null : value.clone();
            runOnUiThread(() -> {
                if (uapiMode && uapiReader != null) {
                    if (characteristic != null && !characteristic.getUuid().toString().equals(
                            "2141e101-213a-11e6-b67b-9e71128cae77")) {
                        log("UAPI callback от другой характеристики: " + characteristic.getUuid());
                    }
                    uapiReader.onCharacteristicChanged(characteristic, copy);
                }
            });
        }

        @Override public void onCharacteristicRead(BluetoothGatt source,
                BluetoothGattCharacteristic characteristic, int status) {
            byte[] value = characteristic.getValue();
            runOnUiThread(() -> {
                log("READ " + characteristic.getUuid() + " status=" + status +
                    (status == BluetoothGatt.GATT_SUCCESS ? " value=" + hex(value) +
                    " text=\"" + printable(value) + "\"" : ""));
                if (batteryMonitorMode && characteristic.getUuid().equals(BATTERY_LEVEL_UUID)) {
                    handleBatteryRead(value, status);
                    return;
                }
                readFinished++;
                if (status == BluetoothGatt.GATT_SUCCESS) readSucceeded++; else readSkipped++;
                updateReadProgress();
                readNext();
            });
        }

        @Override public void onCharacteristicRead(BluetoothGatt source,
                BluetoothGattCharacteristic characteristic, byte[] value, int status) {
            runOnUiThread(() -> {
                if (batteryMonitorMode && characteristic.getUuid().equals(BATTERY_LEVEL_UUID)) {
                    handleBatteryRead(value, status);
                    return;
                }
                log("READ " + characteristic.getUuid() + " status=" + status +
                    (status == BluetoothGatt.GATT_SUCCESS ? " value=" + hex(value) +
                    " text=\"" + printable(value) + "\"" : ""));
                readFinished++;
                if (status == BluetoothGatt.GATT_SUCCESS) readSucceeded++; else readSkipped++;
                updateReadProgress();
                readNext();
            });
        }
    };

    private void readNext() {
        if (!reading || gatt == null) return;

        // Skip characteristics that Android refuses to read, but keep the queue alive.
        // A loop avoids recursive calls when several characteristics are inaccessible.
        while (reading && gatt != null) {
            BluetoothGattCharacteristic c = readQueue.poll();
            if (c == null) {
                reading = false;
                log("Чтение завершено. Успешно: " + readSucceeded + ", пропущено/ошибок: " +
                    readSkipped + ". Записей не выполнялось.");
                setOperationState("ЧТЕНИЕ ЗАВЕРШЕНО · " + readSucceeded + "/" + readTotal +
                    " успешно · " + readSkipped + " пропущено", 100, false);
                return;
            }

            try {
                if (gatt.readCharacteristic(c)) {
                    // The next characteristic is read from the GATT callback.
                    return;
                }
                log("Не удалось начать READ " + c.getUuid() + "; пропускаю.");
                readFinished++;
                readSkipped++;
                updateReadProgress();
            } catch (SecurityException e) {
                log("READ permission error для " + c.getUuid() + "; пропускаю характеристику: " +
                    e.getMessage());
                readFinished++;
                readSkipped++;
                updateReadProgress();
            }
        }
    }

    private void resetReadCounters() {
        readTotal = 0;
        readFinished = 0;
        readSucceeded = 0;
        readSkipped = 0;
    }

    private void updateReadProgress() {
        int percent = readTotal == 0 ? 0 : Math.min(100, readFinished * 100 / readTotal);
        String label = "Чтение GATT · " + readFinished + " из " + readTotal +
            " · успешно " + readSucceeded + " · пропущено " + readSkipped;
        setOperationState(label, percent, true);
    }

    private void setOperationState(String message, int percent, boolean busy) {
        runOnUiThread(() -> {
            if (statusView != null) statusView.setText(message);
            if (readProgress != null) {
                readProgress.setIndeterminate(busy && percent == 0 && message.contains("…"));
                readProgress.setProgress(Math.max(0, Math.min(100, percent)));
            }
            if (connectButton != null) {
                connectButton.setEnabled(!busy);
                connectButton.setText(busy ? "Выполняется…" : "Подключить и прочитать GATT");
            }
            if (uapiButton != null) {
                uapiButton.setEnabled(!busy);
                uapiButton.setText(busy ? "UAPI выполняется…" : "Безопасная проверка UAPI");
            }
            if (batteryMonitorButton != null) {
                batteryMonitorButton.setEnabled(true);
                batteryMonitorButton.setText(batteryMonitorMode ?
                    "Остановить мониторинг заряда" : "Мониторить заряд · 5 мин");
            }
            if (refreshButton != null) refreshButton.setEnabled(!busy);
            if (saveButton != null) saveButton.setEnabled(!busy && report.length() > 0);
            if (copyButton != null) copyButton.setEnabled(report.length() > 0);
        });
    }

    private void copyReport() {
        if (report.length() == 0) {
            Toast.makeText(this, "Пока нечего копировать", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (clipboard == null) throw new IllegalStateException("Буфер обмена недоступен");
            clipboard.setPrimaryClip(ClipData.newPlainText("BLE RC Tool report", report.toString()));
            Toast.makeText(this, "Полный отчёт скопирован", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "Ошибка копирования: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void saveReport() {
        if (reading) {
            Toast.makeText(this, "Дождись завершения чтения", Toast.LENGTH_SHORT).show();
            return;
        }
        if (report.length() == 0) {
            Toast.makeText(this, "Пока нечего сохранять", Toast.LENGTH_SHORT).show();
            return;
        }
        pendingReport = report.toString();
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TITLE, "ble-rc-tool-report-" + stamp + ".txt");
        try {
            startActivityForResult(intent, REQ_SAVE_REPORT);
        } catch (Exception e) {
            Toast.makeText(this, "Не удалось открыть выбор места сохранения: " + e.getMessage(),
                Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_SAVE_REPORT || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null || pendingReport == null) return;
        try (OutputStream stream = getContentResolver().openOutputStream(uri, "wt")) {
            if (stream == null) throw new IllegalStateException("Не удалось открыть файл для записи");
            stream.write(pendingReport.getBytes(StandardCharsets.UTF_8));
            stream.flush();
            Toast.makeText(this, "Отчёт сохранён", Toast.LENGTH_LONG).show();
            setOperationState("Отчёт сохранён", readProgress == null ? 100 : readProgress.getProgress(), false);
        } catch (Exception e) {
            Toast.makeText(this, "Ошибка сохранения: " + e.getMessage(), Toast.LENGTH_LONG).show();
        } finally {
            pendingReport = null;
        }
    }

    private static String properties(int p) {
        List<String> a = new ArrayList<>();
        if ((p & 0x02) != 0) a.add("READ");
        if ((p & 0x04) != 0) a.add("WRITE_NO_RESPONSE");
        if ((p & 0x08) != 0) a.add("WRITE");
        if ((p & 0x10) != 0) a.add("NOTIFY");
        if ((p & 0x20) != 0) a.add("INDICATE");
        if ((p & 0x40) != 0) a.add("SIGNED_WRITE");
        return a.isEmpty() ? "NONE" : String.join("|", a);
    }

    private static String stateName(int s) {
        if (s == BluetoothProfile.STATE_CONNECTED) return "CONNECTED";
        if (s == BluetoothProfile.STATE_DISCONNECTED) return "DISCONNECTED";
        if (s == BluetoothProfile.STATE_CONNECTING) return "CONNECTING";
        return "DISCONNECTING";
    }

    private static String hex(byte[] b) {
        if (b == null) return "(null)";
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.US, "%02X ", x & 255));
        return s.toString().trim();
    }

    private static String printable(byte[] b) {
        if (b == null) return "";
        StringBuilder s = new StringBuilder();
        for (byte x : b) {
            int v = x & 255;
            s.append(v >= 32 && v < 127 ? (char) v : '.');
        }
        return s.toString();
    }

    private void log(String line) {
        String stamp = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String entry = stamp + "  " + line;
        report.append(entry).append('\n');
        runOnUiThread(() -> {
            if (copyButton != null) copyButton.setEnabled(report.length() > 0);
            if (saveButton != null && !reading) saveButton.setEnabled(report.length() > 0);
        });
    }

    private void closeGatt() {
        batteryMonitorMode = false;
        batteryHandler.removeCallbacks(batteryPoll);
        batteryLevelCharacteristic = null;
        if (uapiReader != null) {
            uapiReader.cancel();
            uapiReader = null;
        }
        uapiMode = false;
        if (gatt != null) {
            try { gatt.disconnect(); gatt.close(); } catch (SecurityException ignored) {}
            gatt = null;
        }
    }

    @Override protected void onDestroy() {
        closeGatt();
        super.onDestroy();
    }
}
