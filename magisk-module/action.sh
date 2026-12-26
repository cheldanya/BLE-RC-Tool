#!/system/bin/sh
PKG="dev.cheldanya.blekeepalive"
LOG="/data/adb/sony-ble-keepalive-magisk.log"
APPLOG="/data/user/0/$PKG/files/keepalive.log"

case "$1" in
  start)
    pm grant "$PKG" android.permission.BLUETOOTH_CONNECT
    appops set "$PKG" SYSTEM_ALERT_WINDOW allow
    am start-foreground-service --user 0 -n "$PKG/.KeepAliveService"
    ;;
  stop)
    am stopservice --user 0 -n "$PKG/.KeepAliveService"
    ;;
  status)
    dumpsys activity services "$PKG" | grep -A 18 -B 2 "$PKG"
    ;;
  log)
    echo "=== Magisk log ==="
    cat "$LOG" 2>/dev/null
    echo "=== GATT log ==="
    cat "$APPLOG" 2>/dev/null
    ;;
  *)
    echo "Usage: sh /data/adb/modules/sony_ble_keepalive/action.sh {start|stop|status|log}"
    exit 2
    ;;
esac
