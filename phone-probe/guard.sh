#!/system/bin/sh
# Runs on the phone, detached from adb: hangs up after a time limit even when the PC has lost the
# connection. Start it before dialing, and stop it once the test call is known to be over, so that
# it can never end a later call.
#
# usage: guard.sh <seconds> <log file>
limit=$1
log=$2

in_call() { dumpsys telephony.registry | grep -q "mCallState=2"; }
note() { echo "$(date +%H:%M:%S) $1" >> "$log"; }

: > "$log"
note "armed for $limit s"
sleep "$limit"
if ! in_call; then
    note "time is up, no call to end"
    exit 0
fi
attempt=1
while in_call && [ $attempt -le 5 ]; do
    note "hanging up, attempt $attempt"
    input keyevent KEYCODE_ENDCALL
    sleep 2
    attempt=$((attempt + 1))
done
if in_call; then note "STILL IN A CALL"; else note "line is clear"; fi
