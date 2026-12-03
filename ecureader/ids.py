"""Data-ID table (JSON, so a future Swift/Kotlin app can share it) and decoding."""

from __future__ import annotations

import json
from dataclasses import dataclass
from importlib import resources


@dataclass
class DataId:
    key: str
    ident: int
    label: str
    unit: str
    scale: float
    offset: float
    plausible_parked: tuple[float, float] | None
    live: bool = False
    confirmed: str = ""

    def decode(self, raw: bytes) -> float | None:
        """Big-endian unsigned of whatever length the ECU returns."""
        if not raw:
            return None
        return int.from_bytes(raw, "big") * self.scale + self.offset

    def plausible(self, value: float | None) -> bool | None:
        if value is None or self.plausible_parked is None:
            return None
        lo, hi = self.plausible_parked
        return lo <= value <= hi


def load_table(name: str = "ktm690_ids.json") -> dict:
    text = resources.files("ecureader.data").joinpath(name).read_text()
    return json.loads(text)


def load_ids(name: str = "ktm690_ids.json") -> list[DataId]:
    out = []
    for e in load_table(name)["ids"]:
        p = e.get("plausible_parked")
        out.append(DataId(e["key"], int(e["id"], 16), e["label"], e["unit"],
                          e["scale"], e["offset"], tuple(p) if p else None,
                          e.get("live", False), e.get("confirmed", "")))
    return out


def ecu_candidates(name: str = "ktm690_ids.json") -> list[tuple[int, int]]:
    return [(int(c["ecu"], 16), int(c["tester"], 16)) for c in load_table(name)["ecu_candidates"]]
