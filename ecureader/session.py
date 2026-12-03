"""A ready-to-read connection to the KTM 690 EFI ECU, with automatic
reconnect + unlock. Shared by the live readout and the scanner.

Known on Kev's 2008 690 (confirmed 2026-12-03): ECU 0xD5, tester 0xF5,
fast init at 10,400 baud, key bytes DA 8F, frames with a separate length
byte (header 80, the STN inserts the length), SecurityAccess 27 03 / 27 04
needed before 0x22 reads.
"""

from __future__ import annotations

import time
from pathlib import Path
from typing import Callable

from .elm import AdapterError, ElmAdapter, SerialTransport
from .kwp import KwpClient, KwpError, NegativeResponse
from .safety import SafetyPolicy, SafetyViolation, SecurityLedger
from .security import ktm_keihin_key


def unlock(kwp: KwpClient, policy: SafetyPolicy, say: Callable[[str], None], result: dict | None = None) -> bool:
    """One SecurityAccess exchange (seed, then the formula key). The ledger
    enforces: one per connection once the key is proven, and a permanent
    block if the ECU ever rejects it."""
    result = result if result is not None else {}
    ecu = kwp.adapter.ecu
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
        say(f"Sending key 27 04 {key.hex(' ')}")
        try:
            kwp._do(bytes([0x27, 0x04]) + key, retries=1)
        except (NegativeResponse, KwpError, AdapterError) as e:
            policy.ledger.record_result(ecu, False, str(e))
            raise
        policy.ledger.record_result(ecu, True)
        say("Security access GRANTED.")
        result["security"] = "granted"
        return True
    except (NegativeResponse, KwpError, AdapterError, SafetyViolation, ValueError) as e:
        say(f"Security access failed: {e}.")
        result["security"] = f"failed: {e}"
        return False
    finally:
        policy.allow_security_access = False


class Session:
    def __init__(
        self,
        transport,
        log: Callable[[str], None],
        say: Callable[[str], None] = print,
        ecu: int = 0xD5,
        tester: int = 0xF5,
        ledger: SecurityLedger | None = None,
    ) -> None:
        self.policy = SafetyPolicy(ledger=ledger or SecurityLedger())
        self.adapter = ElmAdapter(transport, self.policy, log=log, tester=tester)
        self.kwp = KwpClient(self.adapter)
        self.ecu = ecu
        self.say = say
        self.info: dict = {}
        self.reconnects = -1
        self._last_connect = 0.0

    @classmethod
    def open(cls, port: str | None, sim: bool, log, say=print, ledger_path: str | None = None):
        if sim:
            from .sim import SimTransport
            t = SimTransport(ecu=0xD5, long_form_only=True, require_security=True)
        else:
            from .probe import find_port
            port = port or find_port()
            if not port:
                raise AdapterError("No OBDLink port found. Pair the MX+ first, or pass --port.")
            t = SerialTransport(port)
        if not ledger_path and sim:  # never let a simulated run touch the real bike's ledger
            ledger_path = str(Path.home() / ".ecu-reader" / "sim_ledger.json")
        ledger = SecurityLedger(Path(ledger_path)) if ledger_path else None
        s = cls(t, log, say, ledger=ledger)
        s.info = s.adapter.setup()
        if not (s.info.get("elm") or s.info.get("stn")):
            raise AdapterError("The adapter isn't answering (asleep, or held by another device).")
        s.connect()
        return s

    def connect(self) -> None:
        # Never reconnect faster than every 2 s.
        wait = 2.0 - (time.monotonic() - self._last_connect)
        if wait > 0:
            time.sleep(wait)
        self._last_connect = time.monotonic()
        self.reconnects += 1
        for _ in range(3):
            self.adapter.set_target(self.ecu)
            if self.adapter.fast_init():
                break
            time.sleep(0.5)
        else:
            raise AdapterError(f"ECU 0x{self.ecu:02X} did not answer fast init")
        self.adapter.set_mode("lenbyte")
        if not unlock(self.kwp, self.policy, self.say):
            raise SafetyViolation("Could not unlock the ECU; stopping.")

    def read(self, ident: int) -> bytes:
        """0x22 read; reconnects once if the session has dropped."""
        try:
            return self.kwp.read_common_id(ident)
        except NegativeResponse as e:
            if e.nrc != 0x33:
                raise
        except (KwpError, AdapterError) as e:
            if "No response" not in str(e) and not isinstance(e, AdapterError):
                raise
        self.say("Connection dropped; reconnecting...")
        self.connect()
        return self.kwp.read_common_id(ident)

    def close(self) -> None:
        try:
            self.kwp.stop_communication()
        except Exception:
            pass
        try:
            self.adapter.close()
        except Exception:
            pass
