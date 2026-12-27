#!/usr/bin/env bash
set -Eeuo pipefail

# Build the patched Bluetooth APEX and focused native tests in a complete
# LineageOS 21 Android source tree.
ROOT="${ANDROID_BUILD_TOP:-$(pwd)}"
BT_DIR="$ROOT/packages/modules/Bluetooth"
PATCH_FILE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/0001-fluoride-tolerate-malformed-characteristic-discovery.patch"
LUNCH_TARGET="${LUNCH_TARGET:-lineage_x86_64_tv-userdebug}"
JOBS="${JOBS:-$(nproc)}"

if [[ ! -f "$ROOT/build/envsetup.sh" || ! -d "$BT_DIR/.git" ]]; then
  echo "ERROR: run from the Android source root or set ANDROID_BUILD_TOP." >&2
  echo "Expected: $ROOT/build/envsetup.sh and $BT_DIR/.git" >&2
  exit 2
fi

# Refuse to patch an unexpected revision. These are Git blob IDs from the
# exact LineageOS-TV-x86 lineage-21.0 sources used to prepare this patch.
declare -A EXPECTED=(
  ["system/stack/gatt/gatt_cl.cc"]="f273f626549b487aac649497db6dca06a1501f19"
  ["system/bta/gatt/database_builder.cc"]="34e63056179f653b5484eae21c7b988ddf33dfc6"
  ["system/bta/test/gatt/database_builder_test.cc"]="05ec747af4fdb5aa384679961d71dcd48b2e91c0"
  ["system/stack/include/hci_error_code.h"]="af6c35281775489882c5060b11b7c9362cc67735"
  ["system/stack/test/stack_include_test.cc"]="8ea07a76563cedab87012466e8cb8022120de472"
  ["system/gd/hci/acl_manager/le_impl.h"]="946c8e698925e79e4c3adbf490ff10a9426869d4"
  ["system/stack/btm/btm_ble_sec.cc"]="3a3928fcffda3b8fe193a21d52510a1d2cc17a56"
)

for rel in "${!EXPECTED[@]}"; do
  actual="$(git -C "$BT_DIR" hash-object "$BT_DIR/$rel")"
  if [[ "$actual" != "${EXPECTED[$rel]}" ]]; then
    echo "ERROR: source mismatch: $rel" >&2
    echo " expected ${EXPECTED[$rel]}" >&2
    echo " actual   $actual" >&2
    exit 3
  fi
done

git -C "$BT_DIR" apply --check "$PATCH_FILE"
git -C "$BT_DIR" apply "$PATCH_FILE"
git -C "$BT_DIR" diff --check

cd "$ROOT"
source build/envsetup.sh
lunch "$LUNCH_TARGET"

echo "=== Build Bluetooth APEX and focused native test binaries ==="
m -j"$JOBS" com.android.btservices net_test_bta_gatt net_test_stack_btm

echo "=== Run focused host native tests ==="
atest --host net_test_bta_gatt net_test_stack_btm

echo "=== Build and focused test run completed ==="
