# For everything on this PC that talks to the phone: source it, then use `phone` like adb. It goes over wireless debugging
# (decided by the user), so the cable can stay out; `phone` finds the phone again when its port has changed. Which phone it
# is stands in android/.phone (not versioned): its serial number and the name that it announces in the network.
export ADB_LIBUSB=0 MSYS_NO_PATHCONV=1
ADB=${ADB:-/d/Android/Sdk/platform-tools/adb.exe}; MODEL=SM-S9080; P=dev.aiphonecaller.preview
KNOWN=${KNOWN:-$(dirname "${BASH_SOURCE[0]}")/.phone}

# Whether this device is the phone. Until it is known: the right model with the app on it.
is_phone() {
    local id
    id=$("$ADB" -s "$1" shell getprop ro.boot.serialno 2>/dev/null < /dev/null | tr -d '\r')
    [ -n "$id" ] || return 1
    if [ -s "$KNOWN" ]; then [ "$id" = "$(sed -n 1p "$KNOWN")" ]; return; fi
    [ "$("$ADB" -s "$1" shell getprop ro.product.model 2>/dev/null < /dev/null | tr -d '\r')" = $MODEL ] &&
        "$ADB" -s "$1" shell pm path dev.aiphonecaller 2>/dev/null < /dev/null | grep -q package:
}

find_phone() {
    local try one found address name
    for try in 1 2 3 4; do
        found=()
        for one in $("$ADB" devices | tr -d '\r' | awk '$2 == "device" && $1 ~ /:|_adb-tls-connect/ {print $1}'); do
            is_phone "$one" && found+=("$one")
        done
        # The same phone can be connected twice, by its address and by its name; two unknown ones are too many.
        if [ ${#found[@]} -gt 1 ] && [ ! -s "$KNOWN" ]; then echo "more than one phone could be meant" >&2; return 1; fi
        if [ ${#found[@]} -gt 0 ]; then SERIAL=${found[0]}; remember; return; fi
        name=$(sed -n 2p "$KNOWN" 2>/dev/null)
        for address in $("$ADB" mdns services | tr -d '\r' | grep _adb-tls-connect | grep -F "$name" | grep -oE '[0-9.]+:[0-9]+$'); do
            "$ADB" connect "$address" >/dev/null 2>&1
        done
        sleep 1
    done
    echo "the phone is not reachable over wireless debugging" >&2
    return 1
}

remember() {
    [ -s "$KNOWN" ] && return
    { phone shell getprop ro.boot.serialno | tr -d '\r'; "$ADB" mdns services | tr -d '\r' | grep -F "$SERIAL" | awk '{print $1; exit}'; } > "$KNOWN"
}

phone() { "$ADB" -s "$SERIAL" "$@"; }

# The number of calls, or "unknown" unless the phone gives a whole list of a form that is known.
calls() {
    local dump list count
    dump=$(phone shell dumpsys telecom 2>/dev/null) || { echo unknown; return; }
    list=$(tr -d '\r' <<< "$dump" | sed -n '/^ *mCalls:/,/^ *mCallAudioManager:/p')
    count=$(grep -c 'Call id=' <<< "$list")
    if [ "$count" = 0 ]; then # certain only when there is nothing at all between the two headings
        [ "$(tr -s ' \n' ' ' <<< "$list")" = " mCalls: mCallAudioManager: " ] || count=unknown
    fi
    echo "$count"
}

# Ends the script unless it is certain that there is no call.
no_calls() {
    local calls; calls=$(calls)
    [ "$calls" = 0 ] || { echo "calls: $calls, stopped"; exit 1; }
}

# put APK [-r]: ends the script unless it is on the phone afterwards.
put() {
    local answer; answer=$(phone install $2 "$(cygpath -w "$1")" 2>&1) && grep -q '^Success' <<< "$answer" || { echo "not installed, stopped"; exit 1; }
}

install_preview() {
    no_calls
    phone uninstall $P >/dev/null 2>&1 # what an earlier run may have left, with its results
    put "$1"
}

find_phone || exit 1
