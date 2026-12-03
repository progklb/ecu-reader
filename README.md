# ecu-reader

Read-only live data from the 2008 KTM 690 Enduro (Keihin ECU, KWP2000 over
K-line) through an OBDLink MX+ (STN chip, Bluetooth).

The protocol and safety code is plain Python with no I/O in `kwp.py`,
`safety.py` and `ids.py`; the ID table is JSON, so a later mobile app can share
it or port the logic directly.

| File | What it does |
|---|---|
| `ecureader/safety.py` | Allow-list of services. Everything else is refused before it reaches the adapter. |
| `ecureader/kwp.py` | KWP2000 framing, negative responses, read-only client. |
| `ecureader/elm.py` | OBDLink MX+ driver (AT/ST commands on a fixed allow-list). |
| `ecureader/data/ktm690_ids.json` | Guessed data IDs and scaling (from the KMSK16 table, unconfirmed on the 690). |
| `ecureader/sim.py` | Simulated adapter + ECU for tests and dry runs. |
| `ecureader/probe.py` | The first probe: connect, find the ECU, read RPM, coolant temp, battery voltage. |

## Safety rules enforced in code

- Allowed: `0x18`, `0x1A`, `0x21`, `0x22` (reads), `0x81`, `0x82`, `0x3E`, and
  `0x10` **only** as `10 81` (standard session).
- `0x23` ReadMemoryByAddress is off unless explicitly enabled (not justified yet).
- Everything else is blocked, including `0x11`, `0x14`, `0x2E`, `0x2F`, `0x30`,
  `0x31`, `0x34`, `0x36`, `0x3B`, `0x3D`.
- `0x27` SecurityAccess, tracked in `~/.ecu-reader/security_access_ledger.json`:
  before a key is proven, one attempt ever; once the ECU has accepted the key
  (done on 2026-12-03 for ECU 0xD5), one seed + one key per connection; if the
  ECU ever rejects a key, SecurityAccess to it is blocked for good. The key comes
  only from the formula in `security.py`; nothing guesses or retries.
- Adapter commands are limited to a fixed list; the keep-alive message and fast
  init are checked against the same policy.

## Bench checklist (do this with the bike parked)

1. **Check the cable with a multimeter before plugging the MX+ in.** Ignition on,
   probing the OBD-16 socket of the KTM adapter cable:
   - pin 16 to pin 4 (and pin 16 to pin 5): battery voltage, about 12.5 V
   - pin 7 (K-line) to pin 4: a steady voltage, typically 8 to 12 V (the line idles high)
   - no other pin above about 5 V
   - continuity pin 4 to pin 5 (the MX+ wants ground on both; bridge them if not)
   Posted mapping (unverified): KTM 1→16 (+12 V), 4→7 (K), 6→4 (GND), 2→6, 3→14, 5 n/c.
2. Bike on its stand, engine **off**, in neutral, kill switch on run, ignition on.
   A battery charger/maintainer is a good idea; the ignition-on drain adds up.
3. Pair the MX+ (press its button, then connect from System Settings → Bluetooth).
   `ls /dev/cu.*` should then show an OBDLink port.
4. Set up and dry run:
   ```bash
   cd /Users/Work/Repos/ecu-reader && source .venv/bin/activate
   python -m ecureader.probe --sim
   ```
5. Real run (engine off):
   ```bash
   python -m ecureader.probe
   ```
6. Optional, only with the engine running on the stand: `python -m ecureader.probe --watch 20`
7. If it reports the ECU wants security access, stop there. `--security-attempt`
   makes the one allowed attempt; only run that deliberately.
8. Send back the `.log` and `.json` files from `logs/`.

## Live readout and scanning (ECU 0xD5 on the 2008 690)

```bash
python -m ecureader.live                 # live table until you press q or Ctrl-C
python -m ecureader.live --only THAD,NE  # fewer values, faster refresh
python -m ecureader.scan --twist         # find IDs, then which move with the grip
```
Each run saves a CSV/JSON in `logs/`.

## Tests

```bash
.venv/bin/python -m pytest -q
```
