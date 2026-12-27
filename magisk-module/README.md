# Sony BLE KeepAlive 0.4.8

A Magisk systemless privileged helper for the paired Sony BLE remote.

## What it does
- Installs the helper as a privileged system app and allowlists only `BLUETOOTH_PRIVILEGED`.
- Starts one Android `connectedDevice` foreground service at boot.
- Checks whether Sony HID VID:PID `054c:0c99` is registered with Android InputManager.
- Preserves the existing bond during ordinary HID recovery; it does not automatically remove a valid bond.
- Keeps a separate BLE GATT monitor for the paired remote at `08:34:35:EB:AA:65`.
- After the first successful Battery Level read following Android startup, sends the standard HID Control Point `Exit Suspend` command (`0x01`) when writable and captures HID Report Map `0x2A4B` plus the writable Report characteristic's `0x2908` Report Reference.
- Reads the HID Report Map **once per Android boot**, not every 30 minutes. The boot identity is persisted so a foreground-service restart does not trigger another map read.
- Saves the complete Report Map as text/hex and raw bytes:
  - `/data/user/0/dev.cheldanya.blekeepalive/files/hid-report-map.txt`
  - `/data/user/0/dev.cheldanya.blekeepalive/files/hid-report-map.bin`
- Every 30 minutes, performs Battery Level `0x2A19` READ and attempts the protocol-defined HID Control Point `Exit Suspend (0x01)`. It does not repeat the Report Map read.
- Does **not** write arbitrary bytes to HID Output Report `0x2A4D`. The output payload is deliberately withheld until the Report Map and Report Reference have been reviewed.
- Does not send simulated HID Input Reports. Input reports flow from the remote to the TV.
- Does not send raw HCI/ATT commands, restart Bluetooth, or repeat the failed Sony UAPI session-opening write.
- Closes only its own GATT client with `close()`; it intentionally never calls `disconnect()` on the shared LE link.

The standard HID Control Point command is a protocol-defined request to exit HID Suspend. It is an experiment, not a guarantee that Sony firmware resets its idle timer. Battery reads and Report Map reads also may not keep the remote awake.

When the recovery overlay appears, the helper first sends `pause()` directly to an active Android MediaSession that reports `PLAYING`, then checks its playback state again after about 1.2 seconds. It falls back to the system `MEDIA_PAUSE` key when there is no active controllable session. This controls Android media playback; it is not a Bluetooth command to the remote.

## Inspect the saved Report Map
Run from the root shell:
```sh
sh /data/adb/modules/sony_ble_keepalive/action.sh report-map
```

The same Report Map is also appended to the output of the `log` command:
```sh
sh /data/adb/modules/sony_ble_keepalive/action.sh log
```

## Install
1. Install the ZIP from Magisk > Modules.
2. Reboot once.
3. The helper is installed systemlessly under `/system/priv-app`. The module includes a priv-app permission allowlist for `BLUETOOTH_PRIVILEGED`.

The foreground service uses a silent minimum-importance notification channel. Android may still show the service in its system task manager.

## Commands (root shell)
```sh
sh /data/adb/modules/sony_ble_keepalive/action.sh status
sh /data/adb/modules/sony_ble_keepalive/action.sh log
sh /data/adb/modules/sony_ble_keepalive/action.sh report-map
sh /data/adb/modules/sony_ble_keepalive/action.sh stop
sh /data/adb/modules/sony_ble_keepalive/action.sh start
```

App log:
`/data/user/0/dev.cheldanya.blekeepalive/files/keepalive.log`

Magisk boot log:
`/data/adb/sony-ble-keepalive-magisk.log`
