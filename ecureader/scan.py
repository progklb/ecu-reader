"""Find data IDs on the ECU, and which ones move when you twist the grip.

    python -m ecureader.scan                       # which 0x22 IDs answer (0x0000-0x01FF)
    python -m ecureader.scan --range 0x0000-0x05FF
    python -m ecureader.scan --twist               # scan, then closed-vs-open grip comparison

Read-only: only 0x22 reads (plus the unlock). Results go to logs/scan-<time>.json.
"""

from __future__ import annotations

import argparse
import json
import time
from datetime import datetime
from pathlib import Path

from .elm import AdapterError
from .kwp import KwpError, NegativeResponse
from .safety import SafetyViolation
from .session import Session


def parse_ranges(text: str) -> list[int]:
    out: list[int] = []
    for part in text.split(","):
        a, _, b = part.partition("-")
        lo = int(a, 16)
        hi = int(b, 16) if b else lo
        out += range(lo, hi + 1)
    return out


def snapshot(sess: Session, ids: list[int], samples: int = 3) -> dict[int, list[int]]:
    vals: dict[int, list[int]] = {}
    for _ in range(samples):
        for i in ids:
            try:
                vals.setdefault(i, []).append(int.from_bytes(sess.read(i), "big"))
            except (KwpError, AdapterError):
                pass
    return vals


def main(argv: list[str] | None = None) -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--port")
    ap.add_argument("--sim", action="store_true")
    ap.add_argument("--range", default="0x0000-0x01FF", help="hex ranges, e.g. 0x0000-0x01FF,0x0500-0x050F")
    ap.add_argument("--twist", action="store_true", help="compare grip closed vs fully open")
    ap.add_argument("--log-dir", default="logs")
    ap.add_argument("--ledger")
    args = ap.parse_args(argv)

    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    log_dir = Path(args.log_dir)
    log_dir.mkdir(parents=True, exist_ok=True)
    logf = (log_dir / f"scan-{stamp}.log").open("w")
    log = lambda m: (logf.write(f"{time.monotonic():10.3f} {m}\n"), logf.flush())
    out_path = log_dir / f"scan-{stamp}.json"
    result: dict = {"started": stamp, "range": args.range}

    try:
        sess = Session.open(args.port, args.sim, log, print, args.ledger)
    except (AdapterError, SafetyViolation, KwpError) as e:
        print(f"Could not start: {e}")
        return
    try:
        ids = parse_ranges(args.range)
        print(f"Scanning {len(ids)} IDs (about {len(ids) * 0.22:.0f} s)...")
        found: dict[str, str] = {}
        t0 = time.monotonic()
        for n, i in enumerate(ids, 1):
            try:
                raw = sess.read(i)
                found[f"0x{i:04X}"] = raw.hex(" ")
                print(f"  0x{i:04X}: {raw.hex(' ')}")
            except NegativeResponse:
                pass
            except (KwpError, AdapterError) as e:
                log(f"0x{i:04X}: {e}")
            if n % 64 == 0:
                print(f"  ...{n}/{len(ids)} done, {len(found)} found, {time.monotonic() - t0:.0f} s")
        result["found"] = found
        print(f"{len(found)} IDs answered.")
        out_path.write_text(json.dumps(result, indent=2))

        if args.twist and found:
            live = [int(k, 16) for k in found]
            input("\nGrip CLOSED (let go of the throttle), engine off. Press Enter...")
            a = snapshot(sess, live)
            input("Now twist the grip FULLY OPEN and hold it. Press Enter (keep holding)...")
            b = snapshot(sess, live)
            print("You can let go now.\n")
            changed = []
            for i in live:
                va, vb = a.get(i, []), b.get(i, [])
                if not va or not vb:
                    continue
                noise = max(va) - min(va) + max(vb) - min(vb)
                delta = sum(vb) / len(vb) - sum(va) / len(va)
                if abs(delta) > max(2, 2 * noise):
                    changed.append((i, va, vb, delta))
            result["twist"] = {f"0x{i:04X}": {"closed": va, "open": vb} for i, va, vb, _ in changed}
            if changed:
                print("IDs that moved with the grip:")
                for i, va, vb, d in sorted(changed, key=lambda c: -abs(c[3])):
                    print(f"  0x{i:04X}: closed {va} -> open {vb}  "
                          f"(as 0-5 V: {sum(va)/len(va)*5/1023:.2f} V -> {sum(vb)/len(vb)*5/1023:.2f} V)")
            else:
                print("Nothing changed with the grip.")
            out_path.write_text(json.dumps(result, indent=2))
    except KeyboardInterrupt:
        print("\nInterrupted.")
    except SafetyViolation as e:
        print(f"SAFETY STOP: {e}")
    finally:
        sess.close()
        out_path.write_text(json.dumps(result, indent=2))
        logf.close()
        print(f"Saved {out_path}")


if __name__ == "__main__":
    main()
