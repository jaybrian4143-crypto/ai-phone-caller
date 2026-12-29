#!/bin/bash
# Tries the preview build on the phone, in the background and without a call, and removes it again. Prints the checks of the
# storage, the recording, the sign-in and the tunnel (as far as the login page of Tailscale); every line should say true.
# Pictures of the screens end up in android/build/shots. Build first: build.cmd :app:assembleDebug
cd "$(dirname "$0")" || exit 1
. ./phone.sh
mkdir -p build/shots
install_preview app/build/outputs/apk/debug/app-debug.apk
trap 'phone uninstall $P | tr -d "\r"' EXIT
show() {
    local text; text=$(phone exec-out run-as $P cat "files/$1" 2>/dev/null)
    echo "$text"; [ -n "$text" ] && ! grep -qE 'false' <<< "$text" && ! grep -qv 'true' <<< "$text" || { echo "$1: missing or not as expected"; result=1; }
}
result=0
rm -f build/shots/*.png # one of before must not pass for a new one
phone shell am broadcast -f 32 -n $P/dev.aiphonecaller.PreviewReceiver | grep -q 'data="done"' || { echo "the pictures are not complete"; result=1; }
show check.txt
for f in $(phone shell run-as $P ls files | tr -d '\r' | grep png); do phone exec-out run-as $P cat "files/$f" > "build/shots/$f"; done
wait_for() { for i in $(seq 1 "$2"); do phone shell run-as $P ls files 2>/dev/null | grep -q "$1" && break; sleep 1; done; show "$1"; }
# The tunnel needs a service in the foreground and the network, which Android gives an app in the background only like this.
phone shell cmd deviceidle tempwhitelist -d 120000 $P >/dev/null
phone shell am broadcast -f 32 -n $P/dev.aiphonecaller.PreviewReceiver --ez link true >/dev/null
wait_for link.txt 25
# The app crashes twice while the link goes on. Android then gives up on the binding between them, so the link has to look for the app itself.
phone shell am broadcast -f 32 -n $P/dev.aiphonecaller.PreviewReceiver --es alone begin >/dev/null
wait_for begin.txt 35
pid() { phone shell pidof "$1" | tr -d '\r'; }
link=$(pid $P:link)
for i in 1 2; do
    app=$(pid $P); now=
    [ -n "$app" ] && phone shell am crash "$app" >/dev/null 2>&1 # says nothing about success: it fails for the Secure Folder and works here
    for j in $(seq 1 20); do sleep 1; now=$(pid $P); [ -n "$now" ] && [ "$now" != "$app" ] && break; done
    if [ -n "$app" ] && [ -n "$now" ] && [ "$now" != "$app" ]; then echo "crash $i, the app is back true"; else echo "crash $i, the app is back false"; result=1; break; fi
done
phone shell am broadcast -f 32 -n $P/dev.aiphonecaller.PreviewReceiver --es alone report >/dev/null
wait_for alone.txt 15
[ -n "$link" ] && [ "$link" = "$(pid $P:link)" ] || { echo "the link has not gone on"; result=1; }
phone logcat -d -T 200 -v brief 2>/dev/null | tr -d '\r' | grep -E "AiCallLink|AiCallAssistants|FATAL|$P.*(died|crash)" | tail -12
exit $result
