import pytest

from ecureader.elm import ElmAdapter
from ecureader.kwp import parse_frame, build_frame
from ecureader.probe import run
from ecureader.safety import KNOWN_DANGEROUS, SafetyPolicy, SafetyViolation, SecurityLedger
from ecureader.sim import SimTransport


@pytest.fixture
def policy(tmp_path):
    return SafetyPolicy(ledger=SecurityLedger(tmp_path / "ledger.json"))


@pytest.mark.parametrize("sid", sorted(KNOWN_DANGEROUS))
def test_dangerous_services_blocked(policy, sid):
    with pytest.raises(SafetyViolation):
        policy.check(0x12, bytes([sid, 0x00]))


def test_every_unlisted_sid_blocked(policy):
    allowed = {0x18, 0x1A, 0x21, 0x22, 0x10, 0x3E, 0x81, 0x82}
    for sid in range(256):
        p = bytes([sid, 0x81]) if sid == 0x10 else bytes([sid, 0x00])
        if sid in allowed:
            policy.check(0x12, p)
        else:
            with pytest.raises(SafetyViolation):
                policy.check(0x12, p)


@pytest.mark.parametrize("sub", [0x85, 0x86, 0x87, 0x89, 0x92])
def test_only_standard_session(policy, sub):
    with pytest.raises(SafetyViolation):
        policy.check(0x12, bytes([0x10, sub]))


def test_security_one_attempt_persisted(tmp_path):
    path = tmp_path / "ledger.json"
    p = SafetyPolicy(ledger=SecurityLedger(path), allow_security_access=True)
    p.check(0x12, bytes([0x27, 0x03]))
    with pytest.raises(SafetyViolation):
        p.check(0x12, bytes([0x27, 0x03]))  # second seed request
    p.check(0x12, bytes([0x27, 0x04, 1, 2]))  # the one key
    with pytest.raises(SafetyViolation):
        p.check(0x12, bytes([0x27, 0x04, 1, 3]))
    # survives a restart
    p2 = SafetyPolicy(ledger=SecurityLedger(path), allow_security_access=True)
    with pytest.raises(SafetyViolation):
        p2.check(0x12, bytes([0x27, 0x03]))


def test_security_off_by_default(policy):
    with pytest.raises(SafetyViolation):
        policy.check(0x12, bytes([0x27, 0x03]))


def test_adapter_blocks_write_and_never_hits_wire(policy):
    sim = SimTransport()
    a = ElmAdapter(sim, policy, log=lambda m: None)
    a.set_target(0x12)
    a.fast_init()
    for p in (b"\x14\xff\x00", b"\x2e\x01\x00\x00", b"\x31\xa5\x01", b"\x3b\x01\x00"):
        with pytest.raises(SafetyViolation):
            a.request(p)
    assert all(w[0] in (0x81,) for w in sim.wire)


def test_adapter_command_allow_list(policy):
    a = ElmAdapter(SimTransport(), policy, log=lambda m: None)
    for bad in ("STPX h:8112F1, d:14FF00", "ATMA", "ATWM 81 12 F1 14", "ATWM 82 12 F1 31 01", "ATBD"):
        with pytest.raises(SafetyViolation):
            a.at(bad)


def test_frame_roundtrip():
    f = parse_frame(build_frame(0xF1, 0x12, bytes([0x62, 0x01, 0x00, 0x0C, 0x80])))
    assert (f.target, f.source, f.checksum_ok) == (0xF1, 0x12, True)
    assert f.data == bytes([0x62, 0x01, 0x00, 0x0C, 0x80])


def test_probe_sim(tmp_path):
    sim = SimTransport()
    r = run(["--sim", "--log-dir", str(tmp_path), "--ledger", str(tmp_path / "l.json")], transport=sim)
    assert r["ecu"] == "0x12"
    assert r["readings"]["rpm"]["value"] == 0
    assert r["readings"]["coolant_c"]["value"] == 20
    assert r["readings"]["battery_v"]["value"] == pytest.approx(12.6)
    assert {w[0] for w in sim.wire} <= {0x81, 0x1A, 0x22, 0x82}


def test_probe_other_address(tmp_path):
    sim = SimTransport(ecu=0x11)
    r = run(["--sim", "--log-dir", str(tmp_path), "--ledger", str(tmp_path / "l.json")], transport=sim)
    assert r["ecu"] == "0x11"


