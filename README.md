# BLE RC Tool

Read-only Android BLE/GATT inspector for an already-paired Sony TV remote.

## Safety
- Lists only devices already bonded with Android; no BLE scan or pairing flow.
- Connects over LE and discovers GATT services.
- Reads only characteristics that advertise the standard GATT READ property.
- Does not write characteristics or descriptors, enable notifications, or send UAPI/IR/keymap/OTA commands.
- UEI UUG characteristics are displayed but never written or subscribed to.

## Build
Open in Android Studio (JDK 17), or run **Actions → Build read-only APK** and download the `ble-rc-tool-debug-apk` artifact.

## Use
1. Install the APK and grant Nearby devices permission.
2. Tap **Refresh paired devices**.
3. Select `SONY TV VRC 001` and tap **Connect**.
4. Wait for discovery and sequential read-only inspection.
5. Export/share the report.

The remote must already be paired. A matching UUID does not prove protocol or firmware compatibility.
