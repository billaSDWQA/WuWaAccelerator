#!/system/bin/sh
MODDIR=${0%/*}
GPU=/sys/devices/platform/10e00000.sgpu/devfreq/10e00000.sgpu
STATE="$MODDIR/boost.active"
BASE="$MODDIR/base_min_freq"
if [ -f "$STATE" ] && [ -s "$BASE" ] && [ -w "$GPU/min_freq" ]; then
  ORIG=$(cat "$BASE")
  printf '%s' "$ORIG" > "$GPU/min_freq"
  if [ "$(cat "$GPU/min_freq")" = "$ORIG" ]; then
    rm -f "$STATE" "$BASE"
    echo "A55 GPU boost state cleared on boot; min_freq restored to $ORIG" > /dev/kmsg 2>/dev/null
  fi
fi
