#!/system/bin/sh
MODDIR=${0%/*}
PKG="dev.cheldanya.blekeepalive"
LOG="/data/adb/sony-ble-keepalive-magisk.log"

mkdir -p /data/adb
exec >> "$LOG" 2>&1

echo "===== Sony BLE KeepAlive boot: $(date) ====="

# Wait until Android's Package Manager and the systemless app are ready.
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 8

if ! pm path "$PKG" >/dev/null 2>&1; then
    echo "ERROR: package $PKG is not installed from the Magisk module."
    exit 1
fi

pm grant "$PKG" android.permission.BLUETOOTH_CONNECT
echo "BLUETOOTH_CONNECT grant requested."

# BootReceiver starts the connectedDevice foreground service.
# This explicit start is a fallback in case the boot broadcast raced Package Manager.
am start-foreground-service --user 0 -n "$PKG/.KeepAliveService"
echo "Foreground service start requested."
