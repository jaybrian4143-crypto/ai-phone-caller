#!/bin/bash
# Lets a made-up line inside the phone ring in the preview app, and shows what the app made of it. There is
# no real call, no sound and no cost. Build :app:assembleDebug first. A stand-in takes the place of the AI. Expected, the last
# case first: all: AI after about 1 s; user: TAKEN and turn=false; answer: AI just above 5 s, and only that call is ended;
# a call of another app is only answered when that is on (two lines "another app", for other_on and other_turns, name and number true; AI with number=false), and a
# video call of it never (first two lines: MISSED, step=2 with turn=true answered=false, because it only became one after the
# decision, and MISSED, step=3);
# placed: every line true (which of the calls that the user places are for the AI);
# late and listed: step=5 (left alone); short: step=0 (too early); long: step=2, answerAt just above 5000, not answered
. "$(dirname "$0")/phone.sh"
try() { phone shell am broadcast -f 32 -n $P/dev.aiphonecaller.RingTest --es case "$1" >/dev/null; sleep "$2"; }
install_preview "$(dirname "$0")/app/build/outputs/apk/debug/app-debug.apk"
trap 'phone uninstall $P; echo "calls left (0 expected): $(calls)"' EXIT # also takes the permission away
start=$(phone shell date +%s.000 | tr -d '\r')
try long 9; echo "seen without permission (0 expected): $(phone logcat -d -T "$start" -s AiRing | grep -c rang)"
phone shell cmd appops set $P MANAGE_ONGOING_CALLS allow
try off 3; try expired 3; try long 9; try short 4; try listed 3; try late 4; try answer 9; try user 6; try all 5; try other_off 6; try other_on 5; try other_video 6; try other_turns 6; try placed 14; try report 1
phone exec-out run-as $P cat files/rings.txt; echo
apk=$(phone shell pm path $P | tr -d '\r' | sed 's/^package://')
try helper 1 # rings for 18 s, long enough for everything that the helper has to show
phone shell "CLASSPATH=$apk app_process -Djava.library.path=$(dirname "$apk")/lib/arm64:$apk!/lib/arm64-v8a /system/bin dev.aiphonecaller.helper.HelperTest" | tr -d '\r'
sleep 6
phone logcat -d -T "$start" -s AndroidRuntime:E | tr -d '\r' | tail -8
