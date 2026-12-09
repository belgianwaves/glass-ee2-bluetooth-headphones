#!/system/bin/sh
setprop persist.service.bt.a2dp.sink true
setprop persist.service.bt.avrcp.controller true
setprop persist.service.bt.hfp.client true
# Keep UART Software In-Band Sleep (SIBS) ENABLED so IbsHandler votes 898000.qcom,qup_uart
# clock OFF after 1s idle and lets Snapdragon XR1 enter PM_SUSPEND_MEM deep suspend (~2%/hr).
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

pm enable com.android.bluetooth/.a2dpsink.A2dpSinkService >/dev/null 2>&1
pm enable com.android.bluetooth/.a2dpsink.mbs.A2dpMediaBrowserService >/dev/null 2>&1
pm enable com.android.bluetooth/.avrcpcontroller.AvrcpControllerService >/dev/null 2>&1
pm enable com.android.bluetooth/.hfpclient.HeadsetClientService >/dev/null 2>&1
pm disable com.android.bluetooth/.hfpclient.connserv.HfpClientConnectionService >/dev/null 2>&1
pm disable com.android.bluetooth/.a2dp.A2dpService >/dev/null 2>&1
pm disable com.android.bluetooth/.hfp.HeadsetService >/dev/null 2>&1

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

if ! dumpsys bluetooth_manager 2>/dev/null | grep -q "A2dpSinkService" || ! dumpsys bluetooth_manager 2>/dev/null | grep -q "HeadsetClientService"; then
  # Restart Bluetooth cleanly via root service call (8=disable, 6=enable)
  service call bluetooth_manager 8 >/dev/null 2>&1
  sleep 2
  service call bluetooth_manager 6 >/dev/null 2>&1
fi
