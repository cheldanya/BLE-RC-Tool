#!/system/bin/sh
PKG="dev.cheldanya.blekeepalive"
LOG="/data/adb/sony-ble-keepalive-magisk.log"

mkdir -p /data/adb
exec >> "$LOG" 2>&1

echo "===== Sony BLE KeepAlive boot: $(date) ====="

# service.sh runs in Magisk late_start service mode.
# Wait for Android boot completion, then only a short package-manager settling interval.
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 2

if ! pm path "$PKG" >/dev/null 2>&1; then
    echo "ERROR: package $PKG is not installed from the Magisk module."
    exit 1
fi

pm grant "$PKG" android.permission.BLUETOOTH_CONNECT
pm grant "$PKG" android.permission.BLUETOOTH_SCAN
appops set "$PKG" SYSTEM_ALERT_WINDOW allow
echo "BLUETOOTH_CONNECT, BLUETOOTH_SCAN and recovery overlay permissions configured."

# Start the service only after the permission is granted.
am start-foreground-service --user 0 -n "$PKG/.KeepAliveService"
echo "Foreground service start requested."
