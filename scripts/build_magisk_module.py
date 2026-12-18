#!/usr/bin/env python3
"""
Builds `dist/glass_ee2_a2dp_sink_magisk.zip` (v2.3: Disable 2s AVRCP rc_play_status_timer Polling for Deep Suspend, Native HCI EIR/Scan-Enable SDP Gate, PAN Removal & Auto-Reconnect)
for Google Glass Enterprise Edition 2 (`OPM1.221111.001` / Android 8.1 Oreo) without
redistributing proprietary binaries in Git.

Usage:
  1. Connect Glass EE2 via USB with ADB enabled (or pass `--input` / `--qti-input` / `--audio-policy-input`):
       python3 scripts/build_magisk_module.py
  2. Push & install `dist/glass_ee2_a2dp_sink_magisk.zip` in Magisk Manager -> Modules -> Install from storage
     (or let GlassMate's OTA updater stage & hot-apply it automatically).
"""

import argparse
import hashlib
import os
import re
import shutil
import struct
import subprocess
import tempfile
import zipfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
TEMPLATE_DIR = REPO_ROOT / "magisk-template"
DEFAULT_OUT = REPO_ROOT / "dist" / "glass_ee2_a2dp_sink_magisk.zip"

STOCK_SHA256_OPM1_221111_001 = "e1258d8466403ff8235160e57498e340fac4ae0e693927a23a3b78bc67b13f7f"
LEGACY_V14_SHA256_OPM1_221111_001 = "609f4b7f545982258da909544a84cdc874c1cfb6c689ee7fb322f9ac3e491c61"
LEGACY_V15_SHA256_OPM1_221111_001 = "5850da7f0cf331ffafd34da98f87e2194c8e75aa06a49e241ab662e49ee2488b"
LEGACY_V18_SHA256_OPM1_221111_001 = "e14bdcca3dfe3a033e6a6673b231481c3809b012f0b0c0deb474f9692e4fcd71"
LEGACY_V21_SHA256_OPM1_221111_001 = "94307cbab891ab6fba184a85028348118d07a1748f6da0de758e5b6eb0bdd224"
LEGACY_V22_SHA256_OPM1_221111_001 = "7f2755ee76d0987939a6cbe5f034137ff9b2f70c3c178c4c4b2023c4a06e2622"
PATCHED_SHA256_OPM1_221111_001 = "bbd8ca7b4c2ae837e091afe77ff143f9f7e43f84b7ba29c39fb6798580722f89"

QTI_STOCK_SHA256_OPM1_221111_001 = "d2add86ae5ec8ea33f0e28b5f0206c62704a1c5ea076be192995482dc04a4bb2"
QTI_PATCHED_SHA256_OPM1_221111_001 = "cf849695d79b501c4822d2605aa9e70f56fea92b50cbc0c7193604b988db2013"

