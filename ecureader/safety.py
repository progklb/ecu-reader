"""Safety layer: the single choke point every KWP2000 request passes through.

Promises made to the owner, enforced here:

* Only read services plus session / communication / keep-alive services may
  be sent. Everything else is refused before it reaches the adapter.
* 0x10 StartDiagnosticSession is limited to the standard session (0x81).
  Programming / development / adjustment sessions are refused.
* 0x23 ReadMemoryByAddress is refused unless explicitly unlocked (not yet
  justified for this bike).
* SecurityAccess (0x27): at most ONE attempt, ever, recorded in a ledger file
  on disk so a restart cannot be used to try again. Never brute force.
"""

from __future__ import annotations

import json
import os
import time
from dataclasses import dataclass, field
from pathlib import Path


class SafetyViolation(Exception):
    """Raised when a request would break one of the read-only promises."""


# Service IDs we will put on the wire.
READ_SERVICES = {
    0x18: "ReadDiagnosticTroubleCodesByStatus",
    0x1A: "ReadEcuIdentification",
    0x21: "ReadDataByLocalIdentifier",
    0x22: "ReadDataByCommonIdentifier",
}
SESSION_SERVICES = {
    0x10: "StartDiagnosticSession",
    0x3E: "TesterPresent",
    0x81: "StartCommunication",
    0x82: "StopCommunication",
}
OPTIONAL_SERVICES = {
    0x23: "ReadMemoryByAddress",  # off unless allow_read_memory=True
}
SECURITY_ACCESS = 0x27

# Explicitly named so the refusal message is clear. Anything not in the
# allow-lists is refused anyway; this list is documentation + tests.
KNOWN_DANGEROUS = {
    0x11: "EcuReset",
    0x14: "ClearDiagnosticInformation",
    0x2E: "WriteDataByCommonIdentifier",
    0x2F: "InputOutputControlByCommonIdentifier",
    0x30: "InputOutputControlByLocalIdentifier",
    0x31: "StartRoutineByLocalIdentifier",
    0x32: "StopRoutineByLocalIdentifier",
    0x34: "RequestDownload",
    0x35: "RequestUpload",
    0x36: "TransferData",
    0x37: "RequestTransferExit",
    0x3B: "WriteDataByLocalIdentifier",
    0x3D: "WriteMemoryByAddress",
}

STANDARD_SESSION = 0x81

DEFAULT_LEDGER = Path.home() / ".ecu-reader" / "security_access_ledger.json"


@dataclass
class SecurityLedger:
    """Persistent record of SecurityAccess attempts per ECU address.

    Before a key is proven: one attempt ever (one seed request, one key).
    After that key was accepted ("verified"): one seed request and one key per
    connection, which is what the ECU needs to unlock each time. Any failure
    at any point ("failed") blocks all SecurityAccess to that ECU for good.
    To reset, the owner must edit or delete the ledger file by hand.
    """

    path: Path = DEFAULT_LEDGER
    _data: dict = field(default_factory=dict, init=False)
    _conn: dict = field(default_factory=dict, init=False)  # per-connection counts

    def __post_init__(self) -> None:
        self.path = Path(self.path)
        if self.path.exists():
            self._data = json.loads(self.path.read_text())

    def _entry(self, ecu: int) -> dict:
        return self._data.setdefault(f"0x{ecu:02X}", {"seed_requests": 0, "key_sent": False})

    def new_connection(self, ecu: int) -> None:
        """Called after each successful fast init."""
        self._conn.pop(ecu, None)

    def check_and_record(self, ecu: int, sub: int) -> None:
        e = self._entry(ecu)
        if e.get("failed"):
            raise SafetyViolation(
                f"SecurityAccess to ECU 0x{ecu:02X} failed before ({e['failed']}); blocked for good "
                f"(ledger: {self.path})."
            )
        if e.get("verified"):
            c = self._conn.setdefault(ecu, {"seed": 0, "key": 0})
            k = "seed" if sub % 2 == 1 else "key"
            if c[k] >= 1:
                raise SafetyViolation(f"Only one SecurityAccess {k} per connection to ECU 0x{ecu:02X}.")
            c[k] += 1
            e["unlocks"] = e.get("unlocks", 0) + (k == "key")
            self._save()
            return
        if e["key_sent"]:
            raise SafetyViolation(
                f"SecurityAccess to ECU 0x{ecu:02X} already used its one attempt "
                f"(ledger: {self.path}). Refusing; no brute force."
            )
        if sub % 2 == 1:  # requestSeed
            if e["seed_requests"] >= 1:
                raise SafetyViolation(
                    f"Seed already requested from ECU 0x{ecu:02X} once; refusing a second request."
                )
            e["seed_requests"] += 1
        else:  # sendKey
            e["key_sent"] = True
            e["key_sent_at"] = time.strftime("%Y-%m-%dT%H:%M:%S")
        self._save()

    def record_result(self, ecu: int, granted: bool, detail: str = "") -> None:
        e = self._entry(ecu)
        if granted:
            e.setdefault("verified", time.strftime("%Y-%m-%dT%H:%M:%S"))
        else:
            e["failed"] = f"{time.strftime('%Y-%m-%dT%H:%M:%S')} {detail}".strip()
        self._save()

    def _save(self) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self._data, indent=2))
        os.replace(tmp, self.path)


class SafetyPolicy:
    def __init__(
        self,
        ledger: SecurityLedger | None = None,
        allow_read_memory: bool = False,
        allow_security_access: bool = False,
    ) -> None:
        self.ledger = ledger or SecurityLedger()
        self.allow_read_memory = allow_read_memory
        self.allow_security_access = allow_security_access

    def check(self, ecu: int, payload: bytes) -> None:
        """Raise SafetyViolation unless `payload` (SID + data) is permitted."""
        if not payload:
            raise SafetyViolation("Empty request")
        sid = payload[0]
        if sid in READ_SERVICES:
            return
        if sid == 0x10:
            if len(payload) != 2 or payload[1] != STANDARD_SESSION:
                raise SafetyViolation(
                    "StartDiagnosticSession is limited to the standard session (10 81)."
                )
            return
        if sid in (0x3E, 0x81, 0x82):
            return
        if sid == 0x23:
            if not self.allow_read_memory:
                raise SafetyViolation("ReadMemoryByAddress (0x23) is disabled until justified.")
            return
        if sid == SECURITY_ACCESS:
            if not self.allow_security_access:
                raise SafetyViolation("SecurityAccess (0x27) not enabled for this run.")
            if len(payload) < 2:
                raise SafetyViolation("Malformed SecurityAccess request.")
            self.ledger.check_and_record(ecu, payload[1])
            return
        name = KNOWN_DANGEROUS.get(sid, "not on the read-only allow-list")
        raise SafetyViolation(f"Service 0x{sid:02X} ({name}) is blocked.")
