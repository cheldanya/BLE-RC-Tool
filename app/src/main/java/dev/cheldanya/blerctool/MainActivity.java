package dev.cheldanya.blerctool;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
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
    private TextView output;
    private final List<BluetoothDevice> bonded = new ArrayList<>();
    private final ArrayDeque<BluetoothGattCharacteristic> readQueue = new ArrayDeque<>();
    private BluetoothGatt gatt;
    private final StringBuilder report = new StringBuilder();
    private String pendingReport;
    private boolean reading = false;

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
        subtitle.setText("Диагностика Sony BLE Remote · READ ONLY");
        subtitle.setTextColor(getColor(R.color.md_secondary));
        subtitle.setTextSize(14);
        LinearLayout.LayoutParams subtitleLp = new LinearLayout.LayoutParams(-1, -2);
        subtitleLp.topMargin = dp(4);
        subtitleLp.bottomMargin = dp(16);
        root.addView(subtitle, subtitleLp);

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

        MaterialButton refresh = button("Обновить список устройств", false);
        root.addView(refresh, withBottomMargin(refresh, 8));
        refresh.setOnClickListener(v -> refreshBonded());

        MaterialButton connect = button("Подключить и прочитать GATT", true);
        root.addView(connect, withBottomMargin(connect, 8));
        connect.setOnClickListener(v -> connectSelected());

        MaterialButton save = button("Сохранить отчёт в файл", false);
        root.addView(save, withBottomMargin(save, 14));
        save.setOnClickListener(v -> saveReport());

        MaterialCardView logCard = card();
        LinearLayout logContent = column();
        logContent.setPadding(dp(16), dp(12), dp(16), dp(12));

        TextView logTitle = new TextView(this);
        logTitle.setText("ЖУРНАЛ");
        logTitle.setTextColor(getColor(R.color.md_secondary));
        logTitle.setTextSize(12);
        logContent.addView(logTitle);

        output = new TextView(this);
        output.setTextColor(getColor(R.color.md_on_surface));
        output.setTextSize(12);
        output.setTypeface(android.graphics.Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
        output.setText("Ожидание. Выбери уже сопряжённый пульт и нажми подключение.\n");
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(output);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(-1, 0, 1);
        scrollLp.topMargin = dp(10);
        logContent.addView(scroll, scrollLp);
        logCard.addView(logContent);
        root.addView(logCard, new LinearLayout.LayoutParams(-1, 0, 1));

        setContentView(root);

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
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
            getColor(primary ? R.color.md_primary_container : R.color.md_surface_container_high)));
        button.setTextColor(getColor(primary ? R.color.md_on_primary_container : R.color.md_on_surface));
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
        BluetoothDevice device = bonded.get(devices.getSelectedItemPosition());
        try {
            log("Подключение к " + device.getAddress() + " (LE transport)...");
            gatt = device.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException e) {
            log("Ошибка доступа Bluetooth: " + e);
        }
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt source, int status, int newState) {
            runOnUiThread(() -> {
                log("Connection state: status=" + status + ", state=" + stateName(newState));
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("GATT connection failed.");
                    return;
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    log("Подключено. Запрашиваю обнаружение служб...");
                    source.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    reading = false;
                    readQueue.clear();
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt source, int status) {
            runOnUiThread(() -> {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Service discovery error: " + status);
                    return;
                }
                log("\n=== GATT SERVICES ===");
                readQueue.clear();
                for (BluetoothGattService service : source.getServices()) {
                    log("SERVICE " + service.getUuid() + " type=" + service.getType());
                    if (service.getUuid().equals(UUID.fromString(
                            "00001812-0000-1000-8000-00805f9b34fb"))) {
                        log("  HID READs исключены: Android требует BLUETOOTH_PRIVILEGED.");
                    }
                    for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                        int p = c.getProperties();
                        log("  CHAR " + c.getUuid() + " properties=" + properties(p));

                        // Android protects parts of the HID service (0x1812) with
                        // BLUETOOTH_PRIVILEGED. Attempting these reads can leave the
                        // GATT client unable to start subsequent reads on some stacks.
                        if (service.getUuid().equals(UUID.fromString(
                                "00001812-0000-1000-8000-00805f9b34fb"))) {
                            if ((p & BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
                                log("  SKIP READ " + c.getUuid() +
                                    " — HID service is Android-privileged.");
                            }
                            continue;
                        }

                        if ((p & BluetoothGattCharacteristic.PROPERTY_READ) != 0) readQueue.add(c);
                    }
                }
                log("\n=== READ-ONLY CHARACTERISTIC READS ===");
                log("В очереди READ-характеристик: " + readQueue.size());
                reading = true;
                readNext();
            });
        }

        @Override public void onCharacteristicRead(BluetoothGatt source,
                BluetoothGattCharacteristic characteristic, int status) {
            byte[] value = characteristic.getValue();
            runOnUiThread(() -> {
                log("READ " + characteristic.getUuid() + " status=" + status +
                    (status == BluetoothGatt.GATT_SUCCESS ? " value=" + hex(value) +
                    " text=\"" + printable(value) + "\"" : ""));
                readNext();
            });
        }

        @Override public void onCharacteristicRead(BluetoothGatt source,
                BluetoothGattCharacteristic characteristic, byte[] value, int status) {
            runOnUiThread(() -> {
                log("READ " + characteristic.getUuid() + " status=" + status +
                    (status == BluetoothGatt.GATT_SUCCESS ? " value=" + hex(value) +
                    " text=\"" + printable(value) + "\"" : ""));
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
                log("Чтение завершено. Недоступные характеристики пропущены; записей не выполнялось.");
                return;
            }

            try {
                if (gatt.readCharacteristic(c)) {
                    // The next characteristic is read from the GATT callback.
                    return;
                }
                log("Не удалось начать READ " + c.getUuid() + "; пропускаю.");
            } catch (SecurityException e) {
                log("READ permission error для " + c.getUuid() + "; пропускаю характеристику: " +
                    e.getMessage());
            }
        }
    }

    private void saveReport() {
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
            if (output != null) output.append(entry + "\n");
        });
    }

    private void closeGatt() {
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