# Exact patches for Glass EE2 OPM1.221111.001 /system/lib64/hw/bluetooth.default.so:
# 1. bta_av_api_register (va 0x40b10, file off 0x2fb10):
#      mov w8, #0x110a ; cmp w20, w8   ->   lsr w8, w20, #1 ; cmp w8, #0x885
#    Accepts both 0x110A (AudioSource) and 0x110B (AudioSink) for SDP record creation.
# 2. bta_av_api_register (va 0x40b2c, file off 0x2fb2c):
#      mov w0, #0x110a                 ->   mov w0, w20
#    Passes `profile_initialized` (0x110B for Sink) to A2DP_AddRecord().
# 3. bta_av_api_register (va 0x40b44, file off 0x2fb44):
#      mov w0, #0x110a                 ->   mov w0, w20
#    Passes `profile_initialized` (0x110B for Sink) to bta_sys_add_uuid().
# 4. bta_av_dereg_comp (va 0x3eb64, file off 0x2db64):
#      mov w0, #0x110a                 ->   mov w0, #0x110b
#    Removes 0x110B from EIR on Bluetooth teardown.
# 5. btif_av_state_idle_handler BTA_AV_RC_OPEN_EVT (va 0x948fc, file off 0x838fc):
#      bl alarm_set_on_mloop (av_open_on_rc_timer, 2s) -> nop
#    Stops Fluoride from initiating an unsolicited outgoing BTA_AvOpen 2s after AVRCP opens.
# 6. bta_dm_cfg.dev_class / BTA_DM_COD (va 0x27f74c, file off 0x26e74c):
#      5a 02 0c (Phone / Smartphone)   ->   24 04 04 (Audio|Rendering, Audio/Video, Wearable Headset)
#    Matches Glass Explorer Edition (XE) Class of Device so Android & iOS expose both
#    `Phone calls` (HFP Hands-Free 0x111E) and `Media audio` (A2DP Sink 0x110B).
# 7. bta_dm_cfg.link_super_tout + avoid_scatter (va 0x27f754, file off 0x26e754):
#      40 1f 01 (5.00s LSTO, avoid_scatter=TRUE) -> 00 7d 00 (20.00s LSTO, avoid_scatter=FALSE)
# 8. bta_dm_rm_cfg BTA_ID_JV + BTA_ID_AV role preferences (va 0x27f767..0x27f76c, file off 0x26e767..0x26e76c):
#      17 ff 01 / 12 ff 01 (BTA_MASTER_ROLE_PREF) -> 17 ff 00 / 12 ff 00 (BTA_ANY_ROLE)
# 9. bta_dm_pm_spec[4] (BTA_ID_AV), spec[5] (BTA_ID_JV), spec[10] (BTA_ID_HS / HFP Client),
#    and spec[12] (BTA_ID_AVK) idle power policy:
#      Disables Sniff Subrating (ssr -> 0) and changes Slave-initiated Sniff timers
#      to BTA_DM_PM_NO_ACTION (01 00 00 00) while preserving allow_mask and CONN_BUSY ACTIVE (0x40)
#      so the phone Master governs Sniff cleanly without dropping idle media or hands-free links.
PATCHES = [
    (
        "bta_av_api_register UUID gate (0x2fb10)",
        0x2FB10,
        (struct.pack("<II", 0x52822148, 0x6B08029F),),
        struct.pack("<II", 0x53017E88, 0x7122151F),
    ),
    (
        "A2DP_AddRecord UUID arg (0x2fb2c)",
        0x2FB2C,
        (struct.pack("<I", 0x52822140),),
        struct.pack("<I", 0x2A1403E0),
    ),
    (
        "bta_sys_add_uuid UUID arg (0x2fb44)",
        0x2FB44,
        (struct.pack("<I", 0x52822140),),
        struct.pack("<I", 0x2A1403E0),
    ),
    (
        "bta_av_dereg_comp UUID arg (0x2db64)",
        0x2DB64,
        (struct.pack("<I", 0x52822140),),
        struct.pack("<I", 0x52822160),
    ),
    (
        "btif_av_state_idle_handler disable av_open_on_rc_timer (0x838fc)",
        0x838FC,
        (struct.pack("<I", 0x9404F248),),
        struct.pack("<I", 0xD503201F),
    ),
    (
        "BTA_DM_COD Class of Device -> Wearable Headset 0x240404 like Glass XE (0x26e74c)",
        0x26E74C,
        (b"\x5a\x02\x0c", b"\x24\x04\x18"),
        b"\x24\x04\x04",
    ),
    (
        "bta_dm_cfg link_super_tout 20s + avoid_scatter=false (0x26e754)",
        0x26E754,
        (b"\x40\x1f\x01",),
        b"\x00\x7d\x00",
    ),
    (
        "bta_dm_rm_cfg BTA_ID_JV -> BTA_ANY_ROLE (0x26e767)",
        0x26E767,
        (b"\x17\xff\x01",),
        b"\x17\xff\x00",
    ),
    (
        "bta_dm_rm_cfg BTA_ID_AV -> BTA_ANY_ROLE (0x26e76a)",
        0x26E76A,
        (b"\x12\xff\x01",),
        b"\x12\xff\x00",
    ),
    (
        "bta_dm_pm_spec[4] BTA_ID_AV ssr=0 + CONN_OPEN NO_ACTION (0x26e8df)",
        0x26E8DF,
        (b"\x02\x20\x00\x58\x1b",),
        b"\x00\x01\x00\x00\x00",
    ),
    (
        "bta_dm_pm_spec[4] BTA_ID_AV CONN_IDLE NO_ACTION (0x26e910)",
        0x26E910,
        (b"\x20\x00\x58\x1b",),
        b"\x01\x00\x00\x00",
    ),
    (
        "bta_dm_pm_spec[5] BTA_ID_JV ssr=0 + CONN_OPEN NO_ACTION (0x26e929)",
        0x26E929,
        (b"\x01\x22\x00\x30\x75",),
        b"\x00\x01\x00\x00\x00",
    ),
    (
        "bta_dm_pm_spec[5] BTA_ID_JV CONN_IDLE/BUSY NO_ACTION (0x26e95a)",
        0x26E95A,
        (b"\x22\x00\x30\x75\x00\x00\x00\x00\x22\x00\x30\x75",),
        b"\x01\x00\x00\x00\x00\x00\x00\x00\x01\x00\x00\x00",
    ),
    (
        "bta_dm_pm_spec[10] BTA_ID_HS (HFP Client) ssr=0 + CONN_OPEN NO_ACTION (0x26ea9b)",
        0x26EA9B,
        (b"\x02\x40\x00\x00\x00",),
        b"\x00\x01\x00\x00\x00",
    ),
    (
        "bta_dm_pm_spec[10] BTA_ID_HS (HFP Client) APP_OPEN NO_ACTION (0x26eaac)",
        0x26EAAC,
        (b"\x40\x00\x00\x00",),
        b"\x01\x00\x00\x00",
    ),
    (
        "bta_dm_pm_spec[10] BTA_ID_HS (HFP Client) CONN_IDLE NO_ACTION (0x26eacc)",
        0x26EACC,
        (b"\x20\x00\x88\x13",),
        b"\x01\x00\x00\x00",
    ),
    (
        "bta_dm_pm_spec[12] BTA_ID_AVK ssr=0 + CONN_OPEN NO_ACTION (0x26eb2f)",
        0x26EB2F,
        (b"\x02\x20\x00\xb8\x0b",),
        b"\x00\x01\x00\x00\x00",
    ),
    (
        "bta_dm_pm_spec[12] BTA_ID_AVK CONN_IDLE NO_ACTION (0x26eb60)",
        0x26EB60,
        (b"\x24\x00\xb8\x0b",),
        b"\x01\x00\x00\x00",
    ),
    (
        "bta_dm_eir_cfg exclude PANU/NAP/GN 0x1115..0x1117 from EIR mask (0x26ec64)",
        0x26EC64,
        (b"\xff\xff\xff\xff",),
        b"\xff\xff\xf1\xff",
    ),
    (
        "BTM_WriteEIR + btsnd_hcic_write_scan_enable SDP readiness gate on bta_hf_client_cb.scb.sdp_handle (0x14b508)",
        0x14B508,
        (
            bytes.fromhex(
                "480c00d008e147f949df8b52410800f0400080520869693821443d91a001a0721f0d0071e30000547835fb9706000014"
            ),
        ),
        struct.pack(
            "<12I",
            0xB0000C88,
            0xB940E108,
            0x350001E8,
            0xAA1303E0,
            0x9401DA60,
            0x1400000F,
            0xB0000C88,
            0xB940E108,
            0x7100011F,
            0x1A8003E0,
            0xF81E0FF3,
            0x1400B6D0,
        ),
    ),
    (
        "btsnd_hcic_write_scan_enable jump to HFP SDP readiness gate (0x179070)",
        0x179070,
        (struct.pack("<I", 0xF81E0FF3),),
        struct.pack("<I", 0x17FF492C),
    ),
    (
        "bta_dm_eir_update_uuid restore HCI_Write_Scan_Enable once 0x111E HFP SDP record & EIR are live (0x35730)",
        0x35730,
        (
            bytes.fromhex(
                "a80240391f110071830100540815009008c546f9fd7b42a9f44f41a9610f00d0029d42b9039942b921b4389160a08052f50743f8eb8cff17"
            ),
        ),
        struct.pack(
            "<14I",
            0x360001D4,
            0x528223C8,
            0x6B28227F,
            0x54000161,
            0x90001508,
            0xF947E108,
            0x79781109,
            0x7978150A,
            0x7200053F,
            0x1A9F07E0,
            0x331F0140,
            0x34000060,
            0x94050E44,
            0xD503201F,
        ),
    ),
    (
        "btif_rc handle_notification_response disable 2s rc_play_status_timer polling (0xcc714)",
        0xCC714,
        (struct.pack("<I", 0x540001E1),),
        struct.pack("<I", 0x1400000F),
    ),
    (
        "btif_rc handle_get_play_status_response disable 2s rc_play_status_timer polling (0xcc7f0)",
        0xCC7F0,
        (struct.pack("<I", 0x9403CE8E),),
        struct.pack("<I", 0x1400000D),
    ),
    (
        "btif_rc_play_status_timeout_handler never re-arm rc_play_status_timer (0xd00c4)",
        0xD00C4,
        (struct.pack("<I", 0x1403C056),),
        struct.pack("<I", 0xD65F03C0),
    ),
]

