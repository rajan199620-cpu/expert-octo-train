#!/bin/bash
# End-to-end test against the fake Opera. Only for an EMULATOR: it needs blocker + fake installed and the service on.
# Usage: ADB=/path/adb WAIT=seconds test/e2e.sh [case-name ...]     (no names = all cases)
ADB=${ADB:-adb}; WAIT=${WAIT:-10}; fail=0; only=" $* "
[ "$($ADB shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ] || { echo "not an emulator"; exit 2; }
run() { # name  expected(block|pass)  url  extras...
  local name=$1 want=$2 url=$3; shift 3
  [ "$only" = "  " ] || [[ $only == *" $name "* ]] || return
  $ADB logcat -c; $ADB shell am force-stop com.opera.browser
  $ADB shell "am start -W -a android.intent.action.VIEW -d '$url' $* com.opera.browser" >/dev/null
  local got=pass log at
  for ((i = 0; i < WAIT; i++)); do
    sleep 1; log=$($ADB logcat -d -s NoShorts:I FakeOpera:I AndroidRuntime:E)
    grep -q 'block why' <<<"$log" && { got=block; [ $want = block ] && break; }
  done
  [ $want = block ] && { sleep 5; log=$($ADB logcat -d -s NoShorts:I FakeOpera:I AndroidRuntime:E); }
  at=$(grep -o 'at http.*' <<<"$log" | tail -1 | tr -d '\r')
  local n=$(grep -c 'block why' <<<"$log") why=$(grep -o 'why=.*' <<<"$log" | head -1 | tr -d '\r') res=ok
  [ $got = $want ] || res=FAIL; grep -q FATAL <<<"$log" && res=CRASH
  grep -q "at http" <<<"$log" || res="FAIL(page never loaded)"
  [ "$res" = ok ] || fail=1
  printf '%-7s %-22s want=%-5s blocks=%s %s | ended %s\n' "$res" "$name" $want $n "$why" "$at"
}
Y=https://m.youtube.com
# Shorts must be blocked
run short-full-url    block "$Y/?then=/shorts/a1" --es bar full
run short-direct-link block "$Y/shorts/a1" --es bar full
run short-domain-id   block "$Y/?then=/shorts/a1?v=id" --es bar domain
run short-domain-tab  block "$Y/?then=/shorts/a1?v=tab" --es bar domain
run short-domain-video block "$Y/?then=/shorts/a1?v=vid" --es bar domain
run short-bar-focused block "$Y/shorts/a1" --es bar full --es type m.youtube.com/shorts/a1 --ez ime false
run short-hidden-id   block "$Y/?then=/shorts/a1?v=id" --es bar hidden
run short-hidden-tab  block "$Y/?then=/shorts/a1?v=tab" --es bar hidden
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
run typing-address    pass "$Y/" --es bar full --es type youtube.com/shorts/
exit $fail
