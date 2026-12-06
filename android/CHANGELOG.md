# Changelog: 690 Logger (Android)

Newest first. Each build sent for testing gets the next number. It shows at the bottom of Settings.
Versions 0.1 to 0.3 were numbered after the fact.

## 0.5 (2026-12-06)

### Fixed
- **Sensors page values now update live.** Before, values on the Sensors page didn't redraw as new readings came in, so twisting the grip seemed to do nothing until you went back to Live. Each row now refreshes about 4 times a second.
- **"No data" warnings can now appear.** The screens only redrew when a reading arrived, so when data stopped, the screen froze too and the warning from 0.4 never showed. The screens now redraw at least once a second.

### New
- **Side stand, clutch and neutral confirmed on the bike** from Kev's routines on 2026-12-06. They're listed under "Confirmed on the bike" and show the switch position as a word:

  | ID | What | Shows |
  |---|---|---|
  | 0x0042 | Side stand switch | UP / DOWN |
  | 0x0021 | Side stand switch voltage | 2.52 V up, 5.00 V down (KTM spec: 2–3 V up, 4–5 V down) |
  | 0x0041 | Clutch switch | RELEASED / PULLED |
  | 0x0040 | Neutral switch | NEUTRAL / IN GEAR |

  They're off for logging by default. Turn them on in Log setup to see them on the Live page. The Python tools see them too.
- The ID table (`ecureader/data/ktm690_ids.json`) can give a switch a `states` map, such as `{"0": "up", "255": "down"}`. The Python tools ignore this field.

## 0.4 (2026-12-06)

### Fixed
- **Live readings seemed to stop after running a test routine.** When a routine or scan ended, the app switched to "Read every sensor" and stayed there. It then cycled through all 42 IDs, so each value on the Live page only changed every few seconds. Now a routine puts things back the way they were before it started, and every new logging session starts in normal mode. The connection itself was fine.

### New
- **"No data" warnings.** If the connection is up but nothing has come back for 3 s, the status line on the Live and Sensors pages turns red and says "No data for N s".
- A reading on the Live page greys out and shows "no data N s" when that sensor hasn't been read for 5 s.
- A banner on the Live page shows when the Sensors page is controlling what gets read. Its "Read my sensors" button switches back.
- Version numbers start here. The version shows at the bottom of Settings.

## 0.3 (2026-12-04)

- New **Sensors** page for working out which ECU value is which sensor:
  - Every known ID with its live value, raw bytes, min and max, marked confirmed or guess.
  - A "Read every sensor" switch.
  - Eight guided test routines: throttle grip, side stand, clutch, neutral, tip-over, map switch, kill switch, and engine off vs idling.
  - An ID scan from 0x0000 to 0x01FF.
  - Saved results you can share.
- The old sensor picker is now called **Log setup**.
- Full notes: [docs/release-notes-0.3.md](../docs/release-notes-0.3.md).

## 0.2 (2026-12-03)

Fixes from the first emulator runs:
- Pinch-zoom in the log viewer keeps working across redraws.
- Share files are built off the main thread.
- Dashboard values redraw properly.
- The viewer text is no longer black on dark.
- Axis labels are no longer clipped, and "-0s" no longer appears.
- The RPM-drop flag no longer fires when you just roll off the throttle.
- The wide CSV export's first row has the right time.

## 0.1 (2026-12-03)

First Android build:
- Connects to the OBDLink MX+ over Bluetooth, using the protocol proven in the Python tools:
  - fast init
  - ECU 0xD5
  - one security key per connection, and never again after a rejection
- **Read-only.** Only read requests are allowed through, and unit tests check that.
- A Live dashboard with tiles and scrolling graphs (APAD and THAD overlaid, plus RPM).
- Logging carries on with the screen off, with Marker and Stop buttons in the notification.
- Automatic reconnect.
- Saved sessions with CSV export and share.
- A zoomable log viewer with flags for:
  - TPS dropouts and spikes
  - APAD vs THAD disagreement
  - RPM drops
- A demo mode with a simulated ECU, for trying the app without the bike.
