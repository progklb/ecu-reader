"""ELM327 / STN (OBDLink MX+) adapter for KWP2000 over K-line.

The only way bytes reach the bike is `ElmAdapter.request()`, which runs every
payload through the SafetyPolicy first. AT/ST commands are limited to a fixed
allow-list, and the two that put bytes on the K-line by themselves (ATWM
wake-up message, ATFI StartCommunication) are checked too.
"""

from __future__ import annotations

import re
import time
from typing import Callable, Protocol

from .kwp import Frame, KwpError, parse_frame
from .safety import SafetyPolicy, SafetyViolation


class Transport(Protocol):
    def write(self, data: bytes) -> None: ...
    def read_until_prompt(self, timeout: float) -> str: ...
    def close(self) -> None: ...


class SerialTransport:
    """Bluetooth SPP serial port on macOS (e.g. /dev/cu.OBDLinkMXp-STN-SPP)."""

    def __init__(self, port: str, baud: int = 115200) -> None:
        import serial  # pyserial

        self._s = serial.Serial(port, baud, timeout=0.05)
        # On macOS the port opens instantly but the Bluetooth link takes a
        # moment; bytes written before it is up are lost. Wait until the
        # adapter answers ATI (up to ~8 s). Never send a bare CR: an ELM
        # repeats its last command on CR, which could be a bus request.
        for _ in range(8):
            time.sleep(1.0)
            self._s.reset_input_buffer()
            self._s.write(b"ATI\r")
            end = time.monotonic() + 0.5
            got = b""
            while time.monotonic() < end and b">" not in got:
                got += self._s.read(64)
            if b">" in got:
                break

    def write(self, data: bytes) -> None:
        self._s.reset_input_buffer()
        self._s.write(data)
        self._s.flush()

    def read_until_prompt(self, timeout: float) -> str:
        buf = bytearray()
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            chunk = self._s.read(256)
            if chunk:
                buf += chunk
                if buf.rstrip().endswith(b">"):
                    break
        return buf.decode("ascii", "replace")

    def close(self) -> None:
        self._s.close()


# Exact AT/ST commands the probe may send. Anything else is refused.
_AT_ALLOWED = [
    r"ATZ", r"ATE0", r"ATL0", r"ATS1", r"ATH1", r"ATI", r"ATRV", r"ATDP",
    r"STI", r"STDI", r"ATSP5", r"ATIB10", r"ATKW0", r"ATKW", r"ATAT1", r"ATPC",
    r"ATST[0-9A-F]{2}", r"ATSW[0-9A-F]{2}",
    r"ATSH8[0-3][0-9A-F]{4}",     # format + target + source
    r"ATWM8[0-9A-F]{5,}",         # wake-up message, payload checked below
    r"ATFI",                      # fast init + StartCommunication (0x81)
]
_AT_RE = re.compile("^(?:" + "|".join(_AT_ALLOWED) + ")$")
_HEX_LINE = re.compile(r"^[0-9A-F]{2}( [0-9A-F]{2})*$")

ADAPTER_ERRORS = (
    "NO DATA", "?", "UNABLE TO CONNECT", "BUS INIT", "BUS ERROR", "STOPPED",
    "DATA ERROR", "FB ERROR", "BUFFER FULL", "LV RESET", "ERR",
)


class AdapterError(Exception):
    pass


