#!/bin/sh
ADB=$(command -v adb || echo "${ANDROID_HOME:-$ANDROID_SDK_ROOT}/platform-tools/adb")
echo "Waiting for emulator network connectivity to api.xendit.co..."
i=1
while [ "$i" -le 30 ]; do
  if "$ADB" shell "dumpsys connectivity" | grep -q "CONNECTED/CONNECTED"; then
    if "$ADB" shell "command -v nc >/dev/null 2>&1"; then
      if "$ADB" shell "echo | nc -w 3 api.xendit.co 443 >/dev/null 2>&1"; then
        echo "Emulator reached api.xendit.co:443 on attempt $i."
        exit 0
      fi
    else
      echo "nc not available on emulator; active network is connected on attempt $i."
      exit 0
    fi
  fi
  sleep 2
  i=$((i + 1))
done
echo "WARNING: Timed out waiting for emulator connectivity to api.xendit.co:443"
"$ADB" shell "dumpsys connectivity" | head -n 40 || true
exit 0
