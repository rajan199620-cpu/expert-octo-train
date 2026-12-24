#!/bin/bash
# Emulator only. Needs the blocker and fake Opera installed and the service on. Usage: ADB=... test/stress.sh rapid|monkey|kill
ADB=${ADB:-adb}; P=in.noshorts.opera; O=com.opera.browser
[ "$($ADB shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ] || { echo "not an emulator"; exit 2; }
sh() { $ADB shell "$@" | tr -d '\r'; }
mem() { sh dumpsys meminfo $P | awk '/TOTAL/{print $2; exit}'; }
mark=STRESS-$RANDOM$RANDOM; sh log -t FakeOpera $mark
logs() { $ADB logcat -d -s NoShorts:V FakeOpera:I AndroidRuntime:E | tr -d '\r' | sed "1,/$mark/d"; }
pid=$(sh pidof $P); m=$(mem)
case $1 in
rapid) # 30 Shorts links as fast as the phone can open them, from alternating address bar styles
  for i in $(seq 30); do b=$([ $((i % 2)) = 0 ] && echo full || echo domain)
    echo "am start -a android.intent.action.VIEW -d 'https://m.youtube.com/shorts/r$i' --es bar $b $O"; done >/tmp/rapid.txt
  $ADB shell <<<"$(cat /tmp/rapid.txt; echo exit)" >/dev/null; sleep 25 ;;
monkey) # random taps, swipes and keys in the fake Opera and in the blocker's own screen
  sh "am start -W -a android.intent.action.VIEW -d https://m.youtube.com/ --es bar domain $O" >/dev/null
  sh "monkey -p $O -p $P --pct-syskeys 0 --pct-appswitch 10 --throttle 20 --ignore-security-exceptions -s 7 ${2:-1500}" | tail -2; sleep 5 ;;
kill) # Android must restart the service, and it must still block
  sh "kill -9 $pid"; for i in $(seq 40); do n=$(sh pidof $P); [ -n "$n" ] && break; sleep 1; done
  echo "restarted after ~${i}s: $pid -> $n"; pid=$n; sleep 5
  sh "am force-stop $O; am start -W -a android.intent.action.VIEW -d https://m.youtube.com/shorts/k --es bar full $O" >/dev/null; sleep 12 ;;
esac
l=$(logs); now=$(sh pidof $P)
echo "$1: blocks=$(grep -c 'block why' <<<"$l") crashes=$(grep -c FATAL <<<"$l") scan_errors=$(grep -c 'scan failed' <<<"$l") same_process=$([ "$pid" = "$now" ] && echo yes || echo NO) memKB=$m->$(mem)"
echo "last page: $(grep -o ' at .*' <<<"$l" | tail -1)"; grep -A6 FATAL <<<"$l" | head -20
