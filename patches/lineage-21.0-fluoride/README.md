# Fluoride GATT tolerance and MIC diagnostics (LineageOS 21)

Target: **Android 14 / LineageOS 21**, source branch `lineage-21.0`.

The patch targets the exact sources in
[`LineageOS/android_packages_modules_Bluetooth`](https://github.com/LineageOS/android_packages_modules_Bluetooth/tree/lineage-21.0).

## Changes

### GATT characteristic discovery

- Tolerance is scoped strictly to `GATT_DISC_CHAR`; service discovery, descriptors,
  ordinary reads and other ATT paths retain their existing handling.
- Accepts the two legal characteristic declaration entry widths: 7 bytes for
  16-bit UUIDs and 21 bytes for 128-bit UUIDs, including the ATT handle.
- Processes only complete records and ignores an incomplete trailing fragment.
- Skips out-of-range and non-monotonic declarations, malformed value handles,
  and unsupported UUID encodings.
- Tracks the last in-range declaration handle scanned, not merely the last
  fully accepted record, to avoid retrying a malformed record body.
- Rejects malformed entries in `DatabaseBuilder` before they enter the cached
  database.
- Adds `DatabaseBuilderTest.MalformedCharacteristicHandlesAreIgnored`.

### HCI MIC failure diagnostics

- Adds the missing `HCI_ERR_MIC_FAILURE = 0x3D` enum value.
- Adds its symbolic text mapping so logs report `HCI_ERR_MIC_FAILURE` instead
  of `UNKNOWN[0x3d]`.
- Adds a native unit test for raw-code conversion and text formatting.
- Adds an explicit log at the GD LE disconnect callback when the controller
  reports `CONNECTION_TERMINATED_DUE_TO_MIC_FAILURE`.
- Validates incoming controller LTK requests before returning a stored local
  LTK: for legacy pairing it recomputes `EDIV = AES-128(DHK, RAND)[0..1] XOR DIV`
  from the persisted local DIV and the request RAND; for Secure Connections it
  requires the defined zero EDIV/RAND pair and matching SC key records.
  A mismatched request is rejected with the HCI negative LTK reply instead of
  sending a potentially unrelated LTK that could trigger a later MIC failure.

**This is a defensive LTK-selection fix, not a cryptographic MIC repair.** BLE link
encryption and packet MIC verification are performed by the controller. When
the controller reports MIC failure, Fluoride cannot reconstruct the failed
packet's MIC or make that encrypted connection valid by retrying GATT. The
root cause may be mismatched/stale LTK material, peer firmware behaviour, or
controller/transport instability. Automatically deleting the bond or forcing
re-pairing is deliberately not enabled: it can destroy a working bond and
cause pairing prompts without proving that the key is the cause.

## Source revision guard

The build script verifies these exact Git blob IDs before applying the patch:

- `system/stack/gatt/gatt_cl.cc`: `f273f626549b487aac649497db6dca06a1501f19`
- `system/bta/gatt/database_builder.cc`: `34e63056179f653b5484eae21c7b988ddf33dfc6`
- `system/bta/test/gatt/database_builder_test.cc`: `05ec747af4fdb5aa384679961d71dcd48b2e91c0`
- `system/stack/include/hci_error_code.h`: `af6c35281775489882c5060b11b7c9362cc67735`
- `system/stack/test/stack_include_test.cc`: `8ea07a76563cedab87012466e8cb8022120de472`
- `system/gd/hci/acl_manager/le_impl.h`: `946c8e698925e79e4c3adbf490ff10a9426869d4`
- `system/stack/btm/btm_ble_sec.cc`: `3a3928fcffda3b8fe193a21d52510a1d2cc17a56`

## Build

A full Android source tree is required; the Bluetooth Git repository alone
cannot build the APEX because Soong dependencies come from the rest of AOSP.

Create the full Android source tree from the manifest used by the TV build:

```sh
repo init -u https://github.com/LineageOS-TV-x86/android -b lineage-21.0
repo sync -c -j4
```

The manifest points `packages/modules/Bluetooth` at the official
`LineageOS/android_packages_modules_Bluetooth` repository. All seven source
files guarded by this patch were checked against that exact project and their
blob IDs match. The manifest does not list the TV product device tree, so the
build script clones the matching
`LineageOS-TV-x86/android_device_generic_x86_64_tv` branch into
`device/generic/x86_64_tv` when it is absent.

From the root of the synced Android source tree:

```sh
git clone --depth 1 --branch android-14-fluoride-gatt-tolerance \
  https://github.com/cheldanya/BLE-RC-Tool.git /tmp/BLE-RC-Tool
bash /tmp/BLE-RC-Tool/patches/lineage-21.0-fluoride/build-fluoride.sh
```

The script verifies source blob IDs, checks and applies the patch, selects
`lineage_x86_64_tv-userdebug`, builds `com.android.btservices`,
`net_test_bta_gatt`, and `net_test_stack_btm`, then runs the two focused
host test targets through `atest`.

Override `ANDROID_BUILD_TOP`, `LUNCH_TARGET`, or `JOBS` if needed. The script
expects a clean, matching Bluetooth module checkout.

## Validation status

- The expanded seven-file patch passed GitHub Actions against the exact
  `LineageOS/android_packages_modules_Bluetooth` project named by the manifest:
  `git apply --check`, application, and `git diff --check` all passed.
  [Latest successful validation run](https://github.com/cheldanya/BLE-RC-Tool/actions/runs/52063603619), including `bash -n` on the build script.
- C++ compilation and native tests are still outstanding.
- No Bluetooth APEX has been built or installed yet.

After a successful build, inspect HCI snoop on the TV. Determine whether the
`0x3D` is received as the controller's LE disconnection reason, whether an
LE Long Term Key Request occurred before encryption, and whether encryption
was enabled successfully before the failure. Compare the LTK request's
EDIV/Rand with the stored bond metadata without printing or exporting key
material.

This patch does not keep a BLE connection alive and does not claim to fix
controller-level MIC verification.
