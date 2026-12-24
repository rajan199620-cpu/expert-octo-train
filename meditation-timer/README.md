# Meditation Timer (Android)

A quiet meditation app built around a synthesised singing bowl. Out of the box a sit is a minute
of slow settle-in breaths, then the timer and its bells; the check-ins and the daily reading can
be switched off, and distraction counting is off unless you turn it on.

**Download:** [meditation-timer.apk](https://github.com/rajan199620-cpu/expert-octo-train/releases/download/apk/meditation-timer.apk)
always serves the newest build (CI republishes it on every push).

**Welcome and Guide** (first run, then whenever you want it)
- On first launch, a **three-step welcome** modelled on Headspace and Calm:
  1. "Have you meditated before?" sets where you start. New is 5 min and 3 days a week; a
     little is 10 min and 4 days; regularly is 20 min and 5 days.
  2. "When could you sit most days?" ties a reminder to a habit you already have, such as
     waking, lunch, getting home or bed. The notification permission is asked right here, in
     context, as Android's guidance says.
  3. **How to sit** in three points, then **Begin my first sit**. It goes through the usual
     check-in, so nothing starts until you tap Begin.
- **Skip** is on every step, and tapping an answer moves on. People who have used the app
  before (any history or saved settings) never see the welcome.
- There's **no tour of the screens**. NN/g's test of up-front tutorials (70 users) found they
  didn't make people faster or more successful, and the tasks felt harder. Each screen here
  explains itself where you use it instead.
- **Guide** (Sit screen → Guide) is reference for when you want it. It has ten short topics,
  and one opens at a time:
  - how to sit
  - how long and how often (citing Basso et al. 2019: 13 min a day helped after 8 weeks,
    not 4)
  - a sit step by step
  - noticing
  - bells and sound
  - Breathe and Mala
  - lessons
  - History
  - shortcuts
  - your data
- The Guide can also show the welcome again.

**Today's reading** (first thing each day)
- **What it is:** one page a day, taking turns: one day the day's lesson with its research in
  full (finding, source and strength of evidence), the next day one **common problem** and what
  to do about it. Then you continue to the sit.
- **How often:** it shows on every open until it has been read or skipped that day, then not
  again until tomorrow. It never interrupts a running sit or a one-tap sit from the widget or a
  shortcut. Switch it off in Practice tools.
- **Common problems:** 15 of them, including:
  - restlessness and drowsiness;
  - an idea you want to write down;
  - an itch, and numb legs;
  - noise, the phone, coughs;
  - missing a day;
  - anxiety, strong emotions, unusual sensations;
  - dizziness while breathing, and standing up.

  Each answers whether to act on it, what it does and what to do, with studies (e.g.
  Masicampo & Baumeister 2011, Scullin et al. 2018, Bowen & Marlatt 2009, Goldberg et al.
  2022). Evidence studied outside meditation is labelled "indirect". All 15 are in Guide →
  Common problems.

**Settle-in breaths and standing up**
- **Settle-in breaths** (Bells & breaths; on by default, 1 minute; Off/30 s/1/2/5 min): slow
  breathing, 4 s in and 6 s out, paced by **the sound of a breath** or **one tap to breathe in,
  two taps to breathe out**, or both (the same *Breath cue* as the Breathe tab). A
  vibrate-only sit always gets taps, never sound. The opening bell rings as it ends and the sit
  uses the natural breath.
- **Why taps you count, not soft and strong buzzes:**
  - People recognise vibrations by rhythm 93% of the time, far better than by strength
    (Brown, Brewster & Purchase 2005–06). Apple Watch's Breathe app also uses one tap to breathe
    in and two to breathe out.
  - Many phones can't vary vibration strength at all.
  - Each pulse lasts at least 100 ms, because cheaper vibration motors need 50–100 ms to spin
    up.
  - Resume part-way through a breath and you get its cue straight away.
- **Why they're optional:** meditation doesn't require a breathing technique, and no trial
  shows one improves the sit that follows. But slow breathing reliably calms the body within a
  single session (Laborde et al. 2022 meta-analysis; Magnon et al. 2021; Van Diest et al.
  2014), so it's an option, on by default.
- **At the end:** there's no research case for closing breaths. The evidence is about
  standing up: blood pressure can dip in the first seconds, and tensing the legs first
  reduces it (Sheikh et al. 2022). Long cross-legged sits can press a nerve (Afacan et al.
  2025). So the finish screen says how to stand.

**Where you stand** (History → Overview): worked out afresh from your sits every day, so it
rises when you sit more or longer and eases when you sit less. (The old headline, a frequency
percentile, stopped moving once you sat daily: two weeks of 16 minutes and ten years of an hour
both read "Top 41%".) No made-up score; every number is your own timed minutes:
- **Your level:** minutes a day over the last 4 weeks, days off counted as 0, with a line of how
  it has moved over up to 12 weeks, and this week against it: *Building*, *Steady* or *Easing
  off* (more than about 15% either way).
- **Your run:** how long you've kept going, against a trial in which beginners doing 13 minutes a
  day had better attention, memory and mood after 8 weeks, not yet at 4 (Basso et al. 2019). A
  missed day or two doesn't end a run (a missed day didn't slow habit-forming either: Lally et al.
  2010); a full week without a sit does.
