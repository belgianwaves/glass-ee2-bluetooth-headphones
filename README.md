# Google Glass Enterprise Edition 2 — Bluetooth Headset (`Phone calls` + `Media audio`)

Turn a **Google Glass Enterprise Edition 2** (`OPM1.221111.001` / Android 8.1 Oreo) into a full **Bluetooth hands-free headset and stereo headphones (`HFP 1.6 Hands-Free Client` + `A2DP Audio Sink` + `AVRCP Controller`)** — exposing the exact same independent **Phone calls** and **Media audio** switches as **Google Glass Explorer Edition (XE)** across **Android, iOS (iPhone / iPad), macOS, Windows, and Linux**.

Out of the box, Google Glass EE2 only supports **A2DP Source** and **HFP Audio Gateway** (sending audio *from* Glass to external earbuds) and refuses incoming phone call audio or stereo media streams *from* a paired phone or computer.

This repository unlocks both the dormant Fluoride / Tavil ADSP **HFP 1.6 WBS Hands-Free Client** (`0x111E`) and **A2DP Audio Sink** (`0x110B`) stacks already compiled inside EE2's firmware — systemlessly via Magisk, with **full Snapdragon XR1 `PM_SUSPEND_MEM` deep-suspend battery efficiency (`~2 %/hr` idle)**, without modifying `/system` or `/vendor` on flash, and without redistributing proprietary Qualcomm/Google binaries in Git.

---

## Why Stock Glass EE2 Cannot Act as a Hands-Free Headset / Headphones (The 9 Hidden Gates)

Enabling reliable `HFP Hands-Free Client` (`Phone calls`) + `A2DP Sink` (`Media audio`) with persistent phone profile toggles, temple-speaker call audio, and low idle battery drain on Glass EE2 (`OPM1.221111.001`) requires clearing nine separate gates across Java, SELinux properties, ARM64 Fluoride native code, link power/role policy, SDP startup ordering, Qualcomm audio policy XML, Qualcomm WCN3990 UART sleep, AVRCP timer suppression, and Android AudioFocus:

1. **AOSP RRO Resource & Profile Hygiene Gate (`Bluetooth.apk` + `BluetoothExt.apk`):**
   `profile_supported_hfpclient`, `profile_supported_a2dp_sink`, and `profile_supported_avrcp_controller` default to `false`, while phone-side server profiles (`enable_phone_policy`, `profile_supported_pbap` `0x112F`, `profile_supported_opp` `0x1105`, `profile_supported_hid`, `profile_supported_hdp`, and `org.codeaurora.bluetooth` OBEX FTP `0x1106` / DUN `0x1103`) default to `true` — polluting SDP as a phone/file-server and mutating Class of Device with `SERVICE_OBJECT_TRANSFER` (`0x100000`).
   - **Fix (`v2.2`):** Static RRO overlay (`GlassA2dpSinkOverlay.apk`, priority `99`) enables `HeadsetClientService`, `A2dpSinkService`, `A2dpMediaBrowserService`, and `AvrcpControllerService` while disabling `PhonePolicy`, `A2dpService` Source, `HeadsetService` AG, `HfpClientConnectionService`, `PanService` (`0x1115`/`0x1116` NAP "Internet access"), `PBAP`, `OPP`, `HID`, `HDP`, `org.codeaurora.bluetooth`, and `com.google.android.glass.companionservice` (applied while Bluetooth is cleanly stopped so `com.android.bluetooth` is never `SIGKILL`ed mid-connection).

