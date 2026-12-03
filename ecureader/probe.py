"""Read-only probe for the 2008 KTM 690 Keihin ECU via an OBDLink MX+.

    python -m ecureader.probe --sim            # dry run against a fake ECU
    python -m ecureader.probe                  # real run, auto-detects the MX+ port
    python -m ecureader.probe --port /dev/cu.OBDLinkMXp-STN-SPP

Only read / session / keep-alive services can be sent (see safety.py).
"""

from __future__ import annotations

import argparse
import glob
import json
import sys
import time
from datetime import datetime
from pathlib import Path

from .elm import AdapterError, ElmAdapter, SerialTransport
from .ids import ecu_candidates, load_ids
from .kwp import KwpClient, KwpError, NegativeResponse
from .safety import SafetyPolicy, SafetyViolation, SecurityLedger


def find_port() -> str | None:
    """macOS: /dev/cu.OBDLink*. Windows/Linux: a port whose description names
    OBDLink. Windows makes two Bluetooth COM ports; the "Outgoing" one is right."""
    pats = ["/dev/cu.OBDLink*", "/dev/cu.*STN*", "/dev/cu.*OBD*"]
    for p in pats:
        hits = sorted(glob.glob(p))
        if hits:
            return hits[0]
    try:
        from serial.tools import list_ports
        ports = list(list_ports.comports())
    except Exception:
        return None
    for p in ports:
        text = f"{p.description} {p.hwid}".upper()
        if "OBDLINK" in text or "STN" in text:
            return p.device
    if ports:
        print("Serial ports found (pass the right one with --port, e.g. --port COM5):")
        for p in ports:
            print(f"  {p.device}: {p.description}")
    return None


def parse_volts(text: str) -> float | None:
    try:
        return float(text.strip().rstrip("Vv"))
    except ValueError:
        return None


def security_attempt(kwp, policy, say, result) -> bool:
    """The single allowed SecurityAccess attempt. Returns True if unlocked."""
    from .security import ktm_keihin_key
    policy.allow_security_access = True
    try:
        rsp = kwp._do(bytes([0x27, 0x03]), retries=1)  # 67 03 XX YY -> [03, XX, YY]
        seed = rsp[1:]
        result["seed"] = seed.hex(" ")
        say(f"Seed (27 03) -> {seed.hex(' ')}")
        if seed and not any(seed):
            say("Seed is zero: the ECU is already unlocked.")
            return True
        key = ktm_keihin_key(seed)
        result["key_sent"] = key.hex(" ")
        say(f"Sending key 27 04 {key.hex(' ')} (the one attempt)")
        kwp._do(bytes([0x27, 0x04]) + key, retries=1)
        say("Security access GRANTED.")
        result["security"] = "granted"
        return True
    except (NegativeResponse, KwpError, AdapterError, SafetyViolation, ValueError) as e:
        say(f"Security access failed: {e}. No further attempts will be made.")
        result["security"] = f"failed: {e}"
        return False
    finally:
        policy.allow_security_access = False


