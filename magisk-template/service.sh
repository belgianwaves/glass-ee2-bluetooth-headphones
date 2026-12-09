#!/system/bin/sh
setprop persist.service.bt.a2dp.sink true
setprop persist.service.bt.avrcp.controller true
setprop persist.service.bt.hfp.client true
# Keep UART Software In-Band Sleep (SIBS) ENABLED so IbsHandler votes 898000.qcom,qup_uart
# clock OFF after 1s idle and lets Snapdragon XR1 enter PM_SUSPEND_MEM deep suspend (~1.6%/hr).
# Our patched android.hardware.bluetooth@1.0-impl-qti.so clears only WCN3990 NVM Tag 0x1B bit 0
# (38.4 MHz CXO shutdown) while keeping Tag 0x11 bit 7 (UART SIBS) active, preventing WakeRetransTimeout lockups.
setprop persist.service.bdroid.sibs true
setprop persist.sys.usb.config diag,adb
setprop persist.adb.tcp.port 5555

while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 1
done

# Ensure Wireless ADB is listening on TCP port 5555 (0x15B3) without dropping active sessions.
if ! grep -qi ':15B3 .*0000 0A ' /proc/net/tcp /proc/net/tcp6 2>/dev/null; then
  setprop service.adb.tcp.port 5555
  stop adbd
  sleep 1
  start adbd
fi

# Only invoke `pm enable` / `pm disable` when a component is not yet in the target state,
# and stop Bluetooth cleanly BEFORE mutating PackageManager state so com.android.bluetooth
# is never SIGKILLed mid-connection (which could expose a transient half-started SDP table).
PKG_DUMP="$(dumpsys package com.android.bluetooth 2>/dev/null)"
DISABLED_DUMP="$(printf '%s\n' "$PKG_DUMP" | sed -n '/disabledComponents:/,/enabledComponents:/p')"
ENABLED_DUMP="$(printf '%s\n' "$PKG_DUMP" | sed -n '/enabledComponents:/,/^[[:space:]]*[a-zA-Z]*:/p')"
NEED_PM_APPLY=0

for comp in \
  com.android.bluetooth.a2dpsink.A2dpSinkService \
  com.android.bluetooth.a2dpsink.mbs.A2dpMediaBrowserService \
  com.android.bluetooth.avrcpcontroller.AvrcpControllerService \
  com.android.bluetooth.hfpclient.HeadsetClientService; do
  if ! printf '%s\n' "$ENABLED_DUMP" | grep -q " $comp$"; then
    NEED_PM_APPLY=1
  fi
done

for comp in \
  com.android.bluetooth.hfpclient.connserv.HfpClientConnectionService \
  com.android.bluetooth.a2dp.A2dpService \
  com.android.bluetooth.hfp.HeadsetService \
  com.android.bluetooth.pan.PanService \
  com.android.bluetooth.pbap.BluetoothPbapService \
  com.android.bluetooth.opp.BluetoothOppService \
  com.android.bluetooth.opp.BluetoothOppReceiver \
  com.android.bluetooth.hid.HidService \
  com.android.bluetooth.hdp.HealthService; do
  if ! printf '%s\n' "$DISABLED_DUMP" | grep -q " $comp$"; then
    NEED_PM_APPLY=1
  fi
done

if pm list packages -e 2>/dev/null | grep -Eqx 'package:(org\.codeaurora\.bluetooth|com\.google\.android\.glass\.companionservice)'; then
  NEED_PM_APPLY=1
fi

BT_WAS_STOPPED=0
if [ "$NEED_PM_APPLY" = "1" ]; then
  service call bluetooth_manager 8 >/dev/null 2>&1 || true
  sleep 2
  BT_WAS_STOPPED=1

  pm disable org.codeaurora.bluetooth >/dev/null 2>&1 || true
  pm disable com.google.android.glass.companionservice >/dev/null 2>&1 || true
  pm enable com.android.bluetooth/.a2dpsink.A2dpSinkService >/dev/null 2>&1 || true
  pm enable com.android.bluetooth/.a2dpsink.mbs.A2dpMediaBrowserService >/dev/null 2>&1 || true
  pm enable com.android.bluetooth/.avrcpcontroller.AvrcpControllerService >/dev/null 2>&1 || true
  pm enable com.android.bluetooth/.hfpclient.HeadsetClientService >/dev/null 2>&1 || true
  pm disable com.android.bluetooth/.hfpclient.connserv.HfpClientConnectionService >/dev/null 2>&1 || true
  pm disable com.android.bluetooth/.a2dp.A2dpService >/dev/null 2>&1 || true
  pm disable com.android.bluetooth/.hfp.HeadsetService >/dev/null 2>&1 || true
  pm disable com.android.bluetooth/.pan.PanService >/dev/null 2>&1 || true
  pm disable com.android.bluetooth/.pbap.BluetoothPbapService >/dev/null 2>&1 || true
  pm disable com.android.bluetooth/.opp.BluetoothOppService >/dev/null 2>&1 || true
  pm disable com.android.bluetooth/.opp.BluetoothOppReceiver >/dev/null 2>&1 || true
  pm disable com.android.bluetooth/.hid.HidService >/dev/null 2>&1 || true
  pm disable com.android.bluetooth/.hdp.HealthService >/dev/null 2>&1 || true
fi

# Allow GlassMate and GlassHeadphoneBridge to persist A2DP Sink & HFP Client PRIORITY_ON (100)
# in Settings.Global (setPriority writes Settings.Global without clearCallingIdentity).
pm grant com.bw.glassmate.app android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1 || true
pm grant com.bw.glass.headphonebridge android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1 || true

# Ensure discoverability timeout is sane and normalize any poisoned (0=OFF) or
# auto-hijacking (1000=AUTO_CONNECT) per-device A2DP Sink and HFP Client priorities to 100 (PRIORITY_ON).
settings put global bluetooth_discoverability_timeout 120 >/dev/null 2>&1 || true
for entry in $(settings list global 2>/dev/null | grep -E '^bluetooth_(a2dp_src|headset)_priority_'); do
  key="${entry%%=*}"
  val="${entry#*=}"
  if [ "$val" = "0" ] || [ "$val" = "1000" ] || [ "$val" = "-1" ]; then
    settings put global "$key" 100 >/dev/null 2>&1 || true
  fi
done

if [ "$BT_WAS_STOPPED" = "1" ]; then
  service call bluetooth_manager 6 >/dev/null 2>&1 || true
elif ! dumpsys bluetooth_manager 2>/dev/null | grep -q "A2dpSinkService" || ! dumpsys bluetooth_manager 2>/dev/null | grep -q "HeadsetClientService"; then
  service call bluetooth_manager 8 >/dev/null 2>&1 || true
  sleep 2
  service call bluetooth_manager 6 >/dev/null 2>&1 || true
fi
