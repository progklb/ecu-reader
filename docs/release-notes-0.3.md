# 0.3: Sensors tab for the Android app

The Android app gets a new **Sensors** tab for finding out which ECU value is which sensor, straight from the phone. It does the same job as the grip-twist test that found APAD and THAD on the Mac.

<p>
<img src="https://raw.githubusercontent.com/progklb/ecu-reader/main/docs/screenshots/01-sensors-tab.png" width="200">
<img src="https://raw.githubusercontent.com/progklb/ecu-reader/main/docs/screenshots/04-routine-step.png" width="200">
<img src="https://raw.githubusercontent.com/progklb/ecu-reader/main/docs/screenshots/06-routine-result.png" width="200">
<img src="https://raw.githubusercontent.com/progklb/ecu-reader/main/docs/screenshots/08-saved-results.png" width="200">
</p>

## What's new

- **Every sensor in one list.** Each known ID shows its live value, raw bytes, min and max, and whether it is confirmed on the bike or still a guess. The 42 IDs the bike answered in the scan are listed too, under "Not identified yet".
- **Read every sensor.** A switch that reads all 42 IDs (about 3 s per round) instead of only the ones picked for logging.
- **Guided test routines.** There are eight: throttle grip, side stand, clutch lever, neutral, tip-over sensor, map switch, kill switch, and engine off vs idling.
  - Each routine asks you to hold the bike in a few states and records every ID in each one.
  - It then lists the IDs that changed, switches that went back to their start value first. Slow drift, like coolant warming, is marked "drift?".
  - Each routine shows its safety note before it starts.
- **ID scan in the app.** It asks the ECU for every ID from 0x0000 to 0x01FF (about 2 minutes) and adds any new ones to the list.
- **Saved results to share.** Each routine and scan is saved as `.txt` and `.json` on the phone. Use Share or Share all to send them on, for example to upload to a chat.
- The old Sensors tab, where you pick what to log, is now called **Log setup**.
- Demo mode acts out every routine, so you can try the screens without the bike.

## Unchanged

- Still read-only. Routines and the scan only use service 0x22 reads, through the same safety layer and allow-list as before.

## Status

Tested on the Android emulator in demo mode only. The routines have not been run on the bike yet.

## More screenshots

[Routine confirm](https://raw.githubusercontent.com/progklb/ecu-reader/main/docs/screenshots/03-routine-confirm.png) ·
[Recording](https://raw.githubusercontent.com/progklb/ecu-reader/main/docs/screenshots/05-routine-recording.png) ·
[ID scan](https://raw.githubusercontent.com/progklb/ecu-reader/main/docs/screenshots/07-id-scan.png) ·
[Sensor list](https://raw.githubusercontent.com/progklb/ecu-reader/main/docs/screenshots/02-sensor-list.png)
