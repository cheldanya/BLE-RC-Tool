# Fluoride GATT characteristic-discovery tolerance (LineageOS 21)

Target: **Android 14 / LineageOS 21**, branch `lineage-21.0`.

The patch is based on the exact sources in
[`LineageOS-TV-x86/android_packages_modules_Bluetooth`](https://github.com/LineageOS-TV-x86/android_packages_modules_Bluetooth/tree/lineage-21.0).
The checked source blob IDs are:

- `system/stack/gatt/gatt_cl.cc`: `f273f626549b487aac649497db6dca06a1501f19`
- `system/bta/gatt/database_builder.cc`: `34e63056179f653b5484eae21c7b988ddf33dfc6`
- `system/bta/test/gatt/database_builder_test.cc`: `05ec747af4fdb5aa384679961d71dcd48b2e91c0`

## Behaviour

- Tolerance is scoped strictly to `GATT_DISC_CHAR`; service discovery, descriptors,
  ordinary reads and other ATT paths retain their existing handling.
- Accepts the two legal characteristic declaration entry widths: 7 bytes for
  16-bit UUIDs and 21 bytes for 128-bit UUIDs, including the ATT handle.
- Processes only complete records and ignores an incomplete trailing fragment.
- Skips invalid, out-of-range and non-monotonic declaration handles, malformed
  value handles, and unsupported UUID encodings.
- Tracks the last in-range declaration handle scanned, not merely the last
  fully accepted record. This allows discovery to move past a malformed record
  body rather than requesting the same bad tail again.
- Rejects malformed entries in `DatabaseBuilder` before they enter the cached
  database; a characteristic value handle must immediately follow its
  declaration and remain inside the service range.
- Adds a native `DatabaseBuilderTest` covering invalid, non-adjacent and
  out-of-service value handles.

## Apply

From the LineageOS source tree:

```sh
cd packages/modules/Bluetooth
git apply --check /path/to/0001-fluoride-tolerate-malformed-characteristic-discovery.patch
git apply /path/to/0001-fluoride-tolerate-malformed-characteristic-discovery.patch
```

Do not apply blindly to a different Android/Lineage branch.

## Validation status

**Passed:** the patch was successfully checked against the matching
`lineage-21.0` source by the repository's GitHub Actions workflow:
`git apply --check`, `git apply`, and `git diff --check` all passed.

**Still outstanding:** compile Fluoride in a complete LineageOS build tree and
run the native GATT and DatabaseBuilder test targets. Those checks have not
been run yet, so the patch is not marked build-verified.

After a successful build, inspect HCI snoop on the TV to confirm discovery
reaches HID `0x1812`, Battery `0x180F`, and the Sony vendor service. Compare
the resulting handles with the remote's actual ATT responses.

This patch does **not** fix link-layer MIC failure (`0x3D`) or connection
timeout (`0x08`), and it does not keep a BLE connection alive. It only
addresses malformed characteristic-discovery responses.
