package dev.cheldanya.blerctool;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Strict read-only Sony UAPI client for the RMF-TX800P investigation.
 *
 * The only ATT writes performed here are:
 * - CCCD notification enable/disable;
 * - UAPI session open/close (0x41 / 0x42);
 * - exact read requests (0x01 with 20 09, 0x4E, 0x4C for IDs returned by 0x4E).
 *
 * There is deliberately no generic command/payload API and no write-record,
 * map-selection, delete, or IR-transmit implementation.
 */
final class SonyUapiReader {
    interface Listener {
        void onLog(String message);
        void onComplete(boolean success, String message);
    }

    private static final UUID SERVICE_UUID = UUID.fromString("2141e100-213a-11e6-b67b-9e71128cae77");
    private static final UUID NOTIFY_UUID = UUID.fromString("2141e101-213a-11e6-b67b-9e71128cae77");
    private static final UUID SECONDARY_NOTIFY_UUID = UUID.fromString("2141e103-213a-11e6-b67b-9e71128cae77");
    private static final UUID WRITE_UUID = UUID.fromString("2141e102-213a-11e6-b67b-9e71128cae77");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final int FEATURE = 0x13;
    private static final int MAX_RECORDS = 64;
    // First TX800P contact is deliberately limited to session + scalar/list reads.
    // Enable record bodies only after reviewing a successful probe report.
    private static final boolean READ_RECORD_BODIES = false;
    private static final int MAX_RECORD_BYTES = 512;
    private static final int MAX_FRAME_BYTES = 20;
    private static final long OP_TIMEOUT_MS = 7000L;

    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic notifyCharacteristic;
    private BluetoothGattCharacteristic secondaryNotifyCharacteristic;
    private BluetoothGattCharacteristic writeCharacteristic;
    private BluetoothGattDescriptor pendingCccd;
    private final List<BluetoothGattCharacteristic> notifyTargets = new ArrayList<>();
    private final List<BluetoothGattCharacteristic> localNotifyTargets = new ArrayList<>();
    private final List<BluetoothGattCharacteristic> enabledNotifyTargets = new ArrayList<>();
    private final List<BluetoothGattDescriptor> disableDescriptors = new ArrayList<>();
    private int notifyEnableIndex;
    private int notifyDisableIndex;

    private boolean active;
    private boolean sessionOpen;
    private boolean closingAfterError;
    private boolean notificationsEnabled;
    private boolean openAttempted;
    private boolean closeAttempted;
    private boolean sessionCloseConfirmed;
    private boolean forceDisconnect;
    private boolean finishSuccess;
    private String finishMessage = "UAPI завершён.";
    private int sequence;

    private Pending pending;
    private Runnable timeoutRunnable;
    private String currentOperation = "";

    private int fragmentSequence = -1;
    private int fragmentFeature = -1;
    private int fragmentRemaining = -1;
    private ByteArrayOutputStream fragmentBuffer;

    private final List<Integer> recordIds = new ArrayList<>();
    private int recordIndex;
    private int recordsRead;
    private long activeMapValue = -1L;

    SonyUapiReader(Listener listener) {
        this.listener = listener;
    }

