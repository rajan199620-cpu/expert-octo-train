#!/bin/bash
# End-to-end test against the fake Opera. Only for an EMULATOR: it needs blocker + fake installed and the service on.
# Usage: ADB=/path/adb WAIT=seconds LOGS=dir test/e2e.sh [case-name ...]     (no names = all cases)
ADB=${ADB:-adb}; WAIT=${WAIT:-10}; fail=0; only=" $* "
[ "$($ADB shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ] || { echo "not an emulator"; exit 2; }
run() { # name  expected(block|pass|back = one press, lands on the previous page)  url  extras...
  local name=$1 want=$2 url=$3; shift 3
  [ "$only" = "  " ] || [[ $only == *" $name "* ]] || return
  # Close the old page first and let the blocker forget it (it remembers for 9 s), then mark where this case starts in the log.
  $ADB shell "am force-stop com.opera.browser; sleep 10"
  local mark="CASE-$name-$RANDOM$RANDOM"; $ADB shell log -t FakeOpera $mark
  $ADB shell "am start -W -a android.intent.action.VIEW -d '$url' $* com.opera.browser" >/dev/null
  local got=pass log='' at i
  logs() { log=$($ADB logcat -d -s NoShorts:I FakeOpera:I AndroidRuntime:E | tr -d '\r' | sed "1,/$mark/d"); }
  for ((i = 0; i < 40; i++)); do logs; grep -q ' at ' <<<"$log" && break; sleep 1; done
  if [ $name = typing-address ]; then # real key presses, once the keyboard is up
    for ((i = 0; i < 30; i++)); do $ADB shell dumpsys input_method | grep -q mInputShown=true && break; sleep 1; done
    $ADB shell "input keyevent 67 67; input text youtube.com/shorts/"
    $ADB shell "uiautomator dump /sdcard/u.xml >/dev/null; grep -o 'text=\"youtube.com/shorts/\"' /sdcard/u.xml" || echo "  (typed text not confirmed)"
  fi
  for ((i = 0; i < WAIT; i++)); do # watch for WAIT seconds after the page loaded
    logs; grep -q 'block why' <<<"$log" && { got=block; break; }; sleep 1
  done
  if [ $want != pass ]; then # then let it finish, and require that it really left Shorts
    for ((i = 0; i < 20; i++)); do logs; grep -o ' at .*' <<<"$log" | tail -1 | grep -q youtube.com/shorts || break; sleep 1; done
    sleep 7; logs # long enough to catch a second, unwanted Back press
  fi
  at=$(grep -o ' at .*' <<<"$log" | tail -1); at=${at# at }
  local n=$(grep -c 'block why' <<<"$log") why=$(grep -o 'why=[a-z ]*' <<<"$log" | head -1) res=ok
  [ $got = ${want/back/block} ] || res=FAIL
  [ $want = back ] && [[ $n != 1 || $at != *youtube.com/\?then=* ]] && res="FAIL(not exactly one Back)"
  [ $want != pass ] && [[ $at == *youtube.com/shorts* ]] && res="FAIL(still on Shorts)"
  grep -q FATAL <<<"$log" && res=CRASH
  [ -n "$at" ] || res="FAIL(page never loaded)"
  [ "$res" = ok ] || fail=1
  [ -n "$LOGS" ] && echo "$log" >"$LOGS/$name.log"
  printf '%-7s %-22s want=%-5s presses=%s %s | ended %s\n' "$res" "$name" $want $n "$why" "$at"
}
Y=https://m.youtube.com
# Shorts must be blocked
run short-full-url    back  "$Y/?then=/shorts/a1" --es bar full
run short-direct-link block "$Y/shorts/a1" --es bar full
run short-domain-id   back  "$Y/?then=/shorts/a1?v=id" --es bar domain
run short-domain-tab  back  "$Y/?then=/shorts/a1?v=tab" --es bar domain
run short-domain-video back  "$Y/?then=/shorts/a1?v=vid" --es bar domain
run short-bar-focused block "$Y/shorts/a1" --es bar full --es type m.youtube.com/shorts/a1 --ez ime false
run short-hidden-id   back  "$Y/?then=/shorts/a1?v=id" --es bar hidden
run short-hidden-tab  back  "$Y/?then=/shorts/a1?v=tab" --es bar hidden
run short-swiped-8    block "$Y/?swipe=8" --es bar full
run short-trapped     block "$Y/shorts/a1" --es bar full --ez trap true
# Everything else must be left alone
run home-full         pass "$Y/" --es bar full
run home-domain       pass "$Y/" --es bar domain
run home-hidden       pass "$Y/" --es bar hidden
run watch-full        pass "$Y/watch?v=x" --es bar full
run watch-domain      pass "$Y/watch?v=x" --es bar domain
run watch-hidden      pass "$Y/watch?v=x" --es bar hidden
run shop-full         pass "https://example.com/shorts" --es bar full
run shop-domain       pass "https://example.com/shorts" --es bar domain
run shop-hidden       pass "https://example.com/shorts" --es bar hidden
run typing-address    pass "$Y/" --es bar full --es type go
exit $fail
