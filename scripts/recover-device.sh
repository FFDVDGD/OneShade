#!/usr/bin/env bash
set -euo pipefail

serial="${1:?Usage: $0 <adb-serial> [expected-model]}"
expected_model="${2:-}"
model="$(adb -s "$serial" shell getprop ro.product.model | tr -d '\r')"
if [[ -n "$expected_model" && "$model" != "$expected_model" ]]; then
    printf 'Refusing to modify unexpected device: %s (%s, expected %s)\n' "$serial" "$model" "$expected_model" >&2
    exit 1
fi

printf 'Removing OneShade from %s (%s)...\n' "$serial" "$model"
# Removing this APK leaves LuckyTool, LSPosed, and all other modules intact.
adb -s "$serial" uninstall io.github.ffdvdgd.oneshade
adb -s "$serial" shell 'su -c "kill $(pidof com.android.systemui)"'
printf 'OneShade module removed. SystemUI will restart without its hooks.\n'
