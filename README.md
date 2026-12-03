# ecu-reader

Read-only live data from a 2008 KTM 690 Enduro (Keihin ECU, KWP2000 over
K-line) through an OBDLink MX+ (STN chip, Bluetooth).

Confirmed on the bike (2026-12-03): ECU address `0xD5`, tester `0xF5`, fast
init at 10,400 baud, key bytes `DA 8F`, frames with a separate length byte,
and a SecurityAccess unlock (`27 03` / `27 04`) before any data can be read.

## Contents

- [Android app](#android-app)
- [Quick start](#quick-start)
- [The three tools](#the-three-tools)
  - [Live readout](#live-readout-python--m-ecureaderlive)
  - [Scanner](#scanner-python--m-ecureaderscan)
  - [Probe](#probe-python--m-ecureaderprobe)
- [Options shared by all tools](#options-shared-by-all-tools)
- [What can be read](#what-can-be-read)
- [Output files](#output-files)
- [Setup](#setup)
- [Bench checklist](#bench-checklist)
- [Troubleshooting](#troubleshooting)
- [Safety rules enforced in code](#safety-rules-enforced-in-code)
- [Code layout](#code-layout)
- [Tests](#tests)

## Android app

The `android/` folder holds **690 Logger**, an Android app for logging on the
road: live APAD and THAD graphs, fast polling of the sensors you pick, markers
when the bike stutters, automatic flags for throttle sensor dropouts, spikes,
grip/valve disagreement and RPM drops, logging with the screen off, and saved
sessions you can zoom through and share as CSV. It uses the same protocol,
safety rules and ID table as the Python tools, which stay the bench for
testing new ideas.

How to build it, install it and use it: [android/README.md](android/README.md).

## Quick start

Bike on its stand, ignition on, kill switch on run, MX+ plugged in and paired.

```bash
cd /Users/Work/Repos/ecu-reader
source .venv/bin/activate
python -m ecureader.live
```

Press **q** (or Ctrl-C) to stop.

## The three tools

| Command | Use it to |
|---|---|
| `python -m ecureader.live` | Watch values update in the terminal until you quit. |
| `python -m ecureader.scan` | Find which data IDs the ECU answers, and which ones move when you twist the grip. |
| `python -m ecureader.probe` | Check the whole connection step by step: the adapter, finding the ECU, the message format, the unlock, a few reads. Use it when something isn't working. |

Add `--help` to any of them for a short summary.

### Live readout: `python -m ecureader.live`

This connects, unlocks the ECU, and redraws a table of values until you press
**q** or Ctrl-C. Each row shows the current value, the lowest and highest values
seen this run, the raw bytes, and whether the ID is *confirmed* on this bike or
still a *guess*. If the connection drops, it reconnects and unlocks again by
itself (at most once every 2 seconds). Every reading is also saved to a CSV.

| Option | What it does |
|---|---|
| *(none)* | Shows the main values: APAD, NE (RPM), TW (coolant), VBAT, THAD, ATP, TA (air temp), PM1M (manifold pressure). |
| `--only APAD,THAD` | Shows only the values you list, which refreshes faster. Use the labels from [What can be read](#what-can-be-read). Upper or lower case both work. |
| `--all` | Shows every ID in the table, including the raw voltages and unknowns. Slowest refresh. |
| `--seconds 60` | Stops by itself after 60 seconds. The default, `0`, runs until you quit. |
| `--sim` | Uses the simulated adapter and ECU, with no bike needed. |

Refresh rate: each value takes about 0.2 s to read, so 8 values refresh about
every 1.5 s and 2 values about every 0.4 s.

Examples:

```bash
python -m ecureader.live --only APAD,THAD        # the two throttle sensors
python -m ecureader.live --only NE,TW,VBAT       # RPM, coolant, battery
python -m ecureader.live --all --seconds 30      # everything, for 30 s
```

### Scanner: `python -m ecureader.scan`

This reads every ID in a range with `0x22` and lists the ones the ECU answers.
With `--twist`, it then asks you to hold the grip closed, then fully open, and
reports which IDs changed. That's how APAD and THAD were found.

| Option | What it does |
|---|---|
| *(none)* | Scans `0x0000` to `0x01FF`. That's 512 IDs, about 2 minutes. |
| `--range 0x0000-0x05FF` | Scans a different range. Separate several ranges with commas: `0x0000-0x01FF,0x0500-0x050F`. |
| `--twist` | After the scan, compares grip closed and fully open. Ignition on, engine off. Follow the prompts and press Enter at each step. |
| `--sim` | Uses the simulator. |

To find what another sensor is, use the same idea as `--twist`. Run
`python -m ecureader.live --all` and watch what moves while you work the
switch: side stand, clutch, the map switch, or a warming engine.

### Probe: `python -m ecureader.probe`

This is the step-by-step connection check. It reports what the adapter sees,
tries ECU addresses `0xD5`, then `0x12`, then `0x11`, works out the message
format, and reads RPM, coolant and battery. Every byte sent and received goes
into its log, so this is the one to run when something isn't working.

| Option | What it does |
|---|---|
| *(none)* | Stops when the ECU asks for security access. Nothing more is sent. |
| `--security-attempt` | Unlocks the ECU with the proven key, then reads. Needed for real values now. |
| `--ecu 0x12` | Tries only this ECU address. |
| `--watch 20` | After the reads, polls RPM, coolant and battery for 20 seconds and reports the read rate. |
| `--sim` | Uses a simple simulator (ECU at `0x12`, no unlock needed). |

## Options shared by all tools

| Option | What it does |
|---|---|
| `--port PORT` | Picks the adapter's serial port. By default it's found by name: `/dev/cu.OBDLink…` on the Mac, or a COM port named OBDLink on Windows. If none is found, the ports it can see are listed. |
| `--sim` | Runs against a simulated adapter and ECU. A simulated run keeps its own security record in `~/.ecu-reader/sim_ledger.json`, so it can never affect the real bike's record. |
| `--log-dir DIR` | Where output files go. The default is `logs/`. |
| `--ledger PATH` | Uses a different security-access record. Leave this alone for the bike. |

## What can be read

From `ecureader/data/ktm690_ids.json`. All values are 2 bytes, big-endian.
Voltages are `raw × 5 / 1023`. "Guess" means the ID and scaling come from the
related Keihin KMSK16 ECU and aren't confirmed on this bike yet.

| Label | ID | Value | Unit | Status on this bike |
|---|---|---|---|---|
| APAD | 0x0076 | Throttle grip sensor | V | **Confirmed**: 0.72 V closed (KTM spec 0.72 ± 0.02), 4.06 V open |
| THAD | 0x0000 | Throttle valve sensor | V | **Confirmed**: 0.65 V closed (ignition on, engine off), 3.73 V open |
| ATP | 0x0001 | Throttle position | raw | Moves 7 to 252 with the grip; units unknown |
| ID0077 | 0x0077 | Unknown | raw | Goes from 0 to 255 when the grip is fully open; meaning unknown |
| NE | 0x0100 | Engine speed | rpm | **Confirmed** at 0 rpm (engine off); `raw × 0.25` |
| TW | 0x0009 | Coolant temperature | °C | **Confirmed**: 18 °C cold; `raw − 40` |
| TWAD | 0x0008 | Coolant sensor voltage | V | **Confirmed**: 3.16 V cold |
| VBAT | 0x0007 | Battery voltage | V | **Confirmed**: matched the adapter's own reading; `raw / 10` |
| VBAT AD | 0x0006 | Battery, raw value | raw | Answers; meaning unknown |
| TA | 0x0011 | Intake air temperature | °C | Guess (19 °C looked right) |
| TAAD | 0x0010 | Intake air sensor voltage | V | Guess |
| PM1M | 0x0003 | Manifold pressure | mbar | Guess (976 mbar with the engine off, about ambient) |
| PM1AD | 0x0002 | Manifold pressure sensor voltage | V | Guess |
| THREF | 0x0140 | Throttle reference | deg | Guess; the raw value `80 0D` doesn't fit the scaling yet |

The 2026-12-03 scan found 42 IDs that answer between `0x0000` and `0x01FF`.
They're listed in `logs/scan-20261203-215108.json`. Most aren't identified yet.

## Output files

All files go in `logs/`, named with the date and time.

| File | From | Contains |
|---|---|---|
| `live-*.csv` | live | One row per refresh, one column per value. Opens in Numbers or Excel. |
| `live-*.log`, `scan-*.log`, `probe-*.log` | all | Every byte sent and received, with timestamps. |
| `scan-*.json` | scan | The IDs that answered, their raw values, and the `--twist` results. |
| `probe-*.json` | probe | A summary: adapter, ECU address, message format, readings. |

## Setup

### Mac (already done on this Mac)

```bash
cd /Users/Work/Repos/ecu-reader
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
```

Pair the MX+ once: press its button, then choose it in System Settings →
Bluetooth. After that, the Mac lists it as **"Not Connected"**. That's normal.
The link comes up when a tool opens the port.

### Windows (PowerShell)

```
cd C:\Users\User\Repos\ecu-reader
python -m venv .venv
.venv\Scripts\Activate.ps1
pip install -r requirements.txt
python -m ecureader.live
```

If PowerShell won't run `Activate.ps1`, run `Set-ExecutionPolicy -Scope Process Bypass`
first. Windows creates two COM ports for the MX+. If the port isn't found
automatically, use the one marked "Outgoing", for example `--port COM5`.

## Bench checklist

1. **The first time with a cable, check it with a multimeter before plugging in the MX+.**
   With the ignition on, probe the OBD-16 socket of the KTM adapter cable:
   - pin 16 to pin 4 should show battery voltage, about 12.5 V.
   - pin 7 (the K-line) to pin 4 should show a steady 8 to 12 V. The line idles high.
   - no other pin should be above about 5 V.
   - pins 4 and 5 should have continuity.
   This cable passed the check on 2026-12-03.
2. Bike on its stand, in neutral, kill switch on run, ignition on.
3. Keep a charger or battery maintainer on. With the ignition on for long
   sessions, the battery fell below 11 V on 2026-12-03.
4. Only run the engine on the stand, outdoors, with you there.

## Troubleshooting

| Symptom | Likely cause and fix |
|---|---|
| "No OBDLink port found" | The MX+ isn't paired. Pair it, then check `ls /dev/cu.*` on the Mac. |
| "The adapter isn't answering" | The MX+ is asleep or connected to another device. Turn off Bluetooth on your phone, make sure the ignition is on, then unplug the MX+ and plug it back in. |
| The MX+ light is solid but the Mac says "Not Connected" | Another device, usually a phone, holds the connection. Only one device can connect at a time. |
| The MX+ light is flashing | It's awake and waiting for a connection. That's fine. |
| `BUS INIT: ERROR` at every address | Check the ignition, the kill switch, and the K-line wire (pin 7). |
| `7F 22 33 (securityAccessDenied)` | The ECU wasn't unlocked. Use `live` or `scan`, which unlock by themselves, or `probe --security-attempt`. |
| "SecurityAccess … blocked for good" | The ECU once rejected the key. See the safety rules below. Don't reset the record without understanding why the key was rejected. |
| Adapter voltage under 9 V | The probe stops. Charge the battery. |

## Safety rules enforced in code

Each rule is checked in `ecureader/safety.py` before anything reaches the
adapter, and each has a test.

- **Allowed:** reads (`0x18`, `0x1A`, `0x21`, `0x22`), communication and keep-alive
  (`0x81`, `0x82`, `0x3E`), and `0x10` only as `10 81`, the standard session.
  The code can't put the ECU into programming mode.
- **Blocked:** everything else, including `0x11` reset, `0x14` clear codes,
  `0x2E`/`0x3B`/`0x3D` writes, `0x2F`/`0x30` actuator control, `0x31` routines,
  and `0x34`/`0x36` flashing. `0x23` (read memory) is off until there's a reason for it.
- **Security access (`0x27`)** is recorded in `~/.ecu-reader/security_access_ledger.json`:
  - Before a key had worked, only one attempt was ever allowed. That attempt
    succeeded on 2026-12-03.
  - Now that the key is proven, the tools send one seed request and one key per
    connection, because the ECU needs that every time.
  - If the ECU ever rejects a key, security access to it is blocked for good.
  - The key comes only from the formula in `security.py`. Nothing guesses or retries.
- **Adapter commands** are limited to a fixed list. The keep-alive message and
  fast init are checked against the same rules. The code never sends a bare
  carriage return, because the adapter would repeat its last command.

## Code layout

The protocol and safety code is plain Python with no I/O. The ID table is JSON,
so a future mobile app can share it or port the logic.

| File | What it does |
|---|---|
| `ecureader/safety.py` | The allow-list and the security-access record. |
| `ecureader/kwp.py` | KWP2000 message format, error codes, and a read-only client. |
| `ecureader/elm.py` | OBDLink MX+ driver: serial port, allowed AT/ST commands, message format modes. |
| `ecureader/security.py` | The seed-to-key formula. |
| `ecureader/session.py` | Connect, unlock, reconnect. Used by live and scan. |
| `ecureader/ids.py`, `data/ktm690_ids.json` | The ID table and decoding. |
| `ecureader/live.py`, `scan.py`, `probe.py` | The three tools. |
| `ecureader/sim.py` | Simulated adapter and ECU, for tests and `--sim`. |

## Tests

```bash
.venv/bin/python -m pytest -q
```
