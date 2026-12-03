"""Simulated OBDLink MX+ with a fake Keihin ECU behind it, for tests and dry
runs. Responses are invented to match the guessed table, not real data."""

from __future__ import annotations

from .kwp import build_frame


class SimTransport:
    def __init__(self, ecu: int = 0x12, require_security: bool = False,
                 long_form_only: bool = False, elm_inserts_len: bool = True) -> None:
        """long_form_only: ECU behaves like the 2008 690 (key bytes DA 8F) and
        ignores any frame without a separate length byte.
        elm_inserts_len: whether the adapter adds the length byte for header 80."""
        self.ecu = ecu
        self.require_security = require_security
        self.long_form_only = long_form_only
        self.elm_inserts_len = elm_inserts_len
        self.hdr_fmt = 0x81
        self.unlocked = False
        self.accept_key = True
        self.target = None
        self.tester = 0xF1
        self.inited = False
        self.wire: list[bytes] = []  # every KWP payload that "reached the bike"
        self._out = ""
        self.values = {
            0x0100: bytes([0x00, 0x00]),  # rpm 0
            0x0009: bytes([0x3C]),        # 20 C
            0x0008: bytes([0x02, 0x80]),  # ~3.1 V
            0x0007: bytes([0x7E]),        # 12.6 V
            0x0006: bytes([0x02, 0x9A]),
            0x0000: bytes([0x00, 0x6A]),  # THAD 0.52 V
            0x0001: bytes([0x00, 0x00]),
            0x0011: bytes([0x00, 0x3B]),
            0x0003: bytes([0x03, 0xF0]),
            0x0150: bytes([0x00, 0x93]),  # pretend APAD 0.72 V
        }

    def _reply(self, payload: bytes) -> str:
        return build_frame(self.tester, self.ecu, payload, long_form=self.long_form_only).hex(" ").upper()

    def write(self, data: bytes) -> None:
        line = data.decode().strip()
        cmd = line.replace(" ", "").upper()
        out: list[str]
        if cmd.startswith("AT") or cmd.startswith("ST"):
            out = self._at(cmd)
        else:
            out = self._kwp(bytes.fromhex(line))
        self._out = "\r".join(out) + "\r\r>"

    def _at(self, cmd: str) -> list[str]:
        if cmd == "ATZ":
            return ["", "ELM327 v1.4b"]
        if cmd == "ATI":
            return ["ELM327 v1.4b"]
        if cmd == "STI":
            return ["STN2255 v5.10.3 (simulated)"]
        if cmd == "ATRV":
            return ["12.6V"]
        if cmd.startswith("ATSH"):
            h = bytes.fromhex(cmd[4:])
            if (h[1], h[2]) != (self.target, self.tester):
                self.inited = False
            self.hdr_fmt, self.target, self.tester = h[0], h[1], h[2]
            return ["OK"]
        if cmd == "ATKW":
            return ["1:DA 2:8F" if self.long_form_only else "1:E9 2:8F"]
        if cmd == "ATFI":
            if self.target == self.ecu and self.hdr_fmt == 0x81:
                self.wire.append(b"\x81")
                self.inited = True
                return ["BUS INIT: ...OK"]
            return ["BUS INIT: ...ERROR"]
        return ["OK"]

    def _kwp(self, line: bytes) -> list[str]:
        # What the ECU actually receives after the adapter frames it.
        if self.hdr_fmt & 0x3F:          # length in format byte
            long_form, p = False, line
        elif self.elm_inserts_len:       # header 80, adapter adds length byte
            long_form, p = True, line
        else:                            # header 80, line starts with our length byte
            long_form = True
            if not line or line[0] != len(line) - 1:
                return ["NO DATA"]       # garbled length: ECU waits, then ignores
            p = line[1:]
        self.wire.append(p)
        if self.target != self.ecu or not self.inited:
            return ["NO DATA"]
        if self.long_form_only and not long_form:
            return ["NO DATA"]
        sid = p[0]
        if sid == 0x22:
            if self.require_security and not self.unlocked:
                return [self._reply(bytes([0x7F, 0x22, 0x33]))]
            ident = (p[1] << 8) | p[2]
            if ident in self.values:
                return [self._reply(bytes([0x62, p[1], p[2]]) + self.values[ident])]
            return [self._reply(bytes([0x7F, 0x22, 0x31]))]
        if sid == 0x1A:
            return [self._reply(bytes([0x5A, p[1]]) + b"SIM690")]
        if sid == 0x10:
            return [self._reply(bytes([0x50, p[1]]))]
        if sid == 0x3E:
            return [self._reply(bytes([0x7E, 0x01]))]
        if sid == 0x82:
            self.inited = False
            return [self._reply(bytes([0xC2]))]
        if sid == 0x27:
            from .security import ktm_keihin_key
            if p[1] == 0x03:
                return [self._reply(bytes([0x67, 0x03, 0x12, 0x34]))]
            if p[1] == 0x04 and p[2:] == ktm_keihin_key(b"\x12\x34") and self.accept_key:
                self.unlocked = True
                return [self._reply(bytes([0x67, 0x04]))]
            return [self._reply(bytes([0x7F, 0x27, 0x35]))]
        return [self._reply(bytes([0x7F, sid, 0x11]))]

    def read_until_prompt(self, timeout: float) -> str:
        out, self._out = self._out, ""
        return out

    def close(self) -> None:
        pass