    boolean start(BluetoothGatt connectedGatt, BluetoothGattService service) {
        active = true;
        if (connectedGatt == null || service == null || !SERVICE_UUID.equals(service.getUuid())) {
            finish(false, "UAPI остановлен: служба Sony UUG не найдена.");
            return false;
        }
        gatt = connectedGatt;
        notifyCharacteristic = service.getCharacteristic(NOTIFY_UUID);
        secondaryNotifyCharacteristic = service.getCharacteristic(SECONDARY_NOTIFY_UUID);
        writeCharacteristic = service.getCharacteristic(WRITE_UUID);

        if (notifyCharacteristic == null || writeCharacteristic == null) {
            finish(false, "UAPI остановлен: отсутствует обязательная характеристика e101 NOTIFY или e102 WRITE.");
            return false;
        }
        int notifyProps = notifyCharacteristic.getProperties();
        int writeProps = writeCharacteristic.getProperties();
        if ((notifyProps & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) {
            finish(false, "UAPI остановлен: e101 не объявляет NOTIFY.");
            return false;
        }
        if ((writeProps & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) == 0) {
            finish(false, "UAPI остановлен: e102 не объявляет WRITE_NO_RESPONSE.");
            return false;
        }

        notifyTargets.clear();
        localNotifyTargets.clear();
        enabledNotifyTargets.clear();
        disableDescriptors.clear();
        addNotifyTarget(notifyCharacteristic, true);
        if (!active) return false;
        addNotifyTarget(secondaryNotifyCharacteristic, false);
        if (!active) return false;
        if (notifyTargets.isEmpty()) {
            finish(false, "UAPI остановлен: не найдено ни одной доступной NOTIFY-характеристики.");
            return false;
        }

        log("UAPI: найдена служба " + SERVICE_UUID);
        log("UAPI TX: " + WRITE_UUID + " (WRITE_NO_RESPONSE)");
        log("UAPI NOTIFY targets: " + notifyTargets.size() +
            " · e101 обязательный, e103 диагностический");
        log("UAPI allowlist включён; произвольные команды и payload недоступны.");
        notifyEnableIndex = 0;
        enableNextNotification();
        return true;
    }

    void onDescriptorWrite(BluetoothGattDescriptor descriptor, int status) {
        if (!active || descriptor != pendingCccd) return;
        cancelTimeout();

        if ("disable".equals(currentOperation)) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Предупреждение: CCCD disable завершился с GATT status=" + status);
                forceDisconnect = true;
            }
            currentOperation = "";
            notifyDisableIndex++;
            disableNextNotification();
            return;
        }

