# BLE RC Tool

Android BLE/GATT inspector and staged read-only UAPI probe for an already-paired Sony TV remote.

## Safety model

### Passive GATT inspection
- Lists only devices already bonded with Android; no BLE scan or pairing flow.
- Connects over LE and discovers GATT services.
- Reads only characteristics that advertise the standard GATT READ property.
- Does not write characteristics or descriptors, enable notifications, or send UAPI/IR/keymap/OTA commands.

### Strict UAPI probe (first TX800P test)
This is not a passive operation: it uses the Sony UUG transport, but its command allowlist is fixed in code.

Allowed ATT writes:
- CCCD enable/disable for the UUG notification characteristic.
- UAPI session open `0x41` and close `0x42`.
- Read parameter 9 only: command `0x01`, payload `20 09`.
- List record IDs only: command `0x4E`.

Record-body reads (`0x4C`) are deliberately disabled for the first TX800P contact. They may be enabled in a later build after the probe response is reviewed. There is no generic command/payload entry point, and no implementation for record writes (`0x4A`), map selection (`0x62` / `0x72`), deletion, IR transmission, or OTA.

The UAPI transport uses:
- Service `2141e100-213a-11e6-b67b-9e71128cae77`
- Notify `2141e101-213a-11e6-b67b-9e71128cae77`
- Write-no-response `2141e102-213a-11e6-b67b-9e71128cae77`

The implementation is based on protocol research in [skiwithuge/remote-refit](https://github.com/skiwithuge/remote-refit), which documents tests on an RMF-TX600E / firmware 20.01.01.037. The RMF-TX800P / firmware 25.01.01.037 has not been validated by that project. A matching UUID is not proof of firmware compatibility. On timeout or uncertain session state, the app stops issuing reads and disconnects rather than trying arbitrary commands.

**No undocumented BLE protocol can be guaranteed risk-free.** The staged probe minimizes commands and does not change keymaps, records, button assignments, or IR data.

## Build

Open in Android Studio (JDK 17), or run **Actions → Build read-only APK** and download the `ble-rc-tool-debug-apk` artifact.

## Use

1. Install the APK and grant Nearby devices permission.
2. Tap **Refresh paired devices**.
3. Select `SONY TV VRC 001`.
4. Use **Connect and read GATT** for passive characteristic inspection.
5. Use **Safe UAPI probe** only for the staged session/parameter/list test.
6. Export the report for protocol review, or use **Copy report** to copy the full log directly to the clipboard. The report header records the app version and Android build.

The remote must already be paired.
