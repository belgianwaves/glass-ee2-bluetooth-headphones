# Google Glass Enterprise Edition 2 — Bluetooth Headphones (`A2DP Audio Sink` + `AVRCP`)

Turn a **Google Glass Enterprise Edition 2** (`OPM1.221111.001` / Android 8.1 Oreo) into standard **Bluetooth stereo headphones (`A2DP Audio Sink` + `AVRCP Controller`)** compatible with **iOS (iPhone / iPad), Android, macOS, Windows, and Linux**.

Out of the box, Google Glass EE2 only supports **A2DP Source** (sending audio *from* Glass to external earbuds) and refuses incoming Bluetooth audio streams *from* a phone or computer to its built-in temple speaker.

This repository unlocks the dormant Android Auto / Fluoride A2DP Sink stack already compiled inside EE2's firmware — systemlessly via Magisk, without modifying `/system` or `/vendor` on flash, and without redistributing any proprietary Qualcomm/Google binaries in Git.

---

## Why Stock Glass EE2 Cannot Act as Headphones (The 6 Hidden Gates)

Enabling reliable `A2DP Sink` on Glass EE2 (`OPM1.221111.001`) requires clearing six separate gates across Java, SELinux properties, ARM64 Fluoride native code, link power/role policy, Qualcomm WCN3990 UART sleep, and Android AudioFocus:

1. **AOSP RRO Resource Gate (`Bluetooth.apk`):**
   `profile_supported_a2dp_sink` and `profile_supported_avrcp_controller` default to `false`, and `<service android:name=".a2dpsink.A2dpSinkService" android:enabled="false"/>` is disabled in the manifest.
   - **Fix:** Static RRO overlay (`GlassA2dpSinkOverlay.apk`, priority `99`) + `pm enable` on `A2dpSinkService`, `A2dpMediaBrowserService`, and `AvrcpControllerService` (and disabling `A2dpService` Source + `HeadsetService`).

2. **Qualcomm's `Config.addAudioProfiles()` Property Gate (`Bluetooth.vdex`):**
   In addition to AOSP's XML booleans, Qualcomm's `com.android.bluetooth.btservice.Config` checks `SystemProperties.getBoolean("persist.service.bt.a2dp.sink", false)` and `persist.service.bt.avrcp.controller`.
   - **Fix:** `service.sh` sets `persist.service.bt.a2dp.sink=true` and `persist.service.bt.avrcp.controller=true` via `init`'s property service.

3. **Fluoride Native SDP Record & iOS Class of Device Gate (`/system/lib64/hw/bluetooth.default.so`):**
   Even when `A2dpSinkService` starts in Java, Google compiled EE2's `bluetooth.default.so` with `BTA_AV_SINK_INCLUDED=FALSE`:
   - The SBC decoder (`btif_a2dp_sink_worker_thread`), `AVDT_TSEP_SNK` endpoint, `AudioTrack` output, and `/vendor/etc/a2dp_audio_policy_configuration.xml` routes are **all present**, *except* `bta_av_api_register` skips calling `A2DP_AddRecord(0x110B)` (`UUID_SERVCLASS_AUDIO_SINK`)! Without `0x110B` in SDP/EIR, phones never discover an audio sink.
   - Stock `BTA_DM_COD` advertises `0x5A020C` (`Major = 0x02 Phone / Smartphone`), which **iOS (`Settings → Bluetooth`) hides** from headphone pairing.
   - **Fix:** `scripts/build_magisk_module.py` pulls `/system/lib64/hw/bluetooth.default.so` from your own EE2, patches 4 ARM64 instructions in `bta_av_api_register` / `bta_av_dereg_comp` + the 3-byte `BTA_DM_COD` (`0x240418` = `Audio | Rendering`, `Audio/Video`, `Headphones`), and bind-mounts it systemlessly via Magisk.

4. **Android 8.1 Car Head-Unit Mute & Connectability Quirks (`A2dpSinkStreamHandler` / `A2dpSinkService`):**
   - In Android 8.1 (`OPM1`), AOSP designed `A2dpSinkService` for Android Auto dashboards and keeps the native Fluoride `AudioTrack` muted (`STATE_FOCUS_LOST`) when a phone starts streaming until a local `MediaBrowser` client connected to `A2dpMediaBrowserService` dispatches `play()` (`SNK_PLAY` -> `informAudioFocusStateNative(1)` + gain `1.0f`).
   - `A2dpSinkService.setPriority()` writes `Settings.Global` without `Binder.clearCallingIdentity()`, and Page Scan (`SCAN_MODE_CONNECTABLE`) must be re-asserted down to the controller after ACL disconnects so repeated disconnect/reconnect cycles succeed immediately without initiating unsolicited outgoing connections.
   - **Fix:** Tiny 16 KB zero-dependency app (`dist/GlassHeadphoneBridge.apk`, source in `bridge-app/`, granted `WRITE_SECURE_SETTINGS` by `service.sh`) that unmutes streaming audio, maintains `PRIORITY_ON (100)` (never `PRIORITY_AUTO_CONNECT`), and re-enforces `SCAN_MODE_CONNECTABLE` across disconnects (automatically yields if `GlassMate` is installed, which has the same bridge built in).

