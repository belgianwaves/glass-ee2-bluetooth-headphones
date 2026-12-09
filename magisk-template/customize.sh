set_perm_recursive "$MODPATH/system/vendor/overlay" 0 2000 0755 0644 u:object_r:vendor_overlay_file:s0

QTI_SRC="/sbin/.magisk/mirror/vendor/lib64/hw/android.hardware.bluetooth@1.0-impl-qti.so"
if [ ! -f "$QTI_SRC" ]; then
  QTI_SRC="/vendor/lib64/hw/android.hardware.bluetooth@1.0-impl-qti.so"
fi
QTI_DST="$MODPATH/system/vendor/lib64/hw/android.hardware.bluetooth@1.0-impl-qti.so"

if [ ! -f "$QTI_DST" ] && [ -f "$QTI_SRC" ]; then
  SRC_SHA="$(sha256sum "$QTI_SRC" 2>/dev/null | awk '{print $1}')"
  if [ "$SRC_SHA" = "d2add86ae5ec8ea33f0e28b5f0206c62704a1c5ea076be192995482dc04a4bb2" ]; then
    mkdir -p "$MODPATH/system/vendor/lib64/hw"
    cp "$QTI_SRC" "$QTI_DST"
    printf '\x0a' | dd of="$QTI_DST" bs=1 seek=92988 count=1 conv=notrunc 2>/dev/null
  fi
fi

if [ -d "$MODPATH/system/vendor/lib64" ]; then
  set_perm_recursive "$MODPATH/system/vendor/lib64" 0 0 0755 0644 u:object_r:vendor_file:s0
  set_perm "$MODPATH/system/vendor/lib64/hw" 0 2000 0755 u:object_r:vendor_hal_file:s0
  if [ -f "$QTI_SRC" ] && [ -f "$QTI_DST" ]; then
    chcon --reference="$QTI_SRC" "$QTI_DST" 2>/dev/null || true
  fi
fi

# Remove non-existent `<item>Earpiece</item>` from Qualcomm SDM710's primary audio policy
# (`/vendor/etc/audio/audio_policy_configuration.xml`) so STREAM_VOICE_CALL and
# STREAM_BLUETOOTH_SCO route to Glass EE2's temple Speaker instead of dead Earpiece pins.
AP_SRC="/sbin/.magisk/mirror/vendor/etc/audio/audio_policy_configuration.xml"
if [ ! -f "$AP_SRC" ]; then
  AP_SRC="/vendor/etc/audio/audio_policy_configuration.xml"
fi
AP_DST="$MODPATH/system/vendor/etc/audio/audio_policy_configuration.xml"

if [ ! -f "$AP_DST" ] && [ -f "$AP_SRC" ]; then
  mkdir -p "$MODPATH/system/vendor/etc/audio"
  sed '/<item>Earpiece<\/item>/d' "$AP_SRC" > "$AP_DST"
fi

if [ -d "$MODPATH/system/vendor/etc" ]; then
  set_perm_recursive "$MODPATH/system/vendor/etc" 0 0 0755 0644 u:object_r:vendor_configs_file:s0
  if [ -f "$AP_SRC" ] && [ -f "$AP_DST" ]; then
    chcon --reference="$AP_SRC" "$AP_DST" 2>/dev/null || true
  fi
fi

set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
