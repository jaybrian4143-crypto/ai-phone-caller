#!/bin/bash
# Builds the library that makes the phone reachable: build.sh [check|vet|try|lib]. Tailscale leaves certificates out on Android
# (tailscale/tailscale issue 21719), so two build lines are changed in a copy; everything else stays as it is.
set -e
cd "$(dirname "$0")"; here=$(cygpath -m "$PWD"); . ./env.sh; mkdir -p build
(cd go && go mod download tailscale.com) # otherwise a fresh cache has no folder to copy
version=$(cd go && go list -m -f '{{.Version}}' tailscale.com); origin=$(cygpath -u "$(cd go && go list -m -f '{{.Dir}}' tailscale.com)")
[ -d "$origin" ] || { echo "the source of Tailscale is missing"; exit 1; }
copy=build/tailscale-$version
if [ ! -d "$copy" ]; then
  [ ! -e "$copy.part" ] || { echo "$copy.part is left over from a failed run; delete it first"; exit 1; }
  cp -r "$origin" "$copy.part"; chmod -R u+w "$copy.part"
  sed -i 's/^\/\/go:build !ios && !android && !js && !ts_omit_acme$/\/\/go:build !ios \&\& !js \&\& !ts_omit_acme/' "$copy.part/ipn/localapi/cert.go"
  sed -i 's/^\/\/go:build ios || android || js$/\/\/go:build ios || js/' "$copy.part/ipn/localapi/disabled_stubs.go"
  changed=$(diff -r "$origin" "$copy.part" | grep -c '^[<>]') || true
  [ "$changed" = 4 ] || { echo "$changed lines differ from Tailscale instead of 4 (two old, two new)"; exit 1; }
  mv "$copy.part" "$copy"
fi
mkdir -p build/go && cp -r go/. build/go/ # go/ itself names the original, so that its version can be checked
(cd build/go && go mod edit -replace "tailscale.com=$here/$copy")
# Not needed here; what is not linked cannot be attacked.
tags=$(printf "ts_omit_%s," logtail netlog ssh webclient drive taildrop aws kube tap capture systray clientupdate wakeonlan oauthkey identityfederation portmapper relayserver remoteconfig posture doctor captiveportal appconnectors syspolicy desktop webbrowser colorable completion qrcodes); tags=${tags%,}
export GOOS=android GOARCH=arm64 CGO_ENABLED=1 CC="$(cygpath -w "$NDK_BIN")\\clang.exe --target=aarch64-linux-android35"
cd build/go
case "$1" in
  check) # First as published, because a local copy has no version to look up; then with the changed lines.
    export CGO_ENABLED=0
    (cd ../../go && /d/Go/path/bin/govulncheck.exe -tags "$tags" ./tunnel)
    /d/Go/path/bin/govulncheck.exe -tags "$tags" ./tunnel ;;
  try) go build -tags "$tags" -ldflags "-s -w" -o "$here/build/try" ./try ;;
  vet) go vet -tags "$tags" ./... ;;
  *) go build -tags "$tags" -buildmode=c-shared -ldflags "-s -w -extldflags=-Wl,-z,max-page-size=16384" \
       -o "$here/build/jniLibs/arm64-v8a/libtunnel.so" ./jni && ls -l "$here/build/jniLibs/arm64-v8a" ;;
esac
