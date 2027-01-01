#!/system/bin/sh
# PICO Panel Touch - boot glue.
#
# The payload runs inside com.picoxr.xrshell (Zygisk) and shares its state with
# the adb CLI through <xrshell data dir>/files/pt_state.bin. Nothing to start
# here; only make sure the CLIs are executable and the module dir exists.
MODDIR=${0%/*}

mkdir -p /data/adb/panel_touch
chmod 0700 /data/adb/panel_touch
[ -f "$MODDIR/bin/ptctl" ] && chmod 0755 "$MODDIR/bin/ptctl"
[ -f "$MODDIR/bin/pt" ] && chmod 0755 "$MODDIR/bin/pt"
[ -f "$MODDIR/system/lib64/libpanelhook.so" ] && chmod 0644 "$MODDIR/system/lib64/libpanelhook.so"

log -t PTPanel "module ready ($MODDIR)"
