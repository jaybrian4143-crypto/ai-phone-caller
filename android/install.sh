#!/bin/bash
# Puts the release build on the phone, over the one that is there, unless there is a call. Build :app:assembleRelease first.
cd "$(dirname "$0")" || exit 1
. ./phone.sh
no_calls
put app/build/outputs/apk/release/app-release.apk -r
wanted=$(sed -n "s/^ *versionName '\(.*\)'.*/\1/p" app/build.gradle)
there=$(phone shell dumpsys package dev.aiphonecaller | tr -d '\r' | sed -n 's/^ *versionName=//p' | head -1)
echo "on the phone: $there"
echo "Shizuku is running (1 expected): $(phone shell 'ps -A -o ARGS' | tr -d '\r' | grep -c '^shizuku_server')"
[ "$there" = "$wanted" ] || { echo "expected $wanted"; exit 1; }