2. **Qualcomm's `Config.addAudioProfiles()` Property Gate (`Bluetooth.vdex`):**
   In addition to AOSP's XML booleans, Qualcomm's `com.android.bluetooth.btservice.Config` checks `persist.service.bt.hfp.client`, `persist.service.bt.a2dp.sink`, and `persist.service.bt.avrcp.controller`.
   - **Fix:** `service.sh` sets `persist.service.bt.hfp.client=true`, `persist.service.bt.a2dp.sink=true`, and `persist.service.bt.avrcp.controller=true` (routing 16 kHz WBS mSBC / 8 kHz CVSD HFP calls natively through `sdm670-tavil-snd-card`'s `hfp-sco-wb` / `hfp-sco` ADSP loopback with Qualcomm Fluence Pro speaker-echo cancellation).

3. **Fluoride Native SDP Record & Glass XE Class of Device Gate (`/system/lib64/hw/bluetooth.default.so`):**
   - Google compiled EE2's `bluetooth.default.so` with `BTA_AV_SINK_INCLUDED=FALSE`, skipping `A2DP_AddRecord(0x110B)` (`UUID_SERVCLASS_AUDIO_SINK`) in `bta_av_api_register` (whereas `bta_hf_client_create_record` already registers `0x111E` `UUID_SERVCLASS_HF_HANDSFREE`).
   - Stock `BTA_DM_COD` advertises `0x5A020C` (`Major = 0x02 Phone / Smartphone`), which **iOS (`Settings → Bluetooth`) hides** from headset pairing.
   - **Fix:** `scripts/build_magisk_module.py` patches 4 ARM64 instructions in `bta_av_api_register` / `bta_av_dereg_comp` + the 3-byte `BTA_DM_COD` to **`0x240404` (`Audio | Rendering`, `Audio/Video`, `Wearable Headset Device` — identical to Glass Explorer Edition)** so phones expose both **Phone calls** and **Media audio**.

4. **Android 8.1 Car Head-Unit Mute, Priority & Touchpad Call Controls (`HeadphoneBridgeService` / `HfpCallActivity`):**
   - AOSP's `A2dpSinkStreamHandler` keeps the native Fluoride `AudioTrack` muted (`STATE_FOCUS_LOST`) until a local `MediaBrowser` client dispatches `play()` (`SNK_PLAY`) to `A2dpMediaBrowserService`.
   - Both `A2dpSinkService.setPriority()` (`bluetooth_a2dp_src_priority_*`) and `HeadsetClientService.setPriority()` (`bluetooth_headset_priority_*`) require `PRIORITY_ON (100)` (never `0 = OFF` and never `1000 = AUTO_CONNECT`) so the phone user can toggle **Phone calls** and **Media audio** independently without Glass auto-hijacking audio.
   - **Fix:** Zero-dependency `dist/GlassHeadphoneBridge.apk` (built into `GlassMate` as well; standalone bridge yields automatically when `GlassMate` is installed) unmutes A2DP streams, maintains `PRIORITY_ON (100)` on both profiles, keeps `SCAN_MODE_CONNECTABLE` active, and wakes a crisp `640×360` hands-free call HUD (**Tap to answer / mute mic · Swipe down to decline / hang up**).

5. **Fluoride Idle Link Drops, Piconet Role Stealing & Speaker Hijacking (`bluetooth.default.so`):**
   - Stock EE2 Fluoride tables force aggressive Slave-initiated Sniff/SSR (`1.28s` `Sniff4` on `BTA_ID_AVK`, `500ms` Sniff + SSR on `BTA_ID_AV` and `BTA_ID_HS`, `Sniff2` on `BTA_ID_JV`), a `5.0s` Link Supervision Timeout, `BTA_MASTER_ROLE_PREF` role stealing, and a 2-second `av_open_on_rc_timer` that initiates unsolicited outgoing `BTA_AvOpen`.
   - **Fix:** `scripts/build_magisk_module.py` neutralizes `av_open_on_rc_timer`, sets `BTA_ANY_ROLE` on `AV` + `JV`, widens LSTO to `20s`, and sets Slave-side Sniff/SSR entries on `AV`, `JV`, `HS` (HFP Client), and `AVK` to `BTA_DM_PM_NO_ACTION` (`ssr=0`) so the phone Master governs Sniff cleanly while active SCO calls stay `ACTIVE`.

6. **Qualcomm `WCN3990` (`cherokee`) UART Sleep vs Snapdragon XR1 Deep Suspend (`/vendor/lib64/hw/android.hardware.bluetooth@1.0-impl-qti.so`):**
   - Disabling `persist.service.bdroid.sibs=false` (`v1.8`) prevented `WCN3990` `WakeRetransTimeout` lockups, **but** stopped host `IbsHandler` from issuing `ClockOperation(USERIAL_OP_CLK_OFF, 0x5442)` on `/dev/ttyHS0`, leaving kernel wakelock `898000.qcom,qup_uart` permanently held (`~7.2 %/hr` screen-off drain instead of `~2.0 %/hr`).
   - Why `WCN3990` locked up in `v1.7`: when `IbsHandler::IsEnabled()` is `true`, `PatchDLManager::GetTlvFile()` leaves **both** NVM Tag `0x11` bit 7 (UART Software In-Band Sleep `0xFE`/`0xFD`/`0xFC`) **and** NVM Tag `0x1B` bit 0 (`38.4 MHz` CXO deep-power-collapse) enabled; without a dedicated `BT_WAKE` GPIO, `WCN3990` in CXO shutdown periodically misses `625 ns` `0xFD` wake pulses at `3.2 Mbps`.
   - **Fix (`v2.0`):** Keep `persist.service.bdroid.sibs=true` and patch 1 branch instruction in `PatchDLManager::GetTlvFile()` (`0x16B3C`: `b 0x17b78` → `b 0x17b64`) so `Tag 0x11` bit 7 (UART SIBS + host `USERIAL_OP_CLK_OFF`) stays **enabled** — letting Snapdragon XR1 enter full `PM_SUSPEND_MEM` deep suspend (`~1.6 %/hr` verified over 4h idle) — while clearing **only** `Tag 0x1B` bit 0 so `WCN3990` always acknowledges `0xFD` immediately with zero lockups!

7. **Native Fluoride HCI EIR & Scan-Enable Startup Race (`0x110B` / `0x111E` Disappearing on Paired Phones):**
   - Android 8.1's `AdapterService` starts `[2] A2dpSinkService` (`0x110B` Media audio) ~25 ms before `[8] HeadsetClientService` (`0x111E` Phone calls), and Fluoride's `btif_dm` writes `HCI_Write_Extended_Inquiry_Response` (`0x0c52`) and opens `HCI_Write_Scan_Enable` (`0x0c1a`) *before* `HeadsetClientService` registers its live `0x111E` SDP record (while `btif_storage` pre-populates `BluetoothAdapter.getUuids()` from disk `bt_config.conf`). If a paired phone scans or page-connects during that window, it caches a single-function `0x110B`-only profile table and drops **Phone calls** in Bluetooth Settings.
   - **Fix (`v2.2`):** `scripts/build_magisk_module.py` gates both `BTM_WriteEIR` and `btsnd_hcic_write_scan_enable` directly in native `bluetooth.default.so` on `bta_hf_client_cb.scb.sdp_handle != 0` (`0x2ED0E0`), automatically asserting the atomic `[0x110B + 0x111E]` EIR and `HCI_Write_Scan_Enable` at the end of `bta_dm_eir_update_uuid(0x111E, 1)`, paired with a proxy-bound Java SDP gate and staggered one-shot post-startup `HeadsetClient` + `A2dpSink` reconnect.

8. **Qualcomm SDM710 `Earpiece` Audio Policy Routing Bug (`/vendor/etc/audio/audio_policy_configuration.xml`):**
   - Google removed `<item>Earpiece</item>` from `/vendor/etc/audio_policy_configuration.xml`, **but** Qualcomm's `audioserver` loads `/vendor/etc/audio/audio_policy_configuration.xml` first, where `<item>Earpiece</item>` was left in `<attachedDevices>` — routing `STREAM_VOICE_CALL` and `STREAM_BLUETOOTH_SCO` to unpopulated WCD9340 `EAR` pins instead of Glass EE2's temple `Speaker`.
   - **Fix (`v2.1`):** Systemlessly strips `<item>Earpiece</item>` from `/vendor/etc/audio/audio_policy_configuration.xml` (and enforces `AudioManager.setSpeakerphoneOn(true)` on HFP SCO audio connect) so voice calls always play clearly through the Glass temple speaker.

9. **Android 8.1 AVRCP Controller 2-Second `rc_play_status_timer` Deep-Suspend Killer (`bluetooth.default.so` `btif_rc.cc`):**
   - Whenever a paired phone holds a media session (even silent at `pos 0`), Android 8.1's `AvrcpControllerService` (`btif_rc.cc`) arms `p_dev->rc_play_status_timer` (`BTIF_RC_PLAY_STATUS_TIMER = 2000 ms`) to poll `AVRC_PDU_GET_PLAY_STATUS` every 2.0 seconds for car head-unit progress bars. Each 2-second poll wakes `898000.qcom,qup_uart` via SIBS and holds `hal_bluetooth_lock` for `~1.16s`, leaving only `~0.83s` idle between polls and aborting 100% of Snapdragon XR1 `PM_SUSPEND_MEM` deep-suspend attempts (`~11 %/hr` idle drain instead of `~1.8 %/hr`).
   - **Fix (`v2.3`):** `scripts/build_magisk_module.py` skips `p_dev->rc_play_status_timer` creation/scheduling in `btif_rc.cc` while preserving push-based AVRCP event notifications (`AVRC_EVT_PLAY_STATUS_CHANGE`, `AVRC_EVT_TRACK_CHANGE`), AVRCP transport controls, `A2dpMediaBrowserService` audio-focus unmuting, A2DP Sink playback, and HFP Hands-Free calls.

---

## Quick Start

### 1. Build the Magisk Module from Your Connected EE2

```bash
./scripts/build_bridge_apk.sh
python3 scripts/build_magisk_module.py
```

### 2. Install the Module & Headset Bridge

```bash
# Install the standalone bridge APK (optional if you already run GlassMate)
adb install -r dist/GlassHeadphoneBridge.apk

# Push the Magisk module to Glass Downloads
adb push dist/glass_ee2_a2dp_sink_magisk.zip /sdcard/Download/
```

On Glass EE2:
1. Open **Magisk** → **Modules** → **Install from storage** → select `glass_ee2_a2dp_sink_magisk.zip` (or let `GlassMate` OTA update & apply it automatically).
2. Tap **Reboot**.
3. *(Note for already-paired phones)*: If your phone was paired to Glass EE2 before `v2.0`, toggle Bluetooth off/on (or **Forget / Unpair** and re-pair once) so the phone refreshes its cached SDP service table and displays both **Phone calls** and **Media audio** toggles.

---

## Binary Patch Reference (`OPM1.221111.001`)

### 1. `/system/lib64/hw/bluetooth.default.so` (`3,058,296` bytes)

| File Offset | Virtual Addr | Function / Symbol | Original Bytes & Instruction | Patched Bytes & Instruction | Purpose |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `0x02FB10` | `0x040B10` | `bta_av_api_register` | `48 21 82 52 9F 02 08 6B`<br>`mov w8, #0x110a; cmp w20, w8` | `88 7E 01 53 1F 15 22 71`<br>`lsr w8, w20, #1; cmp w8, #0x885` | Enter SDP registration block for both `0x110A` (Source) and `0x110B` (Sink) |
| `0x02FB2C` | `0x040B2C` | `bta_av_api_register` | `40 21 82 52`<br>`mov w0, #0x110a` | `E0 03 14 2A`<br>`mov w0, w20` | Pass `0x110B` (`UUID_SERVCLASS_AUDIO_SINK`) to `A2DP_AddRecord()` |
| `0x02FB44` | `0x040B44` | `bta_av_api_register` | `40 21 82 52`<br>`mov w0, #0x110a` | `E0 03 14 2A`<br>`mov w0, w20` | Pass `0x110B` to `bta_sys_add_uuid()` (EIR + Adapter UUIDs) |
| `0x02DB64` | `0x03EB64` | `bta_av_dereg_comp` | `40 21 82 52`<br>`mov w0, #0x110a` | `60 21 82 52`<br>`mov w0, #0x110b` | Cleanly remove `0x110B` UUID on Bluetooth disable |
| `0x0838FC` | `0x0948FC` | `btif_av_state_idle_handler` | `48 F2 04 94`<br>`bl alarm_set_on_mloop` | `1F 20 03 D5`<br>`nop` | Disable 2s `av_open_on_rc_timer` (prevents speaker hijacking & AVDTP collisions) |
| `0x26E74C` | `0x27F74C` | `bta_dm_cfg.dev_class` | `5A 02 0C`<br>`Phone / Smartphone` | `24 04 04`<br>`Audio\|Rendering, Audio/Video, Wearable Headset` | Match Glass XE CoD (`0x240404`) so Android & iOS expose Calls + Media |
| `0x26E754` | `0x27F754` | `bta_dm_cfg` (`link_super_tout`, `avoid_scatter`) | `40 1F 01`<br>`5.0s LSTO, avoid_scatter=1` | `00 7D 00`<br>`20.0s LSTO, avoid_scatter=0` | Widen Link Supervision Timeout to `20s` and disable forced scatternet switches |
| `0x26E767` | `0x27F767` | `bta_dm_rm_cfg` (`BTA_ID_JV`) | `17 FF 01`<br>`BTA_MASTER_ROLE_PREF` | `17 FF 00`<br>`BTA_ANY_ROLE` | Stop RFCOMM sockets (`BTA_ID_JV`) from stealing Master role |
| `0x26E76A` | `0x27F76A` | `bta_dm_rm_cfg` (`BTA_ID_AV`) | `12 FF 01`<br>`BTA_MASTER_ROLE_PREF` | `12 FF 00`<br>`BTA_ANY_ROLE` | Let paired phone keep Master role of its piconet |
| `0x26E8DF` | `0x27F8DF` | `bta_dm_pm_spec[4]` (`BTA_ID_AV` `ssr`, `CONN_OPEN`) | `02 20 00 58 1B` | `00 01 00 00 00` | Disable SSR & Slave-initiated Sniff on A2DP open |
| `0x26E910` | `0x27F910` | `bta_dm_pm_spec[4]` (`BTA_ID_AV` `CONN_IDLE`) | `20 00 58 1B` | `01 00 00 00` | Let phone Master govern idle A2DP Sniff |
| `0x26E929` | `0x27F929` | `bta_dm_pm_spec[5]` (`BTA_ID_JV` `ssr`, `CONN_OPEN`) | `01 22 00 30 75` | `00 01 00 00 00` | Disable SSR & Slave-initiated Sniff on RFCOMM open |
| `0x26E95A` | `0x27F95A` | `bta_dm_pm_spec[5]` (`BTA_ID_JV` `CONN_IDLE`/`BUSY`) | `22 00 30 75 ... 22 00 30 75` | `01 00 00 00 ... 01 00 00 00` | Let phone Master govern Sniff when RFCOMM + A2DP/HFP coexist |
| `0x26EA9B` | `0x27FA9B` | `bta_dm_pm_spec[10]` (`BTA_ID_HS` `ssr`, `CONN_OPEN`) | `02 40 00 00 00` | `00 01 00 00 00` | Disable SSR & unsolicited mode change on HFP Client connect |
| `0x26EAAC` | `0x27FAAC` | `bta_dm_pm_spec[10]` (`BTA_ID_HS` `APP_OPEN`) | `40 00 00 00` | `01 00 00 00` | Preserve phone Master Sniff policy when HFP Client opens |
| `0x26EACC` | `0x27FACC` | `bta_dm_pm_spec[10]` (`BTA_ID_HS` `CONN_IDLE`) | `20 00 88 13`<br>`500ms Sniff @ 5s` | `01 00 00 00`<br>`NO_ACTION` | Prevent Slave-initiated `500ms` Sniff drops on idle HFP Client links |
| `0x26EB2F` | `0x27FB2F` | `bta_dm_pm_spec[12]` (`BTA_ID_AVK` `ssr`, `CONN_OPEN`) | `02 20 00 B8 0B` | `00 01 00 00 00` | Disable SSR & forced `500ms` Sniff on A2DP Sink open |
| `0x26EB60` | `0x27FB60` | `bta_dm_pm_spec[12]` (`BTA_ID_AVK` `CONN_IDLE`) | `24 00 B8 0B` | `01 00 00 00` | Eliminate forced `1.28s` Sniff4 drops on silent A2DP Sink links |
| `0x26EC64` | `0x27FC64` | `bta_dm_eir_cfg` (`uuid16_mask[0]`) | `FF FF FF FF` | `FF FF F1 FF` | Exclude `PANU`/`NAP`/`GN` (`0x1115..0x1117`) from EIR UUID mask |
| `0x14B508` | `0x15C508` | `BTM_WriteEIR` | `BTM_TRACE_API` log block (`48` bytes) | `ldr w8, [bta_hf_client_cb.scb.sdp_handle]` EIR + scan-enable gate | Suppress premature `0x0c52` EIR & `0x0c1a` Scan-Enable until `0x111E` HFP SDP record is live |
| `0x179070` | `0x18A070` | `btsnd_hcic_write_scan_enable` | `F3 0F 1E F8` (`str x19, [sp, #-0x20]!`) | `2C 49 FF 17` (`b 0x15c520`) | Route `HCI_Write_Scan_Enable` through HFP SDP readiness gate |
| `0x035730` | `0x046730` | `bta_dm_eir_update_uuid` | `APPL_TRACE_DEBUG` block (`56` bytes) | Post-`0x111E` `HCI_Write_Scan_Enable` restore (`56` bytes) | Open Page/Inquiry Scan immediately after atomic `[0x110B + 0x111E]` EIR is written |
| `0x0CC714` | `0x0DD714` | `btif_rc` (`handle_notification_response`) | `E1 01 00 54` (`b.ne 0xdd750`) | `0F 00 00 14` (`b 0xdd750`) | Skip 2s `p_dev->rc_play_status_timer` polling on `PLAY_STATUS_CHANGE` so XR1 enters `PM_SUSPEND_MEM` |
| `0x0CC7F0` | `0x0DD7F0` | `btif_rc` (`handle_get_play_status_response`) | `8E CE 03 94` (`bl alarm_is_scheduled`) | `0D 00 00 14` (`b 0xdd824`) | Skip 2s `p_dev->rc_play_status_timer` polling on `GET_PLAY_STATUS` response |
| `0x0D00C4` | `0x0E10C4` | `btif_rc_play_status_timeout_handler` | `56 C0 03 14` (`b alarm_set_on_mloop`) | `C0 03 5F D6` (`ret`) | Never re-arm `p_dev->rc_play_status_timer` |

- **Stock `bluetooth.default.so` SHA-256:** `e1258d8466403ff8235160e57498e340fac4ae0e693927a23a3b78bc67b13f7f`
- **Patched `bluetooth.default.so` SHA-256 (`v2.3`):** `bbd8ca7b4c2ae837e091afe77ff143f9f7e43f84b7ba29c39fb6798580722f89`

### 2. `/vendor/lib64/hw/android.hardware.bluetooth@1.0-impl-qti.so` (`201,136` bytes)

| File Offset | Virtual Addr | Function / Symbol | Original Bytes & Instruction | Patched Bytes & Instruction | Purpose |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `0x016B3C` | `0x017B3C` | `PatchDLManager::GetTlvFile` | `0F 00 00 14`<br>`b 0x17b78` | `0A 00 00 14`<br>`b 0x17b64` | Clear only WCN3990 NVM Tag `0x1B` bit 0 (CXO shutdown) while keeping Tag `0x11` bit 7 (UART SIBS + `898000.qcom,qup_uart` clock-off) active for Snapdragon XR1 `PM_SUSPEND_MEM` deep suspend |

- **Stock `android.hardware.bluetooth@1.0-impl-qti.so` SHA-256:** `d2add86ae5ec8ea33f0e28b5f0206c62704a1c5ea076be192995482dc04a4bb2`
- **Patched `android.hardware.bluetooth@1.0-impl-qti.so` SHA-256 (`v2.0`):** `cf849695d79b501c4822d2605aa9e70f56fea92b50cbc0c7193604b988db2013`

---

## Uninstalling / Reverting to Stock

Disable or remove **Glass EE2 Bluetooth Headset (Calls + Media Audio)** in Magisk Manager, run:

```bash
adb shell su -c '
  setprop persist.service.bt.a2dp.sink false
  setprop persist.service.bt.avrcp.controller false
  setprop persist.service.bt.hfp.client false
  setprop persist.service.bdroid.sibs true
  setprop persist.adb.tcp.port -1
  pm enable com.android.bluetooth/.a2dp.A2dpService
  pm enable com.android.bluetooth/.hfp.HeadsetService
  pm disable com.android.bluetooth/.a2dpsink.A2dpSinkService
  pm disable com.android.bluetooth/.a2dpsink.mbs.A2dpMediaBrowserService
  pm disable com.android.bluetooth/.avrcpcontroller.AvrcpControllerService
  pm disable com.android.bluetooth/.hfpclient.HeadsetClientService
'
adb uninstall com.bw.glass.headphonebridge
adb reboot
```

---

## License

MIT License — see [LICENSE](LICENSE).
