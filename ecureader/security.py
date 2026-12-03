"""SecurityAccess key for the KTM 690 Keihin ECU (level 03/04).

Formula posted in Motoro issue #4 by someone who emulated a 2008 690 ECU
against TuneECU: key = (XX * 0x4E00 + YY * 0x4D4E) masked to 16 bits, where
XX YY is the seed from `67 03 XX YY`. UNVERIFIED. The safety ledger allows
exactly one key attempt per ECU, ever.
"""


def ktm_keihin_key(seed: bytes) -> bytes:
    if len(seed) != 2:
        raise ValueError(f"expected a 2-byte seed, got {seed.hex(' ')}")
    xx, yy = seed
    return ((xx * 0x4E00 + yy * 0x4D4E) & 0xFFFF).to_bytes(2, "big")