5. **Fluoride Idle Link Drops, Piconet Role Stealing & Speaker Hijacking (`bluetooth.default.so`):**
   - Stock EE2 Fluoride tables force aggressive Slave-initiated Sniff/SSR (`1.28s` `Sniff4` after 3s idle on `BTA_ID_AVK`, `500ms` Sniff + SSR on `BTA_ID_AV`, `Sniff2` on `BTA_ID_JV`), a tight `5.0s` Link Supervision Timeout, `BTA_MASTER_ROLE_PREF` role stealing, and a 2-second `av_open_on_rc_timer` that initiates unsolicited outgoing `BTA_AvOpen` whenever AVRCP opens (hijacking audio from other Bluetooth speakers or colliding with incoming AVDTP setups).
   - **Fix:** `scripts/build_magisk_module.py` neutralizes `av_open_on_rc_timer`, sets `BTA_ANY_ROLE` on `AV` + `JV`, widens LSTO to `20s`, and sets Slave-side Sniff/SSR entries to `BTA_DM_PM_NO_ACTION` (`ssr=0`) while preserving `allow_mask` so the phone Master governs Sniff cleanly without idle disconnects.

6. **Qualcomm `WCN3990` (`cherokee`) UART In-Band Sleep (`IBS`) SoC Lockups (`android.hardware.bluetooth@1.0-impl-qti.so`):**
   - When an A2DP Sink connection sits idle (not streaming audio), Qualcomm's `IbsHandler` sends `IBS_SLEEP_IND (0xFE)` and votes `/dev/ttyHS0` UART clock off. On Glass EE2 (`OPM1.221111.001`), the `WCN3990` Bluetooth SoC periodically stops acknowledging `IBS_WAKE_IND (0xFD)` (`WakeRetransTimeout: Failed to get wake ack from the SOC`), silently dropping the phone's link and ignoring reconnect pages until the HAL kills and restarts Bluetooth.
   - **Fix:** `service.sh` sets `persist.service.bdroid.sibs=false`, causing `IbsHandler::IsEnabled()` to return `false` and `PatchDLManager::GetTlvFile()` to clear `WCN3990` NVM Tag `0x11` bit 7 (Software IBS) and Tag `0x1B` bit 0 (Deep Sleep) during chip initialization. (`service.sh` also enables RSA-authenticated Wireless ADB on TCP port `5555`.)

---

## Prerequisites

