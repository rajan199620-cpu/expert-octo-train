# No Shorts for Opera

A small Android app that closes YouTube Shorts when they open in Opera. Normal YouTube videos and all other sites are left alone.

## Install

1. Copy `dist/no-shorts-opera.apk` to the phone and open it. Allow installs from that source if asked.
2. Open **No Shorts for Opera** and tap **Open Accessibility settings**.
3. Turn on **No Shorts for Opera**. If the switch is greyed out, open the app's info page, tap ⋮, then **Allow restricted settings**, and try again.
4. The app should now say **ON**.

## How it works

Accessibility lets the app read what Opera shows. It treats a page as Shorts when:

- the address is `youtube.com/shorts...`, or
- the address is hidden or shows only the domain, the page is YouTube, and it has the Shorts player, the selected Shorts tab, or a tall near-full-screen video.

It then presses Back, up to twice. If Shorts is still open it opens google.com in Opera, and finally goes to the Home screen.

## Privacy

The service is limited to Opera's packages. The app has no internet permission. It stores a daily count and one troubleshooting line with no titles or addresses.

## Build and test

    ANDROID_HOME=... KEYSTORE=... ./build.sh app dist/no-shorts-opera.apk
    javac -d /tmp/u app/src/in/noshorts/opera/Rules.java test/unit/RulesTest.java && java -cp /tmp/u in.noshorts.opera.RulesTest

`test/e2e.sh` runs on an emulator against `test/fakeopera`, a stand-in for Opera with a YouTube-like site. The real Opera and the real YouTube are not part of these tests.

## Test results for version 1.0

Android 11 emulator, fake Opera: all 20 `test/e2e.sh` cases pass. `test/stress.sh`: 30 Shorts links in quick succession, 1,500 random inputs and two forced kills gave no crashes. Not tested with the real Opera, the real YouTube, or a physical phone.