class ElmAdapter:
    def __init__(
        self,
        transport: Transport,
        policy: SafetyPolicy,
        log: Callable[[str], None] = print,
        tester: int = 0xF1,
    ) -> None:
        self.t = transport
        self.policy = policy
        self.log = log
        self.tester = tester
        self.ecu: int | None = None
        # How request frames are formatted on the wire:
        #   "fmt"         header 81, length in the format byte (most KWP ECUs)
        #   "lenbyte"     header 80, adapter inserts the length byte itself
        #   "lenbyte_tx"  header 80, we send the length byte as the first data byte
        # The 2008 690 answers fast init with key bytes DA 8F, which says it only
        # accepts the separate length byte form (a Motoro capture shows 80 D5 F5 02 27 03).
        self.mode = "fmt"

    # --- low level -----------------------------------------------------
    def _send_line(self, line: str, timeout: float) -> list[str]:
        self.log(f"TX {line}")
        self.t.write((line + "\r").encode("ascii"))
        raw = self.t.read_until_prompt(timeout)
        lines = [l.strip() for l in raw.replace("\n", "\r").split("\r")]
        lines = [l for l in lines if l and l != ">" and l != line]
        lines = [l.rstrip(">").strip() for l in lines]
        for l in lines:
            self.log(f"RX {l}")
        return [l for l in lines if l]

    def at(self, cmd: str, timeout: float = 2.0) -> list[str]:
        norm = cmd.replace(" ", "").upper()
        if not _AT_RE.match(norm):
            raise SafetyViolation(f"Adapter command {cmd!r} is not on the allow-list")
        if norm.startswith("ATWM"):
            wm = bytes.fromhex(norm[4:])
            if len(wm) < 4:
                raise SafetyViolation("Wake-up message too short")
            # format, target, source, [length], payload — payload must be allowed too
            body = wm[4:] if (wm[0] & 0x3F) == 0 else wm[3:]
            self.policy.check(wm[1], body)
        if norm == "ATFI":
            if self.ecu is None:
                raise AdapterError("Set a target with set_target() before fast init")
            self.policy.check(self.ecu, b"\x81")
        return self._send_line(cmd, timeout)

    # --- setup -----------------------------------------------------------
    def setup(self) -> dict:
        info: dict = {}
        self.at("ATZ", timeout=3.0)
        time.sleep(0.5)
        for c in ("ATE0", "ATL0", "ATS1", "ATH1", "ATAT1"):
            self.at(c)
        info["elm"] = " ".join(self.at("ATI"))
        info["stn"] = " ".join(self.at("STI"))
        info["adapter_volts"] = " ".join(self.at("ATRV"))
        self.at("ATSP5")    # ISO 14230-4 KWP, fast init
        self.at("ATIB10")   # 10,400 baud
        self.at("ATKW0")    # don't reject the ECU for unusual key bytes
        return info

    def set_target(self, ecu: int, tester: int | None = None, keepalive_ms: int = 300) -> None:
        """Header for fast init (StartCommunication always uses 81 tt ss 81)."""
        if tester is not None:
            self.tester = tester
        self.ecu = ecu
        self.mode = "fmt"
        self.at(f"ATSH 81 {ecu:02X} {self.tester:02X}")
        # Keep-alive: TesterPresent 3E 01 to this ECU, sent by the adapter when idle.
        self.at(f"ATWM 82 {ecu:02X} {self.tester:02X} 3E 01")
        self.at(f"ATSW {max(1, min(0xFF, keepalive_ms // 20)):02X}")

    def set_mode(self, mode: str) -> None:
        """Switch request framing after a successful init (see self.mode)."""
        assert self.ecu is not None
        if mode == "fmt":
            self.at(f"ATSH 81 {self.ecu:02X} {self.tester:02X}")
            self.at(f"ATWM 82 {self.ecu:02X} {self.tester:02X} 3E 01")
        elif mode in ("lenbyte", "lenbyte_tx"):
            self.at(f"ATSH 80 {self.ecu:02X} {self.tester:02X}")
            self.at(f"ATWM 80 {self.ecu:02X} {self.tester:02X} 02 3E 01")
        else:
            raise ValueError(mode)
        self.mode = mode

    def keywords(self) -> str:
        return " ".join(self.at("ATKW"))

    def fast_init(self) -> bool:
        lines = self.at("ATFI", timeout=5.0)
        text = " ".join(lines).upper()
        ok = "OK" in text and "ERROR" not in text
        if ok:
            self.policy.ledger.new_connection(self.ecu)
        return ok

    def close(self) -> None:
        try:
            self.at("ATPC")
        finally:
            self.t.close()

    # --- requests ----------------------------------------------------------
    def request(self, payload: bytes, timeout: float = 2.0) -> list[Frame]:
        if self.ecu is None:
            raise AdapterError("No target ECU set")
        self.policy.check(self.ecu, payload)  # the choke point
        if len(payload) > 0x3F:
            raise AdapterError("Request too long")
        wire = bytes([len(payload)]) + payload if self.mode == "lenbyte_tx" else payload
        lines = self._send_line(wire.hex(" ").upper(), timeout)
        frames: list[Frame] = []
        for l in lines:
            up = l.upper()
            if any(up.startswith(e) for e in ADAPTER_ERRORS):
                if up.startswith("NO DATA"):
                    return []
                raise AdapterError(l)
            if not _HEX_LINE.match(up):
                continue
            try:
                f = parse_frame(bytes.fromhex(up))
            except KwpError as e:
                self.log(f"!! {e}")
                continue
            if f.source is not None and f.source != self.ecu:
                self.log(f"!! ignoring frame from 0x{f.source:02X}")
                continue
            if f.checksum_ok is False:
                self.log("!! bad checksum, ignoring frame")
                continue
            frames.append(f)
        return frames
