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
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public class MainActivity extends Activity {
    private static final int REQ_CONNECT = 7001;
    private static final UUID DEVICE_INFO = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb");
    private static final UUID[] INFO_CHARS = new UUID[] {
        UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("00002a50-0000-1000-8000-00805f9b34fb")
    };

    private Spinner devices;
    private TextView output;
    private final List<BluetoothDevice> bonded = new ArrayList<>();
    private final ArrayDeque<BluetoothGattCharacteristic> readQueue = new ArrayDeque<>();
    private BluetoothGatt gatt;
    private StringBuilder report = new StringBuilder();
    private boolean reading = false;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(20, 20, 20, 20);

        TextView title = new TextView(this);
        title.setText("BLE RC Tool — READ ONLY");
        title.setTextSize(22);
        root.addView(title);

        TextView note = new TextView(this);
        note.setText("Только уже сопряжённые устройства. Запись, pairing и уведомления отключены.");
        root.addView(note);

        devices = new Spinner(this);
        root.addView(devices);

        Button refresh = new Button(this);
        refresh.setText("Обновить список сопряжённых");
        root.addView(refresh);
        refresh.setOnClickListener(v -> refreshBonded());

        Button connect = new Button(this);
        connect.setText("Подключить и прочитать GATT");
        root.addView(connect);
        connect.setOnClickListener(v -> connectSelected());

        Button share = new Button(this);
        share.setText("Поделиться отчётом");
        root.addView(share);
        share.setOnClickListener(v -> shareReport());

        output = new TextView(this);
        output.setTextIsSelectable(true);
        output.setTextSize(12);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(output);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);

        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_CONNECT);
        } else {
            refreshBonded();
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_CONNECT && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) refreshBonded();
        else log("Нет разрешения Nearby devices / BLUETOOTH_CONNECT.");
    }

    private void refreshBonded() {
        try {
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) { log("Bluetooth выключен или адаптер недоступен."); return; }
            bonded.clear();
            for (BluetoothDevice d : adapter.getBondedDevices()) bonded.add(d);
            List<String> labels = new ArrayList<>();
            for (BluetoothDevice d : bonded) {
                String name;
                try { name = d.getName(); } catch (SecurityException e) { name = null; }
                labels.add((name == null ? "(без имени)" : name) + "  [" + d.getAddress() + "]");
            }
            if (labels.isEmpty()) labels.add("Нет сопряжённых устройств");
            devices.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, labels));
            log("Найдено сопряжённых устройств: " + bonded.size() + ". BLE-сканирование не выполнялось.");
        } catch (SecurityException e) { log("Нет BLUETOOTH_CONNECT: " + e); }
    }

    private void connectSelected() {
        if (bonded.isEmpty() || devices.getSelectedItemPosition() >= bonded.size()) { log("Сначала выбери сопряжённый пульт."); return; }
        closeGatt();
        BluetoothDevice device = bonded.get(devices.getSelectedItemPosition());
        try {
            log("Подключение к " + device.getAddress() + " (LE transport)...");
            gatt = device.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException e) { log("Ошибка доступа Bluetooth: " + e); }
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt source, int status, int newState) {
            runOnUiThread(() -> {
                log("Connection state: status=" + status + ", state=" + stateName(newState));
                if (status != BluetoothGatt.GATT_SUCCESS) { log("GATT connection failed."); return; }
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
                if (status != BluetoothGatt.GATT_SUCCESS) { log("Service discovery error: " + status); return; }
                log("\n=== GATT SERVICES ===");
                readQueue.clear();
                for (BluetoothGattService service : source.getServices()) {
                    log("SERVICE " + service.getUuid() + " type=" + service.getType());
                    for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                        int p = c.getProperties();
                        log("  CHAR " + c.getUuid() + " properties=" + properties(p));
                        if ((p & BluetoothGattCharacteristic.PROPERTY_READ) != 0) readQueue.add(c);
                    }
                }
                log("\n=== READ-ONLY CHARACTERISTIC READS ===");
                log("В очереди READ-характеристик: " + readQueue.size());
                reading = true;
                readNext();
            });
        }

        @Override public void onCharacteristicRead(BluetoothGatt source, BluetoothGattCharacteristic characteristic, int status) {
            byte[] value = characteristic.getValue();
            runOnUiThread(() -> {
                log("READ " + characteristic.getUuid() + " status=" + status +
                    (status == BluetoothGatt.GATT_SUCCESS ? " value=" + hex(value) + " text=\"" + printable(value) + "\"" : ""));
                readNext();
            });
        }

        @Override public void onCharacteristicRead(BluetoothGatt source, BluetoothGattCharacteristic characteristic, byte[] value, int status) {
            runOnUiThread(() -> {
                log("READ " + characteristic.getUuid() + " status=" + status +
                    (status == BluetoothGatt.GATT_SUCCESS ? " value=" + hex(value) + " text=\"" + printable(value) + "\"" : ""));
                readNext();
            });
        }
    };

    private void readNext() {
        if (!reading || gatt == null) return;
        BluetoothGattCharacteristic c = readQueue.poll();
        if (c == null) { reading = false; log("Чтение завершено. Никаких записей не выполнялось."); return; }
        try {
            boolean started;
            if (Build.VERSION.SDK_INT >= 33) started = gatt.readCharacteristic(c);
            else started = gatt.readCharacteristic(c);
            if (!started) {
                log("Не удалось начать READ " + c.getUuid() + "; пропускаю.");
                runOnUiThread(this::readNext);
            }
        } catch (SecurityException e) {
            log("READ permission error: " + e);
            reading = false;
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
        for (byte x : b) { int v=x&255; s.append(v>=32 && v<127 ? (char)v : '.'); }
        return s.toString();
    }
    private void log(String line) {
        String stamp = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String entry = stamp + "  " + line;
        report.append(entry).append('\n');
        runOnUiThread(() -> output.append(entry + "\n"));
    }
    private void shareReport() {
        String text = report.toString();
        android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(android.content.Intent.EXTRA_SUBJECT, "BLE RC Tool GATT report");
        intent.putExtra(android.content.Intent.EXTRA_TEXT, text);
        startActivity(android.content.Intent.createChooser(intent, "Поделиться отчётом"));
    }
    private void closeGatt() {
        if (gatt != null) {
            try { gatt.disconnect(); gatt.close(); } catch (SecurityException ignored) {}
            gatt = null;
        }
    }
    @Override protected void onDestroy() { closeGatt(); super.onDestroy(); }
}