# Exact patch for Glass EE2 OPM1.221111.001 /vendor/lib64/hw/android.hardware.bluetooth@1.0-impl-qti.so:
# PatchDLManager::GetTlvFile (va 0x17b3c, file off 0x16b3c):
#   b 0x17b78 (0f 00 00 14) -> b 0x17b64 (0a 00 00 14)
QTI_PATCHES = [
    (
        "PatchDLManager::GetTlvFile clear Tag 0x1B bit 0 while keeping Tag 0x11 SIBS active (0x16b3c)",
        0x16B3C,
        (struct.pack("<I", 0x1400000F),),
        struct.pack("<I", 0x1400000A),
    ),
]


def find_adb() -> str:
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    candidates = []
    if sdk:
        candidates.append(os.path.join(sdk, "platform-tools", "adb"))
    candidates.append(os.path.expanduser("~/Library/Android/sdk/platform-tools/adb"))
    candidates.append(os.path.expanduser("~/Android/Sdk/platform-tools/adb"))
    found = shutil.which("adb")
    if found:
        candidates.append(found)
    for c in candidates:
        if c and os.path.isfile(c) and os.access(c, os.X_OK):
            return c
    raise RuntimeError("Could not find `adb`. Set ANDROID_HOME or pass --input /path/to/bluetooth.default.so")


