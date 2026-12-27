#!/system/bin/sh
PKG="dev.cheldanya.blekeepalive"
LOG="/data/adb/sony-ble-keepalive-magisk.log"
APPLOG="/data/user/0/$PKG/files/keepalive.log"
MAPTXT="/data/user/0/$PKG/files/hid-report-map.txt"
MAPBIN="/data/user/0/$PKG/files/hid-report-map.bin"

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
    echo "=== KeepAlive log ==="
    cat "$APPLOG" 2>/dev/null
    echo "=== Latest HID Report Map ==="
    cat "$MAPTXT" 2>/dev/null || echo "Report Map has not been captured yet."
    ;;
  report-map)
    echo "=== HID Report Map (text/hex) ==="
    cat "$MAPTXT" 2>/dev/null || echo "Report Map has not been captured yet."
    echo "=== HID Report Map (raw bytes) ==="
    if [ -f "$MAPBIN" ]; then
      od -Ax -tx1 -v "$MAPBIN"
    else
      echo "Raw map file does not exist."
    fi
    ;;
  *)
    echo "Usage: sh /data/adb/modules/sony_ble_keepalive/action.sh {start|stop|status|log|report-map}"
    exit 2
    ;;
esac