def run(argv: list[str] | None = None, transport=None) -> dict:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--port", help="serial port of the MX+ (default: auto-detect)")
    ap.add_argument("--sim", action="store_true", help="use the simulated adapter + ECU")
    ap.add_argument("--ecu", help="only try this ECU address, e.g. 0x12")
    ap.add_argument("--watch", type=float, default=0, help="after probing, poll the values for N seconds")
    ap.add_argument("--security-attempt", action="store_true",
                    help="if the ECU demands security access, make the ONE allowed attempt: request the seed (27 03), "
                         "send the key from the posted formula (27 04) once, then read. Recorded in the ledger; never repeated.")
    ap.add_argument("--log-dir", default="logs")
    ap.add_argument("--ledger", help="security-access ledger path (default ~/.ecu-reader/...)")
    args = ap.parse_args(argv)

    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    log_dir = Path(args.log_dir)
    log_dir.mkdir(parents=True, exist_ok=True)
    log_path = log_dir / f"probe-{stamp}{'-sim' if args.sim else ''}.log"
    logf = log_path.open("w")

    def log(msg: str) -> None:
        line = f"{time.monotonic():10.3f} {msg}"
        logf.write(line + "\n")
        logf.flush()

    def say(msg: str) -> None:
        print(msg)
        log(f"## {msg}")

    result: dict = {"started": stamp, "sim": args.sim, "log": str(log_path)}

    if transport is None:
        if args.sim:
            from .sim import SimTransport
            transport = SimTransport()
        else:
            port = args.port or find_port()
            if not port:
                say("No OBDLink port found under /dev/cu.*. Pair the MX+ in Bluetooth settings first, or pass --port.")
                result["error"] = "no port"
                return result
            say(f"Opening {port}")
            transport = SerialTransport(port)

    ledger = SecurityLedger(Path(args.ledger)) if args.ledger else SecurityLedger()
    policy = SafetyPolicy(ledger=ledger)
    adapter = ElmAdapter(transport, policy, log=log)
    kwp = KwpClient(adapter)

    try:
        info = adapter.setup()
        result["adapter"] = info
        if not (info.get("elm") or info.get("stn")):
            say("The adapter isn't answering. It may be asleep or the Bluetooth link dropped: "
                "check the MX+ light, ignition on, then unplug and replug it and try again.")
            result["error"] = "adapter silent"
            return result
        say(f"Adapter: {info.get('stn') or info.get('elm')}")
        volts = parse_volts(info.get("adapter_volts", ""))
        say(f"Voltage seen by adapter on OBD pin 16: {info.get('adapter_volts')}")
        if volts is not None and volts < 9.0:
            say("Under 9 V: the adapter is not getting battery power through the cable. "
                "Stop and check the cable pinout and that the ignition is on.")
            result["error"] = "low adapter voltage"
            return result

        cands = ecu_candidates()
        if args.ecu:
            e = int(args.ecu, 16)
            cands = [c for c in cands if c[0] == e] or [(e, 0xF1)]

        ecu = None
        for addr, tester in cands:
            say(f"Fast init to ECU 0x{addr:02X} (tester 0x{tester:02X}) at 10,400 baud...")
            adapter.set_target(addr, tester)
            if adapter.fast_init():
                ecu = addr
                say(f"  ECU 0x{addr:02X} answered StartCommunication.")
                break
            say("  no answer.")
            time.sleep(0.5)  # idle time before the next init attempt
        result["ecu"] = f"0x{ecu:02X}" if ecu is not None else None
        if ecu is None:
            say("No ECU answered. Check the K-line wire, ignition on, kill switch on run.")
            return result

        kw = adapter.keywords()
        result["keywords"] = kw
        say(f"Key bytes from the ECU: {kw}")

        tester = adapter.tester
        mode = None
        for n, m in enumerate(("lenbyte", "lenbyte_tx", "fmt")):
            if n:
                time.sleep(0.5)
                adapter.set_target(ecu, tester)
                if not adapter.fast_init():
                    say(f"  re-init for framing '{m}' failed")
                    continue
            adapter.set_mode(m)
            frames = adapter.request(bytes([0x1A, 0x80]))
            say(f"Framing '{m}': {'ECU answered' if frames else 'no answer'}")
            if frames:
                mode = m
                break
        result["framing"] = mode
        if mode is None:
            say("The ECU accepted fast init but ignored requests in every framing tried.")
            return result

        try:
            ident = kwp.read_ecu_id(0x80)
            result["ecu_id"] = ident.hex(" ")
            say(f"ECU identification (1A 80): {ident.hex(' ')}  {ident.decode('ascii', 'replace')!r}")
        except (KwpError, AdapterError) as e:
            result["ecu_id"] = f"error: {e}"
            say(f"ECU identification (1A 80): {e}")

        ids = load_ids()
        security_tried = False
        while True:
          readings = {}
          session_tried = False
          needs_security = False
          i = 0
          while i < len(ids):
              d = ids[i]
              try:
                  raw = kwp.read_common_id(d.ident)
                  val = d.decode(raw)
                  ok = d.plausible(val)
                  readings[d.key] = {"id": f"0x{d.ident:04X}", "raw": raw.hex(" "), "value": val,
                                     "unit": d.unit, "plausible_parked": ok}
                  flag = {True: "looks plausible", False: "NOT plausible", None: ""}[ok]
                  say(f"  {d.label:8} 22 {d.ident >> 8:02X} {d.ident & 0xFF:02X} -> raw [{raw.hex(' ')}] "
                      f"= {val:g} {d.unit}  {flag}")
              except NegativeResponse as e:
                  if e.nrc == 0x33:
                      needs_security = True
                      say(f"  {d.label:8} -> {e}. The ECU wants security access before reads.")
                      break
                  if e.nrc in (0x80, 0x22) and not session_tried:
                      session_tried = True
                      say(f"  {d.label:8} -> {e}. Trying standard diagnostic session (10 81) once.")
                      try:
                          kwp.start_standard_session()
                          continue  # retry this ID
                      except (KwpError, AdapterError) as e2:
                          say(f"  10 81 -> {e2}")
                  readings[d.key] = {"id": f"0x{d.ident:04X}", "error": str(e)}
                  say(f"  {d.label:8} 22 {d.ident >> 8:02X} {d.ident & 0xFF:02X} -> {e}")
              except (KwpError, AdapterError) as e:
                  readings[d.key] = {"id": f"0x{d.ident:04X}", "error": str(e)}
                  say(f"  {d.label:8} 22 {d.ident >> 8:02X} {d.ident & 0xFF:02X} -> {e}")
              i += 1
          if needs_security and args.security_attempt and not security_tried:
              security_tried = True
              if security_attempt(kwp, policy, say, result):
                  continue  # unlocked: read everything again
          break
        result["readings"] = readings
        result["needs_security"] = needs_security

        if needs_security and not args.security_attempt:
            say("Stopped at security access. Nothing more was sent. "
                "Run again with --security-attempt to make the one allowed attempt.")

        if args.watch > 0 and not needs_security:
            say(f"Polling for {args.watch:g} s (Ctrl-C to stop)...")
            watch_ids = [d for d in ids if d.key in ("rpm", "coolant_c", "battery_v")]
            end = time.monotonic() + args.watch
            n = 0
            t0 = time.monotonic()
            while time.monotonic() < end:
                parts = []
                for d in watch_ids:
                    try:
                        parts.append(f"{d.key}={d.decode(kwp.read_common_id(d.ident)):g}")
                    except (KwpError, AdapterError) as e:
                        parts.append(f"{d.key}=ERR({e})")
                    n += 1
                say("  " + "  ".join(parts))
            result["poll_rate_per_s"] = round(n / (time.monotonic() - t0), 1)
            say(f"Approx. {result['poll_rate_per_s']} reads/s")

        try:
            kwp.stop_communication()
        except (KwpError, AdapterError):
            pass
    except SafetyViolation as e:
        say(f"SAFETY STOP: {e}")
        result["error"] = f"safety: {e}"
    except KeyboardInterrupt:
        say("Interrupted.")
    finally:
        try:
            adapter.close()
        except Exception:
            pass
        out = log_dir / f"probe-{stamp}{'-sim' if args.sim else ''}.json"
        out.write_text(json.dumps(result, indent=2, default=str))
        say(f"Saved {out} and {log_path}")
        logf.close()
    return result


def main() -> None:
    run(sys.argv[1:])


if __name__ == "__main__":
    main()