def pull_bluetooth_so(adb_bin: str, serial: str | None, dest: Path) -> None:
    cmd = [adb_bin]
    if serial:
        cmd += ["-s", serial]
    cmd += ["pull", "/system/lib64/hw/bluetooth.default.so", str(dest)]
    print("Pulling /system/lib64/hw/bluetooth.default.so from Glass EE2...")
    subprocess.run(cmd, check=True)


def try_pull_qti_so(adb_bin: str, serial: str | None) -> bytes | None:
    base = [adb_bin] + (["-s", serial] if serial else [])
    with tempfile.TemporaryDirectory() as tmp:
        dest = Path(tmp) / "qti.so"
        res = subprocess.run(
            base + ["pull", "/vendor/lib64/hw/android.hardware.bluetooth@1.0-impl-qti.so", str(dest)],
            capture_output=True,
        )
        if res.returncode == 0 and dest.is_file() and dest.stat().st_size > 100_000:
            return dest.read_bytes()
        res_su = subprocess.run(
            base + ["shell", "su -c 'cat /vendor/lib64/hw/android.hardware.bluetooth@1.0-impl-qti.so'"],
            capture_output=True,
        )
        if res_su.returncode == 0 and len(res_su.stdout) == 201136:
            return res_su.stdout
    return None


def try_pull_audio_policy_xml(adb_bin: str, serial: str | None) -> bytes | None:
    base = [adb_bin] + (["-s", serial] if serial else [])
    with tempfile.TemporaryDirectory() as tmp:
        dest = Path(tmp) / "audio_policy_configuration.xml"
        res = subprocess.run(
            base + ["pull", "/vendor/etc/audio/audio_policy_configuration.xml", str(dest)],
            capture_output=True,
        )
        if res.returncode == 0 and dest.is_file() and dest.stat().st_size > 1_000:
            return dest.read_bytes()
    return None


