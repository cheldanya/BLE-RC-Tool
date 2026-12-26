# Fluoride GATT discovery tolerance patch (LineageOS 21)

This is a source patch for **LineageOS 21 / Android 14**, targeting the
`lineage-21.0` branch of
`LineageOS/android_packages_modules_Bluetooth`.

It was generated against these exact upstream file blobs:
- `gatt_cl.cc`: `f273f626549b487aac649497db6dca06a1501f19`
- `database_builder.cc`: `34e63056179f653b5484eae21c7b988ddf33dfc6`
- `database_builder_test.cc`: `05ec747af4fdb5aa384679961d71dcd48b2e91c0`

**Validation status:** the patch edits were generated from the exact source
contents above and all replacement anchors matched once. It has not yet been
compiled in a complete LineageOS build tree.

It adapts the conservative parts of the Sony VRC 001 BlueZ interoperability
workaround to Android Fluoride. It is not a BlueZ binary/cache replacement and
does not modify pairing keys, bonds, the Bluetooth controller, HID reports, or
the app's GATT polling.

## What changes

1. Restricts tolerant parsing to `GATT_DISC_CHAR` characteristic discovery.
2. Accepts only the two valid characteristic declaration record widths:
   7 bytes (16-bit UUID) or 21 bytes (128-bit UUID), including the attribute
   handle.
3. Processes complete records and drops an incomplete trailing fragment.
4. Skips malformed characteristic records whose declaration handle is outside
   the requested service range, whose handles are non-monotonic, or whose
   value handle is not exactly declaration handle + 1 / falls outside the
   service range.
5. Advances discovery only to the last accepted declaration. If a response has
   no complete or no valid declarations, it fails the current discovery step
   instead of reporting false success or looping.
6. Adds a defensive database-builder check so malformed characteristics cannot
   be retained and later corrupt descriptor-range exploration.

All other discovery modes and ordinary characteristic reads retain their
existing path.

## Apply

From the LineageOS source tree:

```sh
cd packages/modules/Bluetooth
git apply --check /path/to/0001-fluoride-tolerate-malformed-characteristic-discovery.patch
git apply /path/to/0001-fluoride-tolerate-malformed-characteristic-discovery.patch
```

The patch is intentionally based on the `lineage-21.0` source. Do not apply it
blindly to another Android/Lineage branch; rebase the hunks and re-check the
ATT parser first.

## Tests and verification

The patch adds a `DatabaseBuilderTest` case proving that an invalid value
handle (before its declaration or beyond its service end) is ignored.

Before deploying to the TV:
- build the Bluetooth module / full ROM from this patched source;
- run the Bluetooth module's existing native GATT and database-builder tests;
- inspect HCI snoop after the build to confirm discovery reaches HID
  `0x1812`, Battery `0x180F`, and the Sony UUG service;
- compare the discovered handle table against the actual remote response.

This patch is not a fix for link-layer MIC failure (`0x3D`) or connection
timeout (`0x08`). It can only help when malformed characteristic-discovery
records are what interrupt GATT discovery. It does not keep a BLE connection
alive.

## Upstream reference

The design is adapted from the device-specific, opt-in BlueZ workaround:
https://github.com/nohajc/2e4641d561e94ea87221983f3506c2c3
