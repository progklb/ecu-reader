"""KWP2000 (ISO 14230) framing and a small client. No I/O here; the adapter
moves bytes. This module is pure so it can be ported or reused unchanged."""

from __future__ import annotations

from dataclasses import dataclass

NRC_NAMES = {
    0x10: "generalReject",
    0x11: "serviceNotSupported",
    0x12: "subFunctionNotSupported-invalidFormat",
    0x21: "busy-repeatRequest",
    0x22: "conditionsNotCorrect",
    0x31: "requestOutOfRange",
    0x33: "securityAccessDenied",
    0x35: "invalidKey",
    0x36: "exceedNumberOfAttempts",
    0x37: "requiredTimeDelayNotExpired",
    0x78: "requestCorrectlyReceived-responsePending",
    0x80: "serviceNotSupportedInActiveDiagnosticSession",
}


class KwpError(Exception):
    pass


@dataclass
class NegativeResponse(KwpError):
    sid: int
    nrc: int

    def __str__(self) -> str:
        return f"7F {self.sid:02X} {self.nrc:02X} ({NRC_NAMES.get(self.nrc, 'unknown')})"


@dataclass
class Frame:
    fmt: int
    target: int | None
    source: int | None
    data: bytes
    checksum_ok: bool | None  # None when the adapter did not show a checksum

    @property
    def is_negative(self) -> bool:
        return len(self.data) >= 3 and self.data[0] == 0x7F


def checksum(b: bytes) -> int:
    return sum(b) & 0xFF


def build_frame(target: int, source: int, payload: bytes, long_form: bool = False) -> bytes:
    """Full on-the-wire frame. Used by the simulator; the real adapter builds
    its own from ATSH."""
    if len(payload) <= 0x3F and not long_form:
        head = bytes([0x80 | len(payload), target, source])
    else:
        head = bytes([0x80, target, source, len(payload)])
    body = head + payload
    return body + bytes([checksum(body)])


def parse_frame(raw: bytes) -> Frame:
    """Parse one KWP frame as shown by an ELM/STN with headers on (ATH1)."""
    if len(raw) < 2:
        raise KwpError(f"Frame too short: {raw.hex(' ')}")
    fmt = raw[0]
    length = fmt & 0x3F
    has_addr = bool(fmt & 0x80)
    i = 1
    target = source = None
    if has_addr:
        if len(raw) < 3:
            raise KwpError(f"Frame too short for addresses: {raw.hex(' ')}")
        target, source = raw[1], raw[2]
        i = 3
    hidden_len = False
    if length == 0:
        if i < len(raw) and raw[i] == len(raw) - i - 2:
            length = raw[i]   # separate length byte, then data, then checksum
            i += 1
        elif i < len(raw) and raw[i] == len(raw) - i - 1:
            length = raw[i]   # length byte, data, no checksum shown
            i += 1
        else:
            length = len(raw) - i - 1  # adapter hid the length byte; last byte = checksum
            hidden_len = True
    data = raw[i : i + length]
    if len(data) != length:
        raise KwpError(f"Frame length mismatch (want {length}): {raw.hex(' ')}")
    rest = raw[i + length :]
    ok = None
    if rest and not hidden_len:
        ok = rest[0] == checksum(raw[: i + length])
    return Frame(fmt, target, source, bytes(data), ok)


def check_positive(req: bytes, frame: Frame) -> bytes:
    """Return the payload after the positive SID, or raise NegativeResponse."""
    if frame.is_negative:
        raise NegativeResponse(frame.data[1], frame.data[2])
    if not frame.data or frame.data[0] != (req[0] | 0x40):
        raise KwpError(f"Unexpected response to {req.hex(' ')}: {frame.data.hex(' ')}")
    return frame.data[1:]


class KwpClient:
    """Read-only KWP2000 client. `adapter.request(payload)` returns a list of
    Frames from the currently targeted ECU and applies the safety policy."""

    def __init__(self, adapter) -> None:
        self.adapter = adapter

    def _do(self, payload: bytes, retries: int = 3) -> bytes:
        last: Exception | None = None
        for _ in range(retries):
            frames = self.adapter.request(payload)
            if not frames:
                raise KwpError(f"No response to {payload.hex(' ')}")
            # Skip 'response pending' frames; take the last meaningful one.
            final = [f for f in frames if not (f.is_negative and f.data[2] in (0x78, 0x21))]
            if not final:
                last = NegativeResponse(frames[-1].data[1], frames[-1].data[2])
                continue
            return check_positive(payload, final[-1])
        raise last or KwpError("No final response")

    def read_common_id(self, ident: int) -> bytes:
        """0x22 ReadDataByCommonIdentifier. Returns data after the echoed ID."""
        req = bytes([0x22, (ident >> 8) & 0xFF, ident & 0xFF])
        rsp = self._do(req)
        if rsp[:2] != req[1:3]:
            raise KwpError(f"ID echo mismatch: asked {req[1:].hex()}, got {rsp[:2].hex()}")
        return rsp[2:]

    def read_local_id(self, ident: int) -> bytes:
        rsp = self._do(bytes([0x21, ident & 0xFF]))
        return rsp[1:]

    def read_ecu_id(self, option: int = 0x80) -> bytes:
        rsp = self._do(bytes([0x1A, option & 0xFF]))
        return rsp[1:]

    def start_standard_session(self) -> None:
        self._do(bytes([0x10, 0x81]))

    def tester_present(self) -> None:
        self._do(bytes([0x3E, 0x01]))

    def stop_communication(self) -> None:
        self._do(bytes([0x82]), retries=1)
