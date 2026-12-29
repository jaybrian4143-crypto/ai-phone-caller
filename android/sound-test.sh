#!/bin/bash
# Shows that the helper can hold the call of another app, without such an app: the preview has a line that rings and is answered
# after six seconds, and plays and records like a messenger. The real CallHelper, run with the shell identity, claims the call and
# talks. Then it ends the call by force, because nobody tells the preview to; the second time the user takes the call over
# instead, the third time the app plays the call aloud, which has to end it (the app says that it really did), and the last time the user has
# placed the call and the app plays and records already when the helper takes it over (25 only from then on, before the answer). The preview is in front for some seconds, with quiet tones. Build :app:assembleDebug first. Expected: every line of the
# helper true, the tone of the app about 800 of 800 (a single frame may have less: a gap about 0.5 s after the helper has joined, cause unknown). The app plays on 25 and records from 25, with a tone of 6000 while the
# helper talks; after the user has taken over there is no tone of the helper, and neither is 25 any more.
. "$(dirname "$0")/phone.sh"
no_calls || exit 1
install_preview "$(dirname "$0")/app/build/outputs/apk/debug/app-debug.apk"
trap 'phone uninstall $P | tr -d "\r"; echo "calls left (0 expected): $(calls)"' EXIT
phone shell pm grant $P android.permission.RECORD_AUDIO
apk=$(phone shell pm path $P | tr -d '\r' | sed 's/^package://')
sound() { phone shell run-as $P rm -f files/sound.txt files/aloud.txt; phone shell am start -W -f 0x10000000 -n $P/dev.aiphonecaller.SoundTest --ez call true >/dev/null; }
result() { for i in $(seq 1 14); do phone shell run-as $P ls files 2>/dev/null | grep -q sound.txt && break; sleep 1; done; phone exec-out run-as $P cat files/sound.txt; echo; }
[ $# = 0 ] && set -- "" takes_over aloud placed # or only the cases that are named
for how in "$@"; do
    echo "== ${how:-ends}"
    case=app; [ "$how" = placed ] && case=app_placed
    phone shell am broadcast -f 32 -n $P/dev.aiphonecaller.RingTest --es case $case >/dev/null; sleep 1
    [ "$how" = placed ] && { sound; sleep 1; }
    phone shell "CLASSPATH=$apk app_process -Djava.library.path=$(dirname "$apk")/lib/arm64:$apk!/lib/arm64-v8a /system/bin dev.aiphonecaller.helper.HelperTest $P $how" > "$(dirname "$0")/build/sound.txt" 2>&1 &
    [ "$how" = placed ] || { sleep 2; sound; }; [ "$how" = aloud ] || result; wait
    if [ "$how" = aloud ]; then phone exec-out run-as $P cat files/aloud.txt 2>/dev/null | grep "really came out" || echo "app: FAILED, the call was not played aloud: false"; fi
    tr -d '\r' < "$(dirname "$0")/build/sound.txt"
    for i in $(seq 1 20); do [ "$(calls)" = 0 ] && break; sleep 1; done
done