- **Your hours:** lifetime practice, the next marker and roughly when you'd reach it at this
  pace: 22.6 h (an 8-week MBSR course's practice: Hölzel et al. 2011), 160 h (lifetime practice
  that went with clearly lower distress and higher life satisfaction among 1,668 meditators:
  Bowles et al. 2022, corrected 2023), 1,095 h (their average), 12,000 h (where the yogis studied
  by Davidson's lab began: Goleman & Davidson 2017).
- **How often you sit** against 1,120 experienced meditators (Vieten et al. 2018: 41% daily,
  30% more than weekly, 11% weekly, 18% less).
- **A tap shows** the research behind each landmark: 27 min a day (MBSR participants' average),
  about 30 min 6 days a week (typical course homework, two-thirds of what's asked: Parsons et al.
  2017), 35–65 min a day (what experienced meditators needed for clear gains over two months,
  and frequency mattered more than length: Bowles & Van Dam 2025), weeks 2 and 4 of MBSR
  (Baer et al. 2012), day 66 of a habit (Lally et al. 2010); plus Indian adults (Pew 2021) and
  new app users (Adams et al. 2026).
- **Why landmarks, not promises:** dose findings are mixed. Across 203 trials longer programmes
  weren't clearly better for distress (Strohmaier 2020), and in one app trial whether more
  minutes meant less distress depended on how it was measured (Goldberg et al. 2024).

**Sit** (the core)
- **Opening bell** a few seconds after you tap Begin (default 5 s), so you know it is running
  without opening your eyes.
- **Closing bell** a few seconds before the end (default 10 s), so you can come back gently.
- Optional **final bell** at the exact end, and optional **interval bells** every 5/10/15 min.
- Cues as **bell, bell + vibration, or vibration only** (for sitting next to someone).
- Optional **auto Do Not Disturb** for the sit (Priority mode, restored afterwards).
- Optional one-tap **reflection** afterwards (Restless … Deep, plus a line of notes).

**Breathe**: paced breathing (Coherent 5.5/5.5, Box 4-4-4-4, 4-7-8) with an expanding circle,
paced so you can follow it eyes-closed by the **cue** you choose:
- **Breath sound** (the default): a soft in-breath and out-breath, made for each rhythm so every
  breath lasts exactly its phase. The in-breath is a brighter hiss that rises as it fills, the
  out-breath lower and fading; holds are silent. Bhramari's out-breath is a hum to hum along
  with; Nadi Shodhana's breaths come from the nostril's side in earphones. A synthetic
  breath-like sound helped people keep to a target breathing pace, better than a musical cue
  at faster rates (Marentakis et al., CHI 2021). It plays as media: the volume keys set its
  level, earphones keep it private, and music in other apps pauses for it.
- **Vibration**: one tap in, two taps out, a long buzz to hold. Silent, for a shared room, and
  for anyone bothered by breathing sounds (a recognised misophonia trigger).
- **Both.** And when the sound can't be heard (a call on, or media volume all the way down at
  the start), the taps come anyway: never a breath with no cue.

The pacing comes from a small foreground service, so it carries on with the phone locked; its
notification has a *Stop* button. The closing bell rings from the service too,
on time, even with the phone locked (it used to wait for the screen and ring late, on unlock), and
the daily reminder holds off until the exercise is over.

**Mala**: japa counter (27/54/108) with a ring of beads. Tap the circle or press **either volume
key** to count; a bell and a strong buzz mark each finished round. The count survives closing the app.

**History**: every sit logged with its date, time, minutes actually sat (early-ended sessions
count if at least 1 minute), rating and note. Current/longest streak, last-7-days and all-time
totals, a 12-week heatmap, and **Back up / Restore** to a CSV file (for a new phone or a reinstall).

**Daily principle**: a 64-lesson course in meditation technique in teaching order (why
practise → habit → attention → posture → breath → thoughts → body → emotions → open awareness →
kindness → daily life). The Sit screen shows today's lesson compactly (title + what to try);
tap *Why & research* for the explanation, the finding, the source (authors · journal · year)
and an **evidence tag** (meta-analysis, randomised trial, lab experiment, observational, small
study, theory). You move on **one lesson per day you sit**, so a missed day never skips a lesson;
progress comes from the session history, so Restore after a reinstall resumes it. Earlier
lessons are in the archive; later ones stay hidden. Findings were checked against
publisher/abstract pages; unsupported instructions were left out, and one claim that failed to
replicate (8-week grey-matter change) was replaced with the larger null result.

**Attention check** (Breathe tab): count breaths 1–9 for five minutes, volume-down on 1–8 and
volume-up on 9 (or the on-screen keys). Lost count? Hold volume-down for a second (or tap *Lost
count*) and start again at 1. As in the study, that is a *reset*, a slip you caught yourself, kept
apart from the miscounts you didn't notice and left out of the score (before, the earlier presses
carried into the next round and marked it wrong). The score is the share of rounds counted exactly —
a measure of skill rather than mood, adapted from a breath-counting task validated as a measure of
mindfulness (Levinson et al., 2014). Results are kept to compare over weeks, and travel in every
backup (file, Downloads copy and Google), so a reinstall or a new phone keeps them; a restore adds
to the scores already on the phone, never replacing them. A rotation mid-check keeps your presses.

