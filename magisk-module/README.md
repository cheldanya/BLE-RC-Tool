# Sony BLE KeepAlive 0.4.0

A minimal Magisk module for the paired Sony BLE remote.

## What it does
- Shows a full-screen Gemini-generated pairing guide when the already-paired remote requires recovery; the artwork shows Google Assistant + Volume − and an approximately 20 cm distance from the TV.
- Sends an idempotent media `PAUSE` command when the recovery overlay is actually shown; it does not send `PLAY_PAUSE` and does not auto-resume playback when the overlay closes.
- The guide artwork is bundled in the helper APK at `keepalive/src/main/res/drawable-nodpi/pairing_guide.webp`, shown opaque with a subtle 14 dp corner radius.

- Installs the helper APK as a systemless privileged app; it has no launcher activity or UI.
- Grants only `BLUETOOTH_PRIVILEGED` through a dedicated priv-app allowlist so Android's own `cancelBondProcess()` can clear a timed-out pairing attempt.
- Adds only this helper package to Android's hidden-API package allowlist; it does not change the device-wide hidden-API policy.
- Starts one Android `connectedDevice` foreground service at boot from the Magisk service script.
- On service startup, checks HID first. If the Sony remote is absent, saves its known identity address, removes the existing bond with Android's Bluetooth API, and starts a fresh LE bond.
- Retries bonding indefinitely with a capped backoff when pairing times out or returns to `BOND_NONE`; a stale `BOND_BONDING` is canceled through the privileged Android API before retrying.
- Treats the recovery as successful only after HID VID:PID `054c:0c99` stays present for 10 seconds. A completed bond alone is not considered success.
- Connects to the already-paired remote by its known address; it does not scan.
- Uses only Android `BluetoothGatt` APIs.
- Reads only Battery Service `0x180F` / characteristic `0x2A19` every 5 minutes.
- Performs no GATT writes, no raw HCI/ATT commands, no HID reads, and no Bluetooth service restarts.
- The repeated pairing loop is limited to startup recovery. The separate battery-GATT monitor keeps its conservative retry policy.
- Closes its own GATT client with `close()`; it intentionally never calls `disconnect()`.

## Install
1. Install the ZIP from Magisk > Modules.
2. Reboot once.
3. The app is installed systemlessly as a privileged app and has no launcher icon. The module allowlists `BLUETOOTH_PRIVILEGED`, Magisk grants `BLUETOOTH_CONNECT` and starts the service.

The foreground service uses a silent minimum-importance notification channel. Android may still show the service in its system task manager.

## Commands (root shell)
```sh
sh /data/adb/modules/sony_ble_keepalive/action.sh status
sh /data/adb/modules/sony_ble_keepalive/action.sh log
sh /data/adb/modules/sony_ble_keepalive/action.sh stop
sh /data/adb/modules/sony_ble_keepalive/action.sh start
```

App log:
`/data/user/0/dev.cheldanya.blekeepalive/files/keepalive.log`

Magisk boot log:
`/data/adb/sony-ble-keepalive-magisk.log`

## Safety / limitations
This does not guarantee that the remote will stay awake. A battery READ may not reset the remote firmware's idle timer. It is intentionally conservative: no scanning, no writes, no raw controller access, and no reconnect loop. The service keeps one GATT client open while connected; CPU use should be near idle, but there is a small RAM and radio/power cost.