def patch_audio_policy_xml(raw: bytes) -> bytes:
    """
    Removes `<item>Earpiece</item>` from `<attachedDevices>` in Qualcomm SDM710's
    `/vendor/etc/audio/audio_policy_configuration.xml` (matching Google's own change in
    `/vendor/etc/audio_policy_configuration.xml`) so STREAM_VOICE_CALL and STREAM_BLUETOOTH_SCO
    route to Glass EE2's temple Speaker instead of unpopulated WCD9340 EAR pins.
    """
    text = raw.decode("utf-8")
    patched, count = re.subn(r"^[ \t]*<item>Earpiece</item>[ \t]*\r?\n", "", text, flags=re.MULTILINE)
    if count > 0:
        print("  [patched] /vendor/etc/audio/audio_policy_configuration.xml: removed <item>Earpiece</item>")
    else:
        print("  [already applied] /vendor/etc/audio/audio_policy_configuration.xml: <item>Earpiece</item> absent")
    return patched.encode("utf-8")


def apply_patch_table(raw: bytes, label: str, table: list, expected_out_sha: str, valid_in_shas: tuple[str, ...]) -> bytes:
    in_sha = hashlib.sha256(raw).hexdigest()
    print(f"Input {label}: {len(raw)} bytes (sha256={in_sha})")
    if expected_out_sha and in_sha == expected_out_sha:
        print(f"Input {label} is already patched for v2.3 OPM1.221111.001 — keeping as-is.")
        return raw

    buf = bytearray(raw)
    for desc, offset, expected_variants, replacement in table:
        actual = bytes(buf[offset : offset + len(replacement)])
        if actual == replacement:
            print(f"  [already applied] {desc}")
            continue
        if actual not in expected_variants:
            exp_str = " or ".join(v.hex() for v in expected_variants)
            raise RuntimeError(
                f"Byte mismatch at {desc}: expected {exp_str}, found {actual.hex()}. "
                f"Ensure your Glass EE2 is running firmware OPM1.221111.001."
            )
        buf[offset : offset + len(replacement)] = replacement
        print(f"  [patched] {desc}")

    out_bytes = bytes(buf)
    out_sha = hashlib.sha256(out_bytes).hexdigest()
    print(f"Patched {label} sha256={out_sha}")
    if expected_out_sha and in_sha in valid_in_shas and out_sha != expected_out_sha:
        raise RuntimeError(f"Unexpected output SHA-256 for {label} after patching: {out_sha}")
    return out_bytes


def patch_bluetooth_so(raw: bytes) -> bytes:
    return apply_patch_table(
        raw,
        "bluetooth.default.so",
        PATCHES,
        PATCHED_SHA256_OPM1_221111_001,
        (
            STOCK_SHA256_OPM1_221111_001,
            LEGACY_V14_SHA256_OPM1_221111_001,
            LEGACY_V15_SHA256_OPM1_221111_001,
            LEGACY_V18_SHA256_OPM1_221111_001,
            LEGACY_V21_SHA256_OPM1_221111_001,
            LEGACY_V22_SHA256_OPM1_221111_001,
        ),
    )


def patch_qti_bt_hal_so(raw: bytes) -> bytes:
    return apply_patch_table(
        raw,
        "android.hardware.bluetooth@1.0-impl-qti.so",
        QTI_PATCHES,
        QTI_PATCHED_SHA256_OPM1_221111_001,
        (QTI_STOCK_SHA256_OPM1_221111_001,),
    )