def test_probe_stops_at_security_without_flag(tmp_path):
    sim = SimTransport(require_security=True)
    r = run(["--sim", "--log-dir", str(tmp_path), "--ledger", str(tmp_path / "l.json")], transport=sim)
    assert r["needs_security"] is True
    assert not any(w[0] == 0x27 for w in sim.wire)


def test_probe_security_one_attempt_then_never_again(tmp_path):
    args = ["--sim", "--security-attempt", "--log-dir", str(tmp_path), "--ledger", str(tmp_path / "l.json")]
    sim = SimTransport(require_security=True)
    sim.accept_key = False  # wrong key
    r = run(args, transport=sim)
    assert r["security"].startswith("failed")
    assert [w[:2] for w in sim.wire if w[0] == 0x27] == [b"\x27\x03", b"\x27\x04"]
    sim2 = SimTransport(require_security=True)
    run(args, transport=sim2)
    assert not any(w[0] == 0x27 for w in sim2.wire)  # ledger blocks any retry


def test_probe_security_granted_reads(tmp_path):
    sim = SimTransport(require_security=True)
    r = run(["--sim", "--security-attempt", "--log-dir", str(tmp_path), "--ledger", str(tmp_path / "l.json")],
            transport=sim)
    assert r["security"] == "granted"
    assert r["readings"]["battery_v"]["value"] == pytest.approx(12.6)


def test_key_formula():
    from ecureader.security import ktm_keihin_key
    assert ktm_keihin_key(bytes([0x01, 0x00])) == bytes([0x4E, 0x00])
    assert ktm_keihin_key(bytes([0x00, 0x01])) == bytes([0x4D, 0x4E])


@pytest.mark.parametrize("inserts", [True, False])
def test_probe_690_long_form(tmp_path, inserts):
    sim = SimTransport(ecu=0xD5, long_form_only=True, elm_inserts_len=inserts)
    r = run(["--sim", "--log-dir", str(tmp_path), "--ledger", str(tmp_path / "l.json")], transport=sim)
    assert r["ecu"] == "0xD5"
    assert r["framing"] == ("lenbyte" if inserts else "lenbyte_tx")
    assert r["readings"]["battery_v"]["value"] == pytest.approx(12.6)
    assert {w[0] for w in sim.wire} <= {0x81, 0x1A, 0x22, 0x82}


def test_parse_real_690_capture():
    f = parse_frame(bytes.fromhex("80F5D503C1DA8F77"))
    assert (f.source, f.data, f.checksum_ok) == (0xD5, bytes([0xC1, 0xDA, 0x8F]), True)


def test_wakeup_long_form_checked(policy):
    a = ElmAdapter(SimTransport(), policy, log=lambda m: None)
    a.at("ATWM 80 D5 F5 02 3E 01")
    with pytest.raises(SafetyViolation):
        a.at("ATWM 80 D5 F5 02 31 01")


def test_verified_key_once_per_connection(tmp_path):
    led = SecurityLedger(tmp_path / "l.json")
    p = SafetyPolicy(ledger=led, allow_security_access=True)
    p.check(0xD5, b"\x27\x03"); p.check(0xD5, b"\x27\x04\x01\x02")
    led.record_result(0xD5, True)
    for _ in range(3):  # three connections, one unlock each
        led.new_connection(0xD5)
        p.check(0xD5, b"\x27\x03"); p.check(0xD5, b"\x27\x04\x01\x02")
        with pytest.raises(SafetyViolation):
            p.check(0xD5, b"\x27\x04\x01\x03")  # second key on the same connection
    led.record_result(0xD5, False, "7F 27 35")
    led.new_connection(0xD5)
    with pytest.raises(SafetyViolation):
        p.check(0xD5, b"\x27\x03")  # blocked for good
    p2 = SafetyPolicy(ledger=SecurityLedger(tmp_path / "l.json"), allow_security_access=True)
    with pytest.raises(SafetyViolation):
        p2.check(0xD5, b"\x27\x03")


def test_session_reconnects_and_unlocks(tmp_path):
    from ecureader.session import Session
    sim = SimTransport(ecu=0xD5, long_form_only=True, require_security=True)
    s = Session(sim, log=lambda m: None, say=lambda m: None, ledger=SecurityLedger(tmp_path / "l.json"))
    s.adapter.setup(); s.connect()
    assert s.read(0x0007) == bytes([0x7E])
    sim.inited = False; sim.unlocked = False  # ECU drops the session
    s._last_connect = 0
    assert s.read(0x0007) == bytes([0x7E])
    assert s.reconnects == 1