        if (!"enable".equals(currentOperation)) return;
        currentOperation = "";
        BluetoothGattCharacteristic target = notifyEnableIndex < notifyTargets.size()
            ? notifyTargets.get(notifyEnableIndex) : null;

        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("CCCD enable для " + (target == null ? "(unknown)" : target.getUuid()) +
                " завершился с GATT status=" + status);
            if (target == notifyCharacteristic) {
                fail("Не удалось включить обязательный UAPI NOTIFY e101, GATT status=" + status);
                return;
            }
            if (target != null) disableLocalNotification(target);
            notifyEnableIndex++;
            enableNextNotification();
            return;
        }

        if (target != null) {
            enabledNotifyTargets.add(target);
            log("CCCD NOTIFY включён: " + target.getUuid());
        }
        notifyEnableIndex++;
        enableNextNotification();
    }

    void onCharacteristicWrite(BluetoothGattCharacteristic characteristic, int status) {
        if (!active || characteristic != writeCharacteristic || pending == null) return;
        log("UAPI GATT write callback: status=" + status + " command=0x" +
            String.format(Locale.US, "%02X", pending.command) +
            " seq=" + pending.sequence);
        if (status != BluetoothGatt.GATT_SUCCESS) {
            cancelTimeout();
            pending = null;
            fail("GATT write UAPI завершился с ошибкой status=" + status);
            return;
        }
        pending.writeDone = true;
        maybeCompleteRequest();
    }

    void onCharacteristicChanged(BluetoothGattCharacteristic characteristic, byte[] value) {
        if (!active || value == null) return;
        if (characteristic != notifyCharacteristic && characteristic != secondaryNotifyCharacteristic) {
            log("UAPI NOTIFY: callback от неподписанной характеристики " +
                (characteristic == null ? "(null)" : characteristic.getUuid()));
            return;
        }
        log("UAPI NOTIFY raw [" + characteristic.getUuid() + "] (" +
            value.length + " B): " + hex(value));
        parseNotification(value);
    }

    void onDisconnected() {
        if (!active) return;
        cancelTimeout();
        pending = null;
        sessionOpen = false;
        finish(false, "UAPI прерван: BLE-соединение разорвано.");
    }

    void cancel() {
        cancelTimeout();
        active = false;
        pending = null;
        if (gatt != null) {
            for (BluetoothGattCharacteristic characteristic : new ArrayList<>(localNotifyTargets)) {
                try { gatt.setCharacteristicNotification(characteristic, false); }
                catch (SecurityException ignored) {}
            }
            localNotifyTargets.clear();
        }
    }

    private void addNotifyTarget(BluetoothGattCharacteristic characteristic, boolean required) {
        if (characteristic == null) {
            log("UAPI NOTIFY " + (required ? "обязательная e101" : "дополнительная e103") +
                ": характеристика отсутствует.");
            if (required) finish(false, "UAPI остановлен: характеристика e101 отсутствует.");
            return;
        }
        int properties = characteristic.getProperties();
        BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CCCD_UUID);
        log("UAPI NOTIFY candidate: " + characteristic.getUuid() +
            " instance=0x" + String.format(Locale.US, "%04X", characteristic.getInstanceId()) +
            " properties=0x" + String.format(Locale.US, "%02X", properties) +
            " CCCD=" + (descriptor == null ? "absent" : descriptor.getUuid().toString()));
        if ((properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) {
            log("UAPI NOTIFY пропущен: характеристика не объявляет NOTIFY.");
            if (required) finish(false, "UAPI остановлен: e101 не поддерживает NOTIFY.");
            return;
        }
        if (descriptor == null) {
            log("UAPI NOTIFY пропущен: CCCD отсутствует.");
            if (required) finish(false, "UAPI остановлен: у e101 нет CCCD.");
            return;
        }
        notifyTargets.add(characteristic);
    }

    private void enableNextNotification() {
        if (!active) return;
        if (notifyEnableIndex >= notifyTargets.size()) {
            notificationsEnabled = !enabledNotifyTargets.isEmpty();
            StringBuilder enabled = new StringBuilder();
            for (BluetoothGattCharacteristic characteristic : enabledNotifyTargets) {
                if (enabled.length() > 0) enabled.append(", ");
                enabled.append(characteristic.getUuid());
            }
            log("UAPI NOTIFY подписки активны: [" + enabled + "].");
            log("Открываю служебную сессию 0x41.");
            sendRequest(0x41, new byte[0], "открытие сессии");
            return;
        }

        BluetoothGattCharacteristic target = notifyTargets.get(notifyEnableIndex);
        try {
            if (!gatt.setCharacteristicNotification(target, true)) {
                log("Android не включил локальную NOTIFY-подписку для " + target.getUuid());
                if (target == notifyCharacteristic) {
                    fail("Android не включил обязательную NOTIFY-подписку e101.");
                    return;
                }
                notifyEnableIndex++;
                enableNextNotification();
                return;
            }
            if (!localNotifyTargets.contains(target)) localNotifyTargets.add(target);
            pendingCccd = target.getDescriptor(CCCD_UUID);
            writeCccd(pendingCccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
                "включение NOTIFY " + target.getUuid());
        } catch (SecurityException e) {
            if (target == notifyCharacteristic) {
                fail("Нет доступа к обязательному GATT NOTIFY e101: " + e.getMessage());
            } else {
                log("Нет доступа к дополнительному NOTIFY e103: " + e.getMessage());
                notifyEnableIndex++;
                enableNextNotification();
            }
        }
    }

    private void writeCccd(BluetoothGattDescriptor descriptor, byte[] value, String operation) {
        pendingCccd = descriptor;
        currentOperation = operation.contains("disable") ? "disable" : "enable";
        scheduleTimeout("CCCD " + operation);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                int result = gatt.writeDescriptor(descriptor, value);
                if (result != 0) {
                    cancelTimeout();
                    if ("disable".equals(currentOperation)) {
                        log("Не удалось поставить CCCD disable в очередь: status=" + result);
                        forceDisconnect = true;
                        notifyDisableIndex = disableDescriptors.size();
                        disableNextNotification();
                    } else {
                        BluetoothGattCharacteristic target = notifyTargets.get(notifyEnableIndex);
                        if (target == notifyCharacteristic) {
                            fail("Не удалось поставить обязательный CCCD e101 в очередь: status=" + result);
                        } else {
                            log("Не удалось поставить дополнительный CCCD e103 в очередь: status=" + result);
                            disableLocalNotification(target);
                            notifyEnableIndex++;
                            enableNextNotification();
                        }
                    }
                }
            } else {
                descriptor.setValue(value);
                if (!gatt.writeDescriptor(descriptor)) {
                    cancelTimeout();
                    if ("disable".equals(currentOperation)) {
                        log("Не удалось поставить CCCD disable в очередь.");
                        forceDisconnect = true;
                        notifyDisableIndex = disableDescriptors.size();
                        disableNextNotification();
                    } else {
                        BluetoothGattCharacteristic target = notifyTargets.get(notifyEnableIndex);
                        if (target == notifyCharacteristic) {
                            fail("Не удалось поставить обязательный CCCD e101 в очередь.");
                        } else {
                            log("Не удалось поставить дополнительный CCCD e103 в очередь.");
                            disableLocalNotification(target);
                            notifyEnableIndex++;
                            enableNextNotification();
                        }
                    }
                }
            }
        } catch (SecurityException e) {
            cancelTimeout();
            if ("disable".equals(currentOperation)) {
                log("Нет доступа для CCCD disable: " + e.getMessage());
                forceDisconnect = true;
                notifyDisableIndex = disableDescriptors.size();
                disableNextNotification();
            } else {
                BluetoothGattCharacteristic target = notifyTargets.get(notifyEnableIndex);
                if (target == notifyCharacteristic) {
                    fail("Нет доступа для обязательного CCCD e101: " + e.getMessage());
                } else {
                    log("Нет доступа для дополнительного CCCD e103: " + e.getMessage());
                    disableLocalNotification(target);
                    notifyEnableIndex++;
                    enableNextNotification();
                }
            }
        }
    }

    private void disableLocalNotification(BluetoothGattCharacteristic characteristic) {
        try {
            if (gatt != null) gatt.setCharacteristicNotification(characteristic, false);
        } catch (SecurityException ignored) {}
        localNotifyTargets.remove(characteristic);
    }

    private void disableNextNotification() {
        if (!active) return;
        if (notifyDisableIndex >= disableDescriptors.size()) {
            currentOperation = "";
            pendingCccd = null;
            finishResult();
            return;
        }
        BluetoothGattDescriptor descriptor = disableDescriptors.get(notifyDisableIndex);
        writeCccd(descriptor, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE,
            "disable NOTIFY " + descriptor.getCharacteristic().getUuid());
    }

    private void sendRequest(int command, byte[] payload, String description) {
        if (!active || gatt == null || pending != null) {
            fail("UAPI остановлен: нарушена последовательность GATT-операций.");
            return;
        }
        if (!isAllowed(command, payload)) {
            fail("Внутренняя блокировка: команда не входит в read-only allowlist.");
            return;
        }

        int seq = sequence & 0xff;
        sequence = (sequence + 1) & 0xff;
        byte[] packet = new byte[5 + payload.length];
        packet[0] = (byte) (4 + payload.length);
        packet[1] = 0;
        packet[2] = (byte) seq;
        packet[3] = (byte) FEATURE;
        packet[4] = (byte) command;
        System.arraycopy(payload, 0, packet, 5, payload.length);

        if (command == 0x41) openAttempted = true;
        if (command == 0x42) closeAttempted = true;
        Pending next = new Pending(command, seq, description, payload);
        pending = next;
        log("UAPI TX [" + description + "] " + hex(packet));
        scheduleTimeout(description);

        try {
            boolean queued;
            if (Build.VERSION.SDK_INT >= 33) {
                int result = gatt.writeCharacteristic(writeCharacteristic, packet,
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                queued = result == 0;
                if (!queued) log("UAPI writeCharacteristic queue status=" + result);
            } else {
                writeCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                writeCharacteristic.setValue(packet);
                queued = gatt.writeCharacteristic(writeCharacteristic);
            }
            if (!queued) {
                cancelTimeout();
                pending = null;
                fail("Android не поставил UAPI-команду в очередь.");
            }
        } catch (SecurityException e) {
            cancelTimeout();
            pending = null;
            fail("Нет доступа для UAPI WRITE: " + e.getMessage());
        }
    }

    private boolean isAllowed(int command, byte[] payload) {
        if (command == 0x41 || command == 0x42 || command == 0x4e) return payload.length == 0;
        if (command == 0x01) return payload.length == 2 && payload[0] == 0x20 && payload[1] == 0x09;
        if (command == 0x4c) {
            if (!READ_RECORD_BODIES || payload.length != 2) return false;
            int id = u16le(payload, 0);
            return id >= 0x0502 && id <= 0x05fe && recordIds.contains(id);
        }
        return false;
    }

    private void parseNotification(byte[] raw) {
        if (raw.length < 5 || raw.length > MAX_FRAME_BYTES || (raw[0] & 0xff) != raw.length - 1) {
            log("UAPI RX: отброшен некорректный кадр (" + raw.length + " байт): " + hex(raw));
            return;
        }
        int flags = raw[1] & 0xff;
        int seq = raw[2] & 0xff;
        int feature = raw[3] & 0xff;
        int commandOrFragment = raw[4] & 0xff;
        int kind = flags & 0x30;

        if (kind == 0x30) {
            if (fragmentBuffer != null) {
                log("UAPI RX: новый фрагментный пакет сбросил незавершённую сборку.");
            }
            fragmentSequence = seq;
            fragmentFeature = feature;
            fragmentRemaining = commandOrFragment - 1;
            fragmentBuffer = new ByteArrayOutputStream();
            fragmentBuffer.write(raw, 5, raw.length - 5);
            if (fragmentBuffer.size() > MAX_RECORD_BYTES + 8) resetFragments();
            return;
        }

        if (kind == 0x20 || kind == 0x10) {
            if (fragmentBuffer == null || seq != fragmentSequence || feature != fragmentFeature ||
                commandOrFragment != fragmentRemaining) {
                log("UAPI RX: несовпадение фрагментов; сборка отброшена: " + hex(raw));
                resetFragments();
                return;
            }
            fragmentBuffer.write(raw, 5, raw.length - 5);
            fragmentRemaining--;
            if (fragmentBuffer.size() > MAX_RECORD_BYTES + 8) {
                log("UAPI RX: превышен лимит размера фрагментного ответа.");
                resetFragments();
                return;
            }
            if (kind == 0x10) {
                byte[] body = fragmentBuffer.toByteArray();
                int remainingAfterFinal = fragmentRemaining;
                resetFragments();
                if (remainingAfterFinal != -1 || body.length < 1) {
                    log("UAPI RX: некорректное завершение фрагментов.");
                    return;
                }
                acceptResponse(seq, feature, body[0] & 0xff, slice(body, 1));
            }
            return;
        }

        if ((flags & 0x40) != 0) {
            log("UAPI RX: служебный кадр пропущен: " + hex(raw));
            return;
        }
        acceptResponse(seq, feature, commandOrFragment, slice(raw, 5));
    }

    private void acceptResponse(int seq, int feature, int command, byte[] payload) {
        if (pending == null || seq != pending.sequence || feature != FEATURE) {
            log("UAPI RX: неожиданный ответ seq=" + seq + " feature=0x" +
                String.format(Locale.US, "%02X", feature) + " cmd=0x" +
                String.format(Locale.US, "%02X", command) + " payload=" + hex(payload));
            return;
        }
        if (pending.responseDone) {
            log("UAPI RX: повторный ответ проигнорирован.");
            return;
        }
        pending.responseDone = true;
        pending.responseCommand = command;
        pending.responsePayload = payload;
        log("UAPI RX [seq=" + seq + "] cmd=0x" +
            String.format(Locale.US, "%02X", command) + " payload=" + hex(payload));
        maybeCompleteRequest();
    }

    private void maybeCompleteRequest() {
        if (pending == null || !pending.writeDone || !pending.responseDone) return;
        cancelTimeout();
        Pending done = pending;
        pending = null;
        handleResponse(done);
    }

    private void handleResponse(Pending request) {
        int response = request.responseCommand;
        byte[] payload = request.responsePayload;

        if (request.command == 0x41) {
            if (response != 0x3f || payload.length != 1 || payload[0] != 0) {
                fail("Пульт не подтвердил открытие UAPI-сессии; дальнейшие команды не отправляю.");
                return;
            }
            sessionOpen = true;
            log("UAPI-сессия открыта. Запрашиваю только параметр 9 (активная карта).");
            sendRequest(0x01, new byte[]{0x20, 0x09}, "чтение параметра 9");
            return;
        }

        if (request.command == 0x01) {
            if (response != 0x01 || payload.length < 3 || payload.length > 6 ||
                (payload[1] & 0xff) != 0x09 || ((payload[0] & 0xc0) != 0)) {
                fail("Ответ параметра 9 не прошёл проверку формата.");
                return;
            }
            activeMapValue = unsignedLittleEndian(payload, 2, payload.length - 2);
            log("Активная карта (параметр 9): 0x" +
                String.format(Locale.US, "%04X", activeMapValue) + " · raw=" + hex(payload));
            sendRequest(0x4e, new byte[0], "получение списка записей");
            return;
        }

        if (request.command == 0x4e) {
            if (response != 0x4f || (payload.length % 2) != 0 || payload.length > 256) {
                fail("Список записей не прошёл проверку формата/размера.");
                return;
            }
            recordIds.clear();
            for (int i = 0; i < payload.length; i += 2) {
                int id = u16le(payload, i);
                if (id >= 0x0502 && id <= 0x05fe && !recordIds.contains(id)) recordIds.add(id);
            }
            if (recordIds.size() > MAX_RECORDS) {
                fail("Найдено " + recordIds.size() + " записей в разрешённом диапазоне; лимит чтения " +
                    MAX_RECORDS + ". Записи не читаю, сессию закрываю.");
                return;
            }
            StringBuilder ids = new StringBuilder();
            for (int id : recordIds) {
                if (ids.length() > 0) ids.append(", ");
                ids.append(String.format(Locale.US, "%04X", id));
            }
            log("Записей в разрешённом диапазоне 0502–05FE: " + recordIds.size() +
                " · IDs: [" + ids + "]");
            recordsRead = 0;
            if (!READ_RECORD_BODIES) {
                log("Защитный первый этап: тела записей 0x4C пока НЕ читаю. Закрываю сессию после списка.");
                sendRequest(0x42, new byte[0], "закрытие сессии после безопасной проверки");
            } else {
                recordIndex = 0;
                readNextRecord();
            }
            return;
        }

        if (request.command == 0x4c) {
            int requestedId = u16le(request.payload, 0);
            if (response != 0x4d || payload.length < 2 || payload.length > MAX_RECORD_BYTES ||
                u16le(payload, 0) != requestedId) {
                fail("Ответ записи 0x" + String.format(Locale.US, "%04X", requestedId) +
                    " не прошёл проверку ID/размера.");
                return;
            }
            log("RECORD 0x" + String.format(Locale.US, "%04X", requestedId) +
                " length=" + payload.length + " hex=" + hex(payload));
            recordsRead++;
            readNextRecord();
            return;
        }

        if (request.command == 0x42) {
            boolean ok = response == 0x3f && payload.length == 1 && payload[0] == 0;
            sessionOpen = !ok;
            sessionCloseConfirmed = ok;
            if (ok) log("UAPI-сессия закрыта командой 0x42.");
            else {
                log("ВНИМАНИЕ: ответ закрытия сессии неожиданный; отключение BLE завершит соединение.");
                forceDisconnect = true;
            }
            disableNotifications(ok, ok ? "UAPI READ завершён · прочитано записей: " + recordsRead
                : "Чтение завершено, но подтверждение закрытия сессии не получено.");
            return;
        }

        fail("Внутренняя ошибка: получен ответ для неизвестной команды.");
    }

    private void readNextRecord() {
        if (recordIndex >= recordIds.size()) {
            log("Чтение конфигурационных записей завершено: " + recordsRead + ".");
            sendRequest(0x42, new byte[0], "закрытие сессии");
            return;
        }
        int id = recordIds.get(recordIndex++);
        byte[] payload = new byte[]{(byte) id, (byte) (id >>> 8)};
        sendRequest(0x4c, payload, "чтение записи 0x" + String.format(Locale.US, "%04X", id));
    }

    private void fail(String message) {
        if (!active) return;
        log("ОШИБКА UAPI: " + message);
        cancelTimeout();
        pending = null;
        if (sessionOpen && !closeAttempted) {
            closingAfterError = true;
            log("Пробую закрыть уже открытую UAPI-сессию; новые чтения остановлены.");
            sendRequest(0x42, new byte[0], "аварийное закрытие сессии");
        } else {
            if (openAttempted && !sessionCloseConfirmed) forceDisconnect = true;
            disableNotifications(false, message);
        }
    }

    private void disableNotifications(boolean success, String message) {
        if (!active) return;
        cancelTimeout();
        pending = null;
        finishSuccess = success;
        finishMessage = message;
        currentOperation = "disable";
        disableDescriptors.clear();
        notifyDisableIndex = 0;
        try {
            if (gatt != null) {
                for (BluetoothGattCharacteristic characteristic : localNotifyTargets) {
                    gatt.setCharacteristicNotification(characteristic, false);
                    BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CCCD_UUID);
                    if (descriptor != null) disableDescriptors.add(descriptor);
                }
            }
            localNotifyTargets.clear();
            notificationsEnabled = false;
            if (gatt != null && !disableDescriptors.isEmpty()) {
                disableNextNotification();
                return;
            }
        } catch (SecurityException e) {
            log("Не удалось выключить локальные NOTIFY-подписки: " + e.getMessage());
            forceDisconnect = true;
        }
        finish(success, message);
    }

    private void finishResult() {
        boolean success = finishSuccess && !closingAfterError && !sessionOpen;
        if (forceDisconnect || (openAttempted && !sessionCloseConfirmed)) {
            forceDisconnect = true;
            finishSuccess = false;
        }
        finish(finishSuccess && success, finishMessage);
    }

    private void finish(boolean success, String message) {
        if (!active) return;
        cancelTimeout();
        active = false;
        pending = null;
        if (forceDisconnect && gatt != null) {
            try { gatt.disconnect(); } catch (SecurityException ignored) {}
        }
        listener.onComplete(success, message);
    }

    private void scheduleTimeout(String operation) {
        cancelTimeout();
        timeoutRunnable = () -> {
            timeoutRunnable = null;
            if (!active) return;
            boolean writeStillPending = pending != null && !pending.writeDone;
            int timedOutCommand = pending == null ? -1 : pending.command;
            log("Тайм-аут: " + operation + ". writeCallback=" +
                (pending != null && pending.writeDone) + ", response=" +
                (pending != null && pending.responseDone) + ".");
            pending = null;
            if ("disable".equals(currentOperation)) {
                forceDisconnect = true;
                finishResult();
            } else if (sessionOpen && !writeStillPending && timedOutCommand != 0x42 && !closeAttempted) {
                closingAfterError = true;
                log("Пробую закрыть UAPI-сессию после тайм-аута.");
                sendRequest(0x42, new byte[0], "закрытие после тайм-аута");
            } else {
                if (openAttempted && !sessionCloseConfirmed) forceDisconnect = true;
                disableNotifications(false, "Тайм-аут UAPI; безопасное продолжение остановлено.");
            }
        };
        handler.postDelayed(timeoutRunnable, OP_TIMEOUT_MS);
    }

    private void cancelTimeout() {
        if (timeoutRunnable != null) {
            handler.removeCallbacks(timeoutRunnable);
            timeoutRunnable = null;
        }
    }

    private void resetFragments() {
        fragmentSequence = -1;
        fragmentFeature = -1;
        fragmentRemaining = -1;
        fragmentBuffer = null;
    }

    private void log(String message) {
        listener.onLog(message);
    }

    private static int u16le(byte[] data, int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
    }

    private static long unsignedLittleEndian(byte[] data, int offset, int length) {
        long value = 0;
        int count = Math.min(length, 4);
        for (int i = 0; i < count; i++) value |= ((long) data[offset + i] & 0xffL) << (8 * i);
        return value;
    }

    private static byte[] slice(byte[] data, int offset) {
        byte[] result = new byte[data.length - offset];
        System.arraycopy(data, offset, result, 0, result.length);
        return result;
    }

    private static String hex(byte[] data) {
        StringBuilder out = new StringBuilder();
        for (byte value : data) out.append(String.format(Locale.US, "%02X ", value & 0xff));
        return out.toString().trim();
    }

    private final class Pending {
        final int command;
        final int sequence;
        final String description;
        final byte[] payload;
        boolean writeDone;
        boolean responseDone;
        int responseCommand;
        byte[] responsePayload;

        Pending(int command, int sequence, String description, byte[] payload) {
            this.command = command;
            this.sequence = sequence;
            this.description = description;
            this.payload = payload.clone();
        }
    }
}
