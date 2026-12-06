# 690 Logger (Android)

An Android app that logs live data from the 2008 KTM 690 Enduro through the
OBDLink MX+ over Bluetooth, while you ride. It's built for chasing the
intermittent misfire or hunting problem: it graphs the throttle grip sensor
(APAD) and throttle valve sensor (THAD) together, flags erratic readings as
they happen, lets you drop a marker when the bike stutters, and keeps logging
with the screen off.

What changed in each version: [CHANGELOG.md](CHANGELOG.md).

It speaks the same protocol as the Python tools in this repo, ported to
Kotlin: ECU `0xD5`, tester `0xF5`, fast init at 10,400 baud, the length-byte
message format, and the proven security key once per connection. The same
read-only safety rules are enforced in code.

## Contents

- [Install on your phone](#install-on-your-phone)
- [First run](#first-run)
- [Using it on a ride](#using-it-on-a-ride)
- [The screens](#the-screens)
- [Flags](#flags)
- [Saved sessions and CSV files](#saved-sessions-and-csv-files)
- [Speed: how fast sensors update](#speed-how-fast-sensors-update)
- [Safety rules enforced in code](#safety-rules-enforced-in-code)
- [Build it yourself](#build-it-yourself)
- [Tests](#tests)
- [Code layout](#code-layout)
- [Troubleshooting](#troubleshooting)

## Install on your phone

The app needs Android 8.0 or newer. It isn't on the Play Store, so you install
the APK file directly ("sideloading").

**Option A: USB cable (quickest once set up)**

1. On the phone, turn on Developer options: Settings → About phone → tap
   **Build number** seven times.
2. In Settings → System → Developer options, turn on **USB debugging**.
3. Plug the phone into the Mac and accept the "Allow USB debugging?" prompt on the phone.
4. Build and install in one go:

   ```bash
   cd /Users/Work/Repos/ecu-reader/android
   JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew installDebug
   ```

**Option B: copy the APK over**

1. Build it: `JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew assembleDebug`
2. The file is `android/app/build/outputs/apk/debug/app-debug.apk`. Send it to
   the phone any way you like (Google Drive, email to yourself, USB file copy).
3. Open it on the phone. Android asks to allow installs from that app (Files,
   Drive or Gmail) the first time. Allow it, then tap **Install**.

To update later, install the new APK the same way. Your sessions and settings stay.

## First run

1. Pair the MX+ with the phone once: press the button on the MX+, then pick it
   in Android's Settings → Bluetooth. Turn off Bluetooth on any other device
   that might grab the MX+ first (the Mac, an old phone). Only one device can
   connect at a time.
2. Open **690 Logger**. Try it without the bike first: Settings → turn on
   **Demo mode**, go to Live, press **Start (demo)**. The simulated ECU rides
   a 40-second loop and injects a throttle dropout, a spike, a stuck valve and
   an RPM stutter each lap, so you'll see flags appear.
3. For the bike: turn Demo mode off, pick the OBDLink under Settings →
   Adapter (it's picked for you if its name contains "OBD"), and allow the
   **Nearby devices** and **Notifications** permissions when asked.

## Using it on a ride

1. Ignition on, kill switch on run, MX+ plugged in.
2. Live tab → **Start logging**. Wait for the green dot and "Live".
3. Put the phone away. Logging continues with the screen off; a notification
   stays up while it runs.
4. When the bike stutters, press **MARKER**: the big yellow button on the Live
   tab, or **Marker** on the notification (works from the lock screen).
5. Press **Stop** when you're back. The session is saved as you go, so a flat
   phone battery loses at most the last second.

If you switch the ignition off at a stop, the app keeps trying to reconnect
every few seconds (backing off to 10 s) and picks up again when you switch it
back on. Each reconnect does one unlock, which is what the ECU needs.

## The screens

**Live.** Tiles with the current value and the lowest and highest values of
the run for each sensor you log. Below them, APAD (orange) and THAD (blue)
overlaid on one graph in volts, and RPM underneath. Markers show as yellow
dashed lines and flags as red ones. Pick a 10, 20 or 60 s window. The last
few markers and flags are listed underneath.

**Sensors.** Every known sensor with its live value, raw bytes, ID, lowest and
highest value, and whether it's *confirmed* on the bike or still a *guess*.
The list has three groups: confirmed, guesses, and **not identified yet**, which
holds every other ID the ECU answers. It starts with the 42 IDs from the
2026-12-03 bike scan, and the in-app scan adds more. Tap **Connect** to start a
logging session from here. Everything read here also goes in the session log.

- **Read every sensor:** reads every known ID instead of the ones picked in Log
  setup. A full round of 42 IDs takes about 9 s with plain reads, or about 3 s with quick replies.
- **Test routines** find out which ID belongs to which sensor, the way the grip
  twist found APAD and THAD. Pick one, put the bike in each state when asked,
  and tap **Record** at each step. Each step reads every ID three times while
  you hold the position. At the end the app lists the IDs that changed, with
  the mean raw value per step and the same value as volts. An ID marked "back
  to start" changed and then returned in the last step, which is how a real
  switch looks. One that didn't return is probably just drifting, like coolant
  temperature on a warming engine.

  | Routine | Steps | Looking for |
  |---|---|---|
  | Throttle grip | closed → half → open | APAD, THAD, throttle position |
  | Side stand | up → down → up | Side stand switch (KTM: 2–3 V up, 4–5 V down) |
  | Clutch lever | released → pulled → released | Clutch switch |
  | Neutral / in gear | neutral → 1st → neutral | Neutral switch |
  | Tip-over sensor | upright → tilted → upright | Tip-over sensor voltage. Tilt **the sensor** by hand, never the bike. |
  | Map switch | position 1 → 2 → 1 | Map select input, if fitted |
  | Kill switch | run → stop → run | Run/stop input |
  | Engine off vs idling | off → idle → 3,000 rpm | Ignition advance, injector time, lambda, load, fuel pump |

- **Scan for IDs:** asks for every ID from `0x0000` to `0x01FF` once (about 2
  minutes) and adds any new ones to the list. Worth running with the engine idling.
- **Saved results:** every routine and scan is saved as a `.txt` summary plus a
  `.json` file with every raw sample. **Share** or **Share all** sends the files,
  for example to upload them to the Claude chat.

Like everything else in the app, routines and scans only read (service `0x22`
through the same safety rules).

**Log setup.** Every ID from `ecureader/data/ktm690_ids.json`, the same table
the Python tools use, marked *confirmed* or *guess*. Set each to:

- **Fast**: read every cycle.
- **Slow**: read in turn, one slow sensor every few cycles, so the fast ones stay fast.
- **Off**: not read.

The screen shows how often the fast and slow sensors will update. Changes
apply straight away, even while logging. "Throttle only" sets just APAD and
THAD to fast, for the quickest possible throttle trace. While a routine, scan
or "read every sensor" is running on the Sensors tab, it takes over from these choices.

**Sessions.** Every run, newest first, with its length and the number of
readings, markers and flags. Tap one to open it, or use the share and delete buttons.

**Viewer.** The throttle, RPM and one other sensor of your choice, on a shared
time axis:

- Pinch to zoom, drag to pan, double-tap to see the whole ride.
- Tap a graph to put a cursor there and read every value at that moment.
- Tap a marker or flag in the list to jump to 5 s either side of it.
- **Re-check flags** runs the flag detector again with the thresholds
  currently in Settings, so you can tune them on a ride you've already logged.

**Settings.** Adapter, demo mode, quick replies, keep screen on, how often slow
sensors are read, the flag thresholds and sensor calibration, and the safety status.

## Flags

The app watches for four kinds of trouble while it logs. Each one is saved in
the session and drawn as a red line on the graphs.

| Flag | What triggers it (defaults, all adjustable in Settings) |
|---|---|
| Throttle sensor out of range | APAD or THAD below 0.30 V or above 4.80 V: a dropout or short. |
| Throttle sensor spike | A jump of 0.8 V or more that comes straight back within 0.7 s, while the other throttle sensor stays put. A real blip of the throttle moves both, so it isn't flagged. |
| Grip and valve disagree | The grip and valve positions (as 0 to 100 %, from the closed and open voltages measured on the bike) more than 25 % apart for at least 0.5 s. |
| RPM drop | RPM falling 800 rpm or more within 0.7 s from above 1,500 rpm, while the grip is held steady. Rolling off the throttle doesn't count. |

The calibration defaults are the values measured on the bike on 2026-12-03:
APAD 0.72 V closed and 4.06 V open, THAD 0.65 V closed and 3.73 V open. The
ECU drives the throttle valve itself (it's ride-by-wire), so some difference
between grip and valve is normal, for example at idle or when the ECU limits
the valve. If the divergence flag fires on normal riding, raise its threshold
and use **Re-check flags** in the viewer to see the effect. A clutchless
upshift can also look like an RPM drop.

## Saved sessions and CSV files

The share button offers three files:

| File | Contents |
|---|---|
| `ktm690-<time>.csv` | One row per poll cycle, one column per sensor, plus an `events` column with markers and flags. Opens in Numbers or Excel, and matches the Python `live-*.csv` layout. |
| `ktm690-<time>-raw.csv` | Every reading on its own line with its exact time: `time_s,key,label,value,unit,raw,note`. Markers (`#marker`), flags (`#flag:<KIND>`) and status notes (`#note`) are lines too. |
| `ktm690-<time>-bus.log` | Every command and reply on the Bluetooth link, with timestamps, like the Python `.log` files. Send this one if something isn't working. |

Times are seconds since you pressed Start. Sessions are stored inside the app
(about 1 MB per 10 minutes with the default sensors). Uninstalling the app
deletes them, so share anything you want to keep.

## Speed: how fast sensors update

Each sensor is a separate request on the K-line. With the Python tools each
read takes about 0.22 s, because the adapter waits a while after the reply in
case more replies come. The app turns on **quick replies** by default: it adds
the standard ELM "expect one reply" digit to each read (`22 00 00 1`), so the
adapter hands the reply back as soon as it arrives. This changes nothing that
goes to the bike; the adapter strips the digit. It should make each read
roughly three times faster, but it hasn't been tried on the bike yet. If the
adapter doesn't handle it, the app notices after three misses and goes back
to plain reads for that connection. You can also turn it off in Settings.

| Sensors on Fast | Plain reads (0.22 s each) | Quick replies (estimate) |
|---|---|---|
| APAD, THAD | about 2.3 times a second each | about 6 to 8 times a second |
| APAD, THAD, NE (default) | about 1.5 times a second | about 4 to 5 times a second |

The Log setup tab shows the measured time per read once you've logged.

## Safety rules enforced in code

The rules from the Python tools are ported unchanged into
`core/src/main/kotlin/.../Safety.kt` and `Elm.kt`, and every request passes
through them before it reaches the adapter. Each rule has a unit test.

- **Allowed:** reads (`0x18`, `0x1A`, `0x21`, `0x22`), StartCommunication
  (`0x81`), StopCommunication (`0x82`), TesterPresent (`0x3E`), and `0x10`
  only as `10 81`, the standard session.
- **Blocked:** everything else, including resets, clearing codes, writes,
  actuator tests, routines and flashing. `0x23` (read memory) is off.
- **Adapter commands** are limited to the same fixed list as the Python
  tools, and the keep-alive and fast init are checked against the same rules.
- **Security access (`0x27`):** one seed request and one key per connection,
  with the key from the proven formula. If the ECU ever rejects the key, or
  doesn't answer it, the app blocks security access to the ECU for good. The
  record is kept in the app's private storage. The phone starts with the key
  marked as proven, because it was proven on this ECU with the Python tools on
  2026-12-03. Demo mode keeps a separate record, so it can never affect the
  bike's. Settings → Safety shows the state.

The phone's record is separate from the Mac's
(`~/.ecu-reader/security_access_ledger.json`). Uninstalling the app or
clearing its data also clears the phone's record, including a block. Only do
that if you understand why a key was rejected.

## Build it yourself

What's needed (already set up on this Mac on 2026-12-03):

- Java 17: Homebrew's `openjdk@17` at `/opt/homebrew/opt/openjdk@17`.
- The Android SDK at `~/Library/Android/sdk`, with `platforms;android-35`,
  `build-tools;35.0.0` and `platform-tools`. The path is in
  `android/local.properties` (not committed).

```bash
cd /Users/Work/Repos/ecu-reader/android
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
./gradlew assembleDebug      # builds app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug       # builds and installs on a phone plugged in over USB
./gradlew :core:test         # runs the protocol, safety and flag tests
```

The Gradle wrapper downloads Gradle 8.11.1 the first time. Or open the
`android` folder in Android Studio, which brings its own Java and SDK, and press Run.

On another computer, create `android/local.properties` with one line,
`sdk.dir=/path/to/Android/sdk`, or let Android Studio do it.

The sensor table isn't copied by hand: the build copies
`ecureader/data/ktm690_ids.json` into the app. When you confirm a new ID with
the Python scanner, add it to that file and rebuild.

## Tests

`./gradlew :core:test` runs the core tests on the Mac, against the simulated ECU:

- Every service outside the allow-list is refused, and nothing refused reaches the wire.
- The security record: one attempt before the key is proven, one unlock per
  connection after, a rejection blocks for good and survives a restart.
- The key formula, including the seeds and keys the bike accepted.
- Frames captured from the bike parse correctly, and the shared ID table decodes them to the right values.
- Connect, unlock, read, reconnect after the ECU drops the session, and quick
  replies falling back to plain reads.
- A simulated 80-second ride through the polling loop, with an ECU dropout and
  a Bluetooth hiccup, that catches every kind of flag.
- The flag detector doesn't fire on normal riding, a throttle blip or rolling off.
- Session files round-trip, and the CSV export has the right rows and columns.
- Routines find a switch that changes and comes back, ignore noise and samples from before Record, and a scan asks every ID once.

The Python tests still run as before: `.venv/bin/python -m pytest -q` from the repo root.

## Code layout

| Path | What it does |
|---|---|
| `core/` | Plain Kotlin, no Android, so it's all unit-testable. |
| `core/.../Safety.kt` | The allow-list and the security record (port of `safety.py`). |
| `core/.../Kwp.kt` | KWP2000 frames, error codes, read-only client, key formula (`kwp.py`, `security.py`). |
| `core/.../Elm.kt` | OBDLink MX+ commands and the adapter allow-list (`elm.py`). |
| `core/.../EcuSession.kt` | Connect, unlock, reconnect, quick replies (`session.py`). |
| `core/.../Sensors.kt` | The ID table and the fast/slow poll plan (`ids.py`). |
| `core/.../PollEngine.kt` | The logging loop with reconnect and back-off. |
| `core/.../Flags.kt` | The flag detector. |
| `core/.../SessionLog.kt` | Session files, reading them back, CSV export. |
| `core/.../Lab.kt` | Test routines, ID scan and the change analysis for the Sensors tab. |
| `core/.../SimEcu.kt` | Simulated adapter and ECU with a riding model and faults (`sim.py`). |
| `app/.../Lab.kt` | Runs routines and scans through the logging loop, and saves the results. |
| `app/.../LoggerService.kt` | Foreground service, wake lock, notification with Marker and Stop. |
| `app/.../BtTransport.kt` | Bluetooth Classic serial link (SPP). |
| `app/.../ui/` | The screens and the graph component. |

## Troubleshooting

| Symptom | Likely cause and fix |
|---|---|
| "Connecting to the adapter..." then "Lost the ECU (read failed...)" | The MX+ is held by another device, asleep, or not paired. Turn off Bluetooth on the Mac, unplug and replug the MX+. |
| "ECU 0xD5 did not answer fast init" | Ignition or kill switch off, or the K-line wire. The app keeps retrying. |
| "Quick replies didn't work with this adapter" | Harmless. It switched to plain reads. Turn off quick replies in Settings to skip the check. |
| Logging stops when the screen goes off | The phone's battery saver. Settings → While logging → Open battery settings, and set 690 Logger to Unrestricted. |
| "Safety stop: Security access is blocked for good" | The ECU rejected the key once. Send the bus log. Don't clear the app's data to get past it without knowing why. |
| A flag fires on normal riding | Raise that threshold in Settings, then use Re-check flags on the session to compare. |
