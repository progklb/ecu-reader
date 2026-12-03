"""Live readout in the terminal until you quit (q or Ctrl-C).

    python -m ecureader.live              # real bike, auto-detects the MX+
    python -m ecureader.live --sim        # simulated ECU
    python -m ecureader.live --all        # every ID in the table, not just the main ones

Every reading is also written to logs/live-<time>.csv.
"""

from __future__ import annotations

import argparse
import contextlib
import csv
import os
import sys
import time
from datetime import datetime
from pathlib import Path

from .elm import AdapterError
from .ids import load_ids
from .kwp import KwpError, NegativeResponse
from .safety import SafetyViolation
from .session import Session


@contextlib.contextmanager
def keypress():
    """Yields a function returning a pressed key or None (non-blocking)."""
    if os.name == "nt":
        import msvcrt
        yield lambda: msvcrt.getwch() if msvcrt.kbhit() else None
        return
    import select
    import termios
    import tty
    if not sys.stdin.isatty():
        yield lambda: None
        return
    fd = sys.stdin.fileno()
    old = termios.tcgetattr(fd)
    try:
        tty.setcbreak(fd)
        yield lambda: sys.stdin.read(1) if select.select([sys.stdin], [], [], 0)[0] else None
    finally:
        termios.tcsetattr(fd, termios.TCSADRAIN, old)


def main(argv: list[str] | None = None) -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--port")
    ap.add_argument("--sim", action="store_true")
    ap.add_argument("--all", action="store_true", help="poll every ID in the table")
    ap.add_argument("--only", help="comma-separated labels, e.g. THAD,NE (faster refresh)")
    ap.add_argument("--log-dir", default="logs")
    ap.add_argument("--ledger")
    ap.add_argument("--seconds", type=float, default=0, help="stop after N seconds (0 = until you quit)")
    args = ap.parse_args(argv)

    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    log_dir = Path(args.log_dir)
    log_dir.mkdir(parents=True, exist_ok=True)
    logf = (log_dir / f"live-{stamp}.log").open("w")
    log = lambda m: (logf.write(f"{time.monotonic():10.3f} {m}\n"), logf.flush())
    msgs: list[str] = []

    def say(m: str) -> None:
        log(f"## {m}")
        msgs.append(m)
        del msgs[:-3]
        if not started:
            print(m)

    started = False
    print("Connecting...")
    try:
        sess = Session.open(args.port, args.sim, log, say, args.ledger)
    except (AdapterError, SafetyViolation, KwpError) as e:
        print(f"Could not start: {e}")
        return

    ids = [d for d in load_ids() if args.all or d.live]
    if args.only:
        want = {x.strip().upper() for x in args.only.split(",")}
        ids = [d for d in load_ids() if d.label.upper() in want or d.key.upper() in want]
    state = {d.key: {"val": None, "raw": "", "min": None, "max": None, "err": "", "fails": 0} for d in ids}
    csv_path = log_dir / f"live-{stamp}.csv"
    cf = csv_path.open("w", newline="")
    w = csv.writer(cf)
    w.writerow(["t"] + [f"{d.label} ({d.unit})" for d in ids])

    t0 = time.monotonic()
    reads = 0
    started = True
    sys.stdout.write("\x1b[2J")
    try:
        with keypress() as key:
            while True:
                row = [f"{time.monotonic() - t0:.2f}"]
                for d in ids:
                    st = state[d.key]
                    if st["fails"] >= 2:  # not supported: stop asking
                        row.append("")
                        continue
                    try:
                        raw = sess.read(d.ident)
                        v = d.decode(raw)
                        st.update(val=v, raw=raw.hex(" "), err="")
                        st["min"] = v if st["min"] is None else min(st["min"], v)
                        st["max"] = v if st["max"] is None else max(st["max"], v)
                        row.append(f"{v:.4g}")
                        reads += 1
                    except NegativeResponse as e:
                        st["err"] = f"not available ({e})" if e.nrc == 0x31 else str(e)
                        st["fails"] += e.nrc == 0x31
                        row.append("")
                    except (KwpError, AdapterError) as e:
                        st["err"] = str(e)
                        row.append("")
                    k = key()
                    if k and k.lower() == "q":
                        raise KeyboardInterrupt
                w.writerow(row)
                cf.flush()
                el = time.monotonic() - t0
                out = ["\x1b[H", f"KTM 690 live   {el:6.1f} s   {reads / el if el else 0:4.1f} reads/s"
                       f"   reconnects {sess.reconnects}   (q or Ctrl-C to quit)\x1b[K", "\x1b[K"]
                out.append(f"{'':2}{'Label':8} {'Value':>10} {'Unit':5} {'Min':>9} {'Max':>9}  {'Raw':8} Status\x1b[K")
                for d in ids:
                    st = state[d.key]
                    mark = "confirmed" if d.confirmed else "guess"
                    if st["err"] and st["val"] is None:
                        out.append(f"  {d.label:8} {'-':>10} {d.unit:5} {'':>9} {'':>9}  {'':8} {st['err']}\x1b[K")
                        continue
                    fmt = lambda x: "" if x is None else f"{x:9.4g}"
                    out.append(f"  {d.label:8} {fmt(st['val']):>10} {d.unit:5} {fmt(st['min'])} {fmt(st['max'])}"
                               f"  {st['raw']:8} {mark}\x1b[K")
                out.append("\x1b[K")
                out += [f"  {m}\x1b[K" for m in msgs]
                out.append(f"  Logging to {csv_path}\x1b[K\x1b[J")
                sys.stdout.write("\n".join(out))
                sys.stdout.flush()
                if args.seconds and el >= args.seconds:
                    break
    except KeyboardInterrupt:
        pass
    except SafetyViolation as e:
        print(f"\nSAFETY STOP: {e}")
    finally:
        sess.close()
        cf.close()
        logf.close()
        print(f"\n\nStopped. Data saved to {csv_path}")


if __name__ == "__main__":
    main()
