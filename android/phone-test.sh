#!/bin/bash
# Tries phone.sh against a made-up adb; every line should say ok.
D=$(mktemp -d); here=$(cd "$(dirname "$0")" && pwd); export KNOWN=$D/known ADB=$D/adb
cat > "$ADB" <<'EOF'
#!/bin/bash
echo "$*" >> "$(dirname "$0")/log"
[ "$1" = devices ] && { cat "$(dirname "$0")/devices"; exit; }
[ "$1" = mdns ] && { cat "$(dirname "$0")/mdns" 2>/dev/null; exit; }
[ "$1" = connect ] && exit
s=$2; shift 2
case "$*" in
  *serialno*) [ "$s" = 1.1.1.1:5 ] && echo OTHER || echo MINE ;;
  *model*) [ "$s" = 1.1.1.1:5 ] && echo Pixel || echo SM-S9080 ;;
  *"pm path"*) echo package:x ;;
  *"dumpsys telecom"*) cat "$(dirname "$0")/dump"; exit $(cat "$(dirname "$0")/code") ;;
  install*) cat "$(dirname "$0")/install"; exit $(cat "$(dirname "$0")/code") ;;
esac
EOF
chmod +x "$ADB"; echo 0 > $D/code
printf 'List\n1.1.1.1:5\tdevice\n2.2.2.2:6\tdevice\n' > $D/devices; printf 'adb-MINE-x\t_adb-tls-connect._tcp\t2.2.2.2:6\nadb-OTHER-y\t_adb-tls-connect._tcp\t1.1.1.1:5\n' > $D/mdns
check() { [ "$2" = "$3" ] && echo "ok   $1" || echo "FAIL $1: $2"; }
. "$here/phone.sh"
check "the right one of two" "$SERIAL" 2.2.2.2:6
check "remembered" "$(tr '\n' ' ' < $KNOWN)" "MINE adb-MINE-x "
check "nobody is disconnected" "$(grep -c disconnect $D/log)" 0
printf 'List\n1.1.1.1:5\tdevice\n' > $D/devices; : > $D/log
check "only the known one is connected" "$(find_phone 2>&1; grep '^connect' $D/log | sort -u)" "the phone is not reachable over wireless debugging
connect 2.2.2.2:6"
printf 'x\n  mCalls: \n  mCallAudioManager:\ny\n' > $D/dump; check "no call" "$(calls)" 0
printf 'x\n  mCalls: \n  [Call id=TC@1, x]\n  mCallAudioManager:\ny\n' > $D/dump; check "a call" "$(calls)" 1
printf 'x\n  mCalls: \n  something new\n  mCallAudioManager:\ny\n' > $D/dump; check "an unknown entry" "$(calls)" unknown
printf 'x\n  mCalls: \n' > $D/dump; check "cut off" "$(calls)" unknown
: > $D/dump; check "empty" "$(calls)" unknown
printf 'x\n  mCalls: \n  mCallAudioManager:\ny\n' > $D/dump; echo 1 > $D/code; check "adb has failed" "$(calls)" unknown
echo "Failure [X]" > $D/install; check "installation has failed" "$(put /tmp/x -r; echo went on)" "not installed, stopped"
echo Success > $D/install; echo 0 > $D/code; check "installed" "$(put /tmp/x -r; echo went on)" "went on"
