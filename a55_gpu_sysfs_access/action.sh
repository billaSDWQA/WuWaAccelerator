#!/system/bin/sh
MODDIR=${0%/*}
GPU=/sys/devices/platform/10e00000.sgpu/devfreq/10e00000.sgpu
STATE="$MODDIR/boost.active"
BASE="$MODDIR/base_min_freq"
TARGET=1025000
if [ ! -w "$GPU/min_freq" ]; then echo "GPU min_freq unavailable"; exit 1; fi
MAX=$(cat "$GPU/max_freq")
if [ -f "$STATE" ]; then
  if [ ! -s "$BASE" ]; then echo "Missing saved frequency; refusing guessed restore"; exit 1; fi
  ORIG=$(cat "$BASE")
  printf '%s' "$ORIG" > "$GPU/min_freq" || { echo "Restore failed"; exit 1; }
  READBACK=$(cat "$GPU/min_freq")
  [ "$READBACK" = "$ORIG" ] || { echo "Restore verification failed: $READBACK"; exit 1; }
  rm -f "$STATE" "$BASE"
  echo "GPU boost OFF; restored min_freq=$READBACK kHz"
else
  grep -qw "$TARGET" "$GPU/available_frequencies" || { echo "Target frequency unsupported"; exit 1; }
  [ "$TARGET" -le "$MAX" ] || { echo "Target exceeds current max_freq"; exit 1; }
  ORIG=$(cat "$GPU/min_freq")
  printf '%s' "$ORIG" > "$BASE"
  printf '%s' "$TARGET" > "$GPU/min_freq" || { printf '%s' "$ORIG" > "$GPU/min_freq"; rm -f "$BASE"; echo "Boost write failed"; exit 1; }
  READBACK=$(cat "$GPU/min_freq")
  if [ "$READBACK" != "$TARGET" ]; then printf '%s' "$ORIG" > "$GPU/min_freq"; rm -f "$BASE"; echo "Boost verification failed: $READBACK"; exit 1; fi
  : > "$STATE"
  echo "GPU boost ON; min_freq=$READBACK kHz; max_freq=$MAX kHz; thermal controls unchanged"
fi