**Mood chart** (History): one dot per rated sit over the last 12 weeks, Restless → Deep, plus
a line for the average of your last five ratings once you have five; tap to inspect a sit.

**History layout**: three short tabs instead of one long page. **Overview**: this week against
your goal, the month in review, and two headline numbers that open Trends. **Trends**: what a sit
changes, the mood chart, wandering caught, and the calendar. **Sessions**: the log (latest 30 days,
older on request); tap a sit to delete it (a mis-tap, a sit that wasn't one), after a "Delete this
sit?". **Backup** (top right) opens Google backup, file backup/restore and the version.

**Looking back**:
- **On this day**: the Sit screen shows a journal note you wrote on this date a year, six months,
  three months, a month or a week ago (longest ago first). Hide puts it away until tomorrow.
- **Month in review** (History): time sat, days sat, best week, longest sit, what the sits changed
  (check-ins), the feeling rated most often, wandering caught per 10 minutes, and notes written,
  compared with the month before. Opens on this month so far; ‹ › step through months with sits.
  For the first three days of a month the Sit screen says last month's review is ready, and
  tapping it opens on last month.

**Sit screen**: the duration, today's lesson, and Begin. Bells, sound and practice tools are three
rows that say what's set (e.g. "Bell · rain"); tapping one opens just that topic in a sheet from the
bottom, saved when you close it (the row-per-setting pattern of Insight Timer's timer screen).

**Check-in before a sit**: tapping a feeling only selects it (tap again to clear); the sit starts
when you tap **Begin** in the check-in, so there's a moment to settle. "Not now" goes back.

**Breathe tab rhythms**: Coherent, Box and 4-7-8, plus two traditional practices, each with how to
do it and what the evidence shows. **Bhramari** (humming bee: 4 s in, a soft hum for 8 s out; small
trials found lower heart rate and blood pressure and less anxiety, low to moderate certainty).
**Nadi Shodhana** (alternate nostril: 4 s in, 6 s out, the screen says which nostril; many small
trials found lower resting blood pressure and heart rate; effects on heart-rate variability are
mixed). No breath-holding in either; sessions end on a whole round.

**Background sound** (Sit → Sound & stillness, off by default): **Rain**, **Birds** (a
breeze, two whistlers, a dove's low coo, a gentle carol and a distant koel; no quick chirps or
trills: every note is at least 150 ms and glides slowly), **Rain & birds** together, or
**My recording** (any audio file on the phone, looped). Rain and birdsong are generated on the
phone as it plays, so they never loop or repeat and add nothing to the download. The sound has its
own volume (separate from the bell), fades in over 8 s, fades out on pause, dips under every bell
so the bell is always heard, and eases away over the final bell. *Listen* plays 10 s to set it.
If your earphones come out or lose their connection, it pauses rather than fill the room from the
loudspeaker (a breath sound carries on as taps); pausing and resuming the sit brings it back.
Why these two: in a meta-analysis of 18 studies, natural sounds lowered stress and improved mood
and health measures; water sounds did most for health and positive mood, birdsong most for stress
(Buxton et al., PNAS 2021). Natural sounds beat quiet for heart rate, blood pressure and breathing
rate, though not for how stressed people said they felt (Fan & Baharum, Stress 2024). In a pilot
study, experienced meditators preferred silence and beginners preferred gentle sound (Liu & Rice,
Work 2019), so silence stays the default.

**Weekly goal and a forgiving streak** (Sit → Practice tools): set how many days a week you mean
to sit (3–7, default 5, or off). History shows "3 of 5 days this week" and how many weeks running
you've met it; the widget shows the same line. The streak forgives one missed day per Monday–Sunday
week (a rest day; a second miss that week ends it) and History says when a rest day was used:
broken streaks discourage, repairable ones much less (Silverman & Barasch, 2023).

**Practice tools** (Sit → Practice tools, each optional):
- **Count distractions** (off unless you turn it on): during a sit, tap anywhere or press a volume
  key each time you notice the mind has wandered. The screen stays on (at your normal brightness)
  so taps register; with counting off it sleeps as usual. The finish screen and History ("Catching
  the wandering mind", per 10 minutes) show the count, framed as a skill, not a score.
- **Check in before and after**: one tap for how you feel going in (Tense → Calm) and coming out.
  History shows "What a sit changes": the average shift and how often you came out calmer.
- **Daily reminder**: a time plus a habit cue ("After morning tea"), an if-then plan. Skipped on
  days you've already sat; the notification's button starts your usual sit. Android's *Force stop*
  wipes an app's alarms, the reminder with them, so opening the app sets it again each time.
- **Home-screen widget**: this week as seven dots and a "Sit · N min" button. It redraws after
  every sit and just after midnight, so a new day (and a new week on Monday) shows straight away.

**Shortcuts**: long-press the app icon for *Start my usual sit* (starts your last settings
with no screens in between), *Breathe* or *Mala*.

A streak counts consecutive days with at least one logged sit. It stays alive until a whole
day is missed, so sitting yesterday but not yet today still shows your streak.

## Get the APK

Every push that touches `meditation-timer/` builds an APK and publishes it to the permanent
download link above.

### Keeping your history across updates

Android only installs an update over the existing app if both are signed with the same key.
Builds are signed with the committed test key `app/meditation-debug.keystore` (public Android
debug password, so it protects nothing: it only keeps the signature stable), and CI checks every
APK carries it. A private key in GitHub secrets (`SIGNING_KEYSTORE_BASE64`, `SIGNING_PASSWORD`,
alias `meditation`) replaces it if present, but changing keys breaks Google sign-in until that
key's SHA-1 is registered too. Every build gets a higher version number, so it installs as an update.

### Google account backup (History → Google account)

Backs up sits, journal notes and settings to a hidden app folder in your Google Drive
(`drive.appdata`, a non-sensitive permission: the app can't see anything else in Drive).
Connecting on a fresh install merges the backup back in. Every upload first merges in whatever
is already in Drive, so two phones on one account never wipe each other's sits (or attention-check
scores). A deleted sit
leaves a marker (a `#deleted,` line in backups, `x,` in the app's own log) so no backup, from any
phone, brings it back; older versions of the app read that line as a non-row and skip it. Google needs
the app registered once:

1. [console.cloud.google.com](https://console.cloud.google.com) → create a project (any name).
2. **APIs & Services → Library** → enable **Google Drive API**.
3. **OAuth consent screen** → External → app name, your email → add your own Google account
   under **Test users** (Testing mode is fine for personal use).
4. **Credentials → Create credentials → OAuth client ID → Android**:
   package `com.rajan.meditationtimer`, SHA-1
   `06:AD:C4:19:CC:57:0D:B0:55:46:A3:F6:D1:62:E1:F0:92:42:44:2F`.

No client ID goes into the app: Google recognises it by package name and signing certificate.

Safety net that needs no setup: after every change the app mirrors the history — without
journal notes, since Downloads is shared storage — to
`Downloads/Meditation Timer/meditation-history.csv` (Android 10+). Downloads survive
uninstalling, so after any reinstall: History → **Restore** → pick that file.
**Back up** saves a full copy, notes included, anywhere you like (e.g. Drive).

Restoring settings from a file or from Drive also re-arms the daily reminder, and values the
app doesn't offer (a 0-minute sit, a 0-bead mala) are ignored.

The app targets Android 16 (API 36), which Google Play has required for new apps and updates
since 31 August 2026. Build locally with the Android SDK installed: `./gradlew assembleRelease`.

## Design notes

- **Screen off / locked:** the session runs in a foreground service holding a partial
  wake lock, so bells stay on time for long sits. A notification shows a live countdown with
  *Pause* and *End* actions. Breathe-tab exercises get the same treatment, so their breath sound
  and taps keep time with the screen off.
- **If Android closes the app mid-sit anyway** (some phones do, to save battery, even with the
  timer in the foreground): the sit isn't lost. The service writes down how far it has got at the
  start, every minute and on pause; the next time the app opens, those minutes are logged like an
  early end, and the Sit screen says what happened once, with a button to the app's battery
  settings (set it to Unrestricted). Closed *after* the final bell, before you picked the phone up?
  The finish screen, with its feeling and journal line, still waits for you, for six hours.
- **Breath sound in step:** `BreathVoice` (pure Kotlin) draws each breath in filtered noise from
  the exercise clock, and `BreathSoundPlayer` streams it, checking the speaker's own timestamp
  every half second so the sound stays with the breath on screen, Bluetooth delay included.
- **Pause and a safe End**: Pause freezes the clock and holds the bells (Do Not Disturb lifts
  while paused, so calls get through). End doesn't quit at once: the sit pauses and shows
  "Ending in 5…" with *Keep sitting*, so a stray tap costs nothing. Early ends of a minute or
  more get the same reflection screen as a full sit.
- **Silent / Do Not Disturb:** bells play on the *alarm* stream, which DND lets through by
  default. That means the phone's alarm volume is the ceiling. Use the in-app volume slider
  and *Test* button to set a soft level (the volume keys adjust alarm volume while the app is open).
- **The sound:** `tools/make_bell.py` synthesises `app/src/main/res/raw/bell.wav`
  (D4 bowl, inharmonic partials, ~8 s decay). There's nothing to license. Edit the script and re-run it to change the tone.
- **Do Not Disturb:** needs a one-time grant ("Do Not Disturb access" in system settings; the
  app opens it for you). It never overrides a DND you turned on yourself, and if the app is killed
  mid-sit, DND is restored the next time you open it. From Android 15 the app only switches a rule
  of its own, next to yours, so it always switches that off, whatever else is on.
- **History storage:** one line per session in app-private storage (`sessions.csv`), included
  in Android's automatic backup. Breathing and mala practice are not logged there: history is
  sitting time.
- **Travelling:** a sit keeps the day and time you sat it, wherever you are later: each line holds
  the clock's offset, and backups the exact moment (`started_at`, e.g. `2026-12-24T06:50:12+05:30`).
  Before, a backup held only the time on the wall, so with the Google backup connected one trip
  abroad read every sit as a new one a few hours off, and 30 sits came home as 90. Backups without
  the column still restore; if the sits on the phone show the file came from another clock, it is
  read by that one.
- **Storage full:** the sit still ends as it should and stays in memory; the Sit screen says so, and
  it saves itself the next time the app is opened with some room. A line that only half fitted is
  taken back (`…,1200,12` would read as a sit of 12 seconds), and the copy in Downloads is written
  over in place: emptying it first, as before, left a full phone with an empty backup.
- **Tests** (`./gradlew testDebugUnitTest`; CI runs them before every build):
  - *Logic* in plain Kotlin: when bells ring, streaks, totals, CSV, breaths, dose figures, and
    randomised stress tests with fixed seeds.
  - *The real app on a simulated Android*: the service, storage, reminder, widget and screens.
    `RealLifeTest` covers what feature lists don't mention: flights, dead earbuds, force stops, full
    storage. `AwkwardScreensTest` looks at every screen on small phones, sideways, in large text and
    in right-to-left languages for anything cut off, broken, unreachable or unnamed. `MonkeyTest`
    uses the whole app at random, kills included, and checks after every step that it still makes
    sense; for a longer look, `MONKEY_SEED=7 MONKEY_STEPS=1000 ./gradlew testDebugUnitTest --tests
    '*MonkeyTest'`.