def build_zip(
    patched_bt_so: bytes,
    patched_qti_so: bytes | None,
    patched_audio_policy_xml: bytes | None,
    out_zip: Path,
) -> None:
    out_zip.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        stage = Path(tmp) / "module"
        shutil.copytree(TEMPLATE_DIR, stage)
        so_dest = stage / "system" / "lib64" / "hw" / "bluetooth.default.so"
        so_dest.parent.mkdir(parents=True, exist_ok=True)
        so_dest.write_bytes(patched_bt_so)

        if patched_qti_so is not None:
            qti_dest = stage / "system" / "vendor" / "lib64" / "hw" / "android.hardware.bluetooth@1.0-impl-qti.so"
            qti_dest.parent.mkdir(parents=True, exist_ok=True)
            qti_dest.write_bytes(patched_qti_so)

        if patched_audio_policy_xml is not None:
            ap_dest = stage / "system" / "vendor" / "etc" / "audio" / "audio_policy_configuration.xml"
            ap_dest.parent.mkdir(parents=True, exist_ok=True)
            ap_dest.write_bytes(patched_audio_policy_xml)

        with zipfile.ZipFile(out_zip, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            for root, dirs, files in os.walk(stage):
                rel_root = Path(root).relative_to(stage)
                for f in sorted(files):
                    full_path = Path(root) / f
                    arcname = str(rel_root / f) if str(rel_root) != "." else f
                    zf.write(full_path, arcname)

    zip_sha = hashlib.sha256(out_zip.read_bytes()).hexdigest()
    print(f"\nBuilt Magisk module: {out_zip} ({out_zip.stat().st_size} bytes, sha256={zip_sha})")


def main() -> None:
    parser = argparse.ArgumentParser(description="Build Glass EE2 Bluetooth Headset (Calls + Media) Magisk module.")
    parser.add_argument("--input", type=Path, help="Path to EE2 /system/lib64/hw/bluetooth.default.so")
    parser.add_argument(
        "--qti-input",
        type=Path,
        help="Path to EE2 /vendor/lib64/hw/android.hardware.bluetooth@1.0-impl-qti.so",
    )
    parser.add_argument(
        "--audio-policy-input",
        type=Path,
        help="Path to EE2 /vendor/etc/audio/audio_policy_configuration.xml",
    )
    parser.add_argument("--serial", "-s", help="Optional ADB device serial")
    parser.add_argument("--output", "-o", type=Path, default=DEFAULT_OUT, help="Output Magisk zip path")
    args = parser.parse_args()

    adb_bin = None
    if args.input:
        raw_bt = args.input.read_bytes()
    else:
        adb_bin = find_adb()
        with tempfile.TemporaryDirectory() as tmp:
            pulled = Path(tmp) / "bluetooth.default.so"
            pull_bluetooth_so(adb_bin, args.serial, pulled)
            raw_bt = pulled.read_bytes()

    raw_qti = None
    if args.qti_input:
        raw_qti = args.qti_input.read_bytes()
    else:
        if adb_bin is None:
            try:
                adb_bin = find_adb()
            except RuntimeError:
                adb_bin = None
        if adb_bin is not None:
            raw_qti = try_pull_qti_so(adb_bin, args.serial)

    raw_audio_policy = None
    if args.audio_policy_input:
        raw_audio_policy = args.audio_policy_input.read_bytes()
    else:
        if adb_bin is None:
            try:
                adb_bin = find_adb()
            except RuntimeError:
                adb_bin = None
        if adb_bin is not None:
            raw_audio_policy = try_pull_audio_policy_xml(adb_bin, args.serial)

    patched_bt = patch_bluetooth_so(raw_bt)
    patched_qti = patch_qti_bt_hal_so(raw_qti) if raw_qti is not None else None
    if patched_qti is None:
        print(
            "Warning: android.hardware.bluetooth@1.0-impl-qti.so was not provided via --qti-input "
            "or root ADB; customize.sh will patch it on-device during Magisk install."
        )
    patched_audio_policy = patch_audio_policy_xml(raw_audio_policy) if raw_audio_policy is not None else None
    if patched_audio_policy is None:
        print(
            "Note: /vendor/etc/audio/audio_policy_configuration.xml was not provided via --audio-policy-input "
            "or ADB; customize.sh will patch it on-device during Magisk install."
        )
    build_zip(patched_bt, patched_qti, patched_audio_policy, args.output)


if __name__ == "__main__":
    main()