- **Google Glass Enterprise Edition 2** running final factory firmware **`OPM1.221111.001`** ([official Google Glass EE2 system images](https://developers.google.com/glass-enterprise/downloads/system-images)).
- **Rooted with Magisk v26.4 (`LEGACYSAR=true`):**
  > **Important Magisk Note for EE2 (Android 8.1 System-as-Root):**
  > Magisk v27+ dropped legacy Android 8.1 `skip_initramfs -> want_initramfs` kernel hexpatching. Use **Magisk v26.4** to patch `OPM1.221111.001`'s `boot.img` with `LEGACYSAR=true KEEPVERITY=false KEEPFORCEENCRYPT=true`, and disable vbmeta verification before flashing:
  > ```bash
  > adb reboot bootloader
  > fastboot flashing unlock   # (if not already unlocked; wipes userdata once)
  > fastboot --disable-verity --disable-verification flash vbmeta vbmeta.img
  > fastboot flash boot_a magisk26_sar.img
  > fastboot flash boot_b magisk26_sar.img
  > fastboot reboot
  > ```
  > *(Bonus: Disabling `vbmeta` verification causes EE2's bootloader to omit `androidboot.avb_version`, which normally triggers an undismissable `"There's an internal problem with your device"` popup on every boot. This Magisk module (`v1.4+`) automatically restores `ro.boot.avb_version=1.0` during `post-fs-data` so that popup never appears.)*
- `python3` and `adb` on your computer.

---

## Quick Start

### 1. Build the Magisk Module from Your Connected EE2

Connect your Glass EE2 over USB with USB Debugging enabled and run:

```bash
python3 scripts/build_magisk_module.py
```

This pulls `/system/lib64/hw/bluetooth.default.so` directly from your Glass EE2, verifies its `OPM1.221111.001` SHA-256 (`e1258d8466403ff8235160e57498e340fac4ae0e693927a23a3b78bc67b13f7f`), applies the 15 binary patches, and outputs:

```
dist/glass_ee2_a2dp_sink_magisk.zip
```

### 2. Install the Module & Audio-Focus Bridge

```bash
# Install the 16 KB audio-focus bridge APK (skip if you already run GlassMate)
adb install -r dist/GlassHeadphoneBridge.apk

# Push the Magisk module to Glass Downloads
adb push dist/glass_ee2_a2dp_sink_magisk.zip /sdcard/Download/
```

On Glass EE2:
1. Open **Magisk** → **Modules** → **Install from storage** → select `glass_ee2_a2dp_sink_magisk.zip`.
2. Tap **Reboot**.

### 3. Pair Your Phone or Computer

1. Open **Bluetooth Headphones** in the Glass app launcher (or run `adb shell am start -a android.settings.BLUETOOTH_SETTINGS`) so Glass displays **`Visible as "Glass Enterprise Edition 2" to other devices`**.
2. On your **iPhone / Android / Mac / PC**, open **Settings → Bluetooth** and select **`Glass Enterprise Edition 2`**.
3. Confirm **`Pair`** on your phone and **tap the Glass touchpad** when `Tap to pair` appears.
4. Play any media, call/notification audio, or DRM video on your phone — audio routes natively to the Glass EE2 temple speaker!

---

## Binary Patch Reference (`OPM1.221111.001` `bluetooth.default.so`)

For complete auditability, here are the exact patches applied by `scripts/build_magisk_module.py` to `/system/lib64/hw/bluetooth.default.so` (`3,058,296` bytes):

| File Offset | Virtual Addr | Function / Symbol | Original Bytes & Instruction | Patched Bytes & Instruction | Purpose |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `0x02FB10` | `0x040B10` | `bta_av_api_register` | `48 21 82 52 9F 02 08 6B`<br>`mov w8, #0x110a; cmp w20, w8` | `88 7E 01 53 1F 15 22 71`<br>`lsr w8, w20, #1; cmp w8, #0x885` | Enter SDP registration block for both `0x110A` (Source) and `0x110B` (Sink) |
| `0x02FB2C` | `0x040B2C` | `bta_av_api_register` | `40 21 82 52`<br>`mov w0, #0x110a` | `E0 03 14 2A`<br>`mov w0, w20` | Pass `0x110B` (`UUID_SERVCLASS_AUDIO_SINK`) to `A2DP_AddRecord()` |
| `0x02FB44` | `0x040B44` | `bta_av_api_register` | `40 21 82 52`<br>`mov w0, #0x110a` | `E0 03 14 2A`<br>`mov w0, w20` | Pass `0x110B` to `bta_sys_add_uuid()` (EIR + Adapter UUIDs) |
| `0x02DB64` | `0x03EB64` | `bta_av_dereg_comp` | `40 21 82 52`<br>`mov w0, #0x110a` | `60 21 82 52`<br>`mov w0, #0x110b` | Cleanly remove `0x110B` UUID on Bluetooth disable |
| `0x0838FC` | `0x0948FC` | `btif_av_state_idle_handler` | `48 F2 04 94`<br>`bl alarm_set_on_mloop` | `1F 20 03 D5`<br>`nop` | Disable 2s `av_open_on_rc_timer` (prevents speaker hijacking & AVDTP signaling collisions) |
| `0x26E74C` | `0x27F74C` | `bta_dm_cfg.dev_class` | `5A 02 0C`<br>`Phone / Smartphone` | `24 04 18`<br>`Audio\|Rendering, Audio/Video, Headphones` | Advertise standard Bluetooth Headphones CoD (`0x240418`) for iOS discovery |
| `0x26E754` | `0x27F754` | `bta_dm_cfg` (`link_super_tout`, `avoid_scatter`) | `40 1F 01`<br>`5.0s LSTO, avoid_scatter=1` | `00 7D 00`<br>`20.0s LSTO, avoid_scatter=0` | Widen Link Supervision Timeout to `20s` and disable forced scatternet role switches |
| `0x26E767` | `0x27F767` | `bta_dm_rm_cfg` (`BTA_ID_JV`) | `17 FF 01`<br>`BTA_MASTER_ROLE_PREF` | `17 FF 00`<br>`BTA_ANY_ROLE` | Stop RFCOMM sockets (`BTA_ID_JV`) from stealing Master role on the phone's ACL link |
| `0x26E76A` | `0x27F76A` | `bta_dm_rm_cfg` (`BTA_ID_AV`) | `12 FF 01`<br>`BTA_MASTER_ROLE_PREF` | `12 FF 00`<br>`BTA_ANY_ROLE` | Let the paired phone keep Master role of its piconet instead of EE2 stealing Master |
| `0x26E8DF` | `0x27F8DF` | `bta_dm_pm_spec[4]` (`BTA_ID_AV` `ssr`, `CONN_OPEN`) | `02 20 00 58 1B`<br>`SSR=2, 500ms Sniff @ 7s` | `00 01 00 00 00`<br>`SSR=0, NO_ACTION` | Disable Sniff Subrating & forced `500ms` Sniff on idle A2DP open |
| `0x26E910` | `0x27F910` | `bta_dm_pm_spec[4]` (`BTA_ID_AV` `CONN_IDLE`) | `20 00 58 1B`<br>`500ms Sniff @ 7s` | `01 00 00 00`<br>`NO_ACTION` | Keep idle A2DP link governed by the phone Master without dropping |
| `0x26E929` | `0x27F929` | `bta_dm_pm_spec[5]` (`BTA_ID_JV` `ssr`, `CONN_OPEN`) | `01 22 00 30 75`<br>`SSR=1, Sniff2 @ 30s` | `00 01 00 00 00`<br>`SSR=0, NO_ACTION` | Prevent RFCOMM sockets from forcing Slave-initiated Sniff/SSR at 30s |
| `0x26E95A` | `0x27F95A` | `bta_dm_pm_spec[5]` (`BTA_ID_JV` `CONN_IDLE`/`BUSY`) | `22 00 30 75 ... 22 00 30 75`<br>`Sniff2 @ 30s` | `01 00 00 00 ... 01 00 00 00`<br>`NO_ACTION` | Let phone Master manage Sniff cleanly when RFCOMM + A2DP coexist |
| `0x26EB2F` | `0x27FB2F` | `bta_dm_pm_spec[12]` (`BTA_ID_AVK` `ssr`, `CONN_OPEN`) | `02 20 00 B8 0B`<br>`SSR=2, 500ms Sniff @ 3s` | `00 01 00 00 00`<br>`SSR=0, NO_ACTION` | Disable Sniff Subrating & forced `500ms` Sniff on A2DP Sink open |
| `0x26EB60` | `0x27FB60` | `bta_dm_pm_spec[12]` (`BTA_ID_AVK` `CONN_IDLE`) | `24 00 B8 0B`<br>`1.28s Sniff4 @ 3s` | `01 00 00 00`<br>`NO_ACTION` | Eliminate forced `1.28s` ultra-deep Sniff drops on silent A2DP Sink links |

- **Stock `bluetooth.default.so` SHA-256:** `e1258d8466403ff8235160e57498e340fac4ae0e693927a23a3b78bc67b13f7f`
- **Patched `bluetooth.default.so` SHA-256 (`v1.8`):** `e14bdcca3dfe3a033e6a6673b231481c3809b012f0b0c0deb474f9692e4fcd71`

---

## Rebuilding the APKs from Source (Optional)

If you modify `bridge-app/` or `overlay-src/` and have the Android SDK installed (`ANDROID_HOME`):

```bash
./scripts/build_bridge_apk.sh
```

## Uninstalling / Reverting to Stock A2DP Source

Disable or remove **Glass EE2 Bluetooth Headphone (A2DP Sink + AVRCP)** in Magisk Manager, run:

```bash
adb shell su -c '
  setprop persist.service.bt.a2dp.sink false
  setprop persist.service.bt.avrcp.controller false
  setprop persist.service.bdroid.sibs true
  setprop persist.adb.tcp.port -1
  pm enable com.android.bluetooth/.a2dp.A2dpService
  pm enable com.android.bluetooth/.hfp.HeadsetService
  pm disable com.android.bluetooth/.a2dpsink.A2dpSinkService
  pm disable com.android.bluetooth/.a2dpsink.mbs.A2dpMediaBrowserService
  pm disable com.android.bluetooth/.avrcpcontroller.AvrcpControllerService
'
adb uninstall com.bw.glass.headphonebridge
adb reboot
```

---

## License

MIT License — see [LICENSE](LICENSE). (`magisk-template/META-INF/com/google/android/update-binary` is Magisk's standard `module_installer.sh`, Apache-2.0.)
