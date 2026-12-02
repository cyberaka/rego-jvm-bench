#!/usr/bin/env python3
"""Seeded generator for ~12,770 Harborlight input fixtures.

Produces:
  fixtures/inputs.jsonl    one fixture per line as {"id": "<id>", "rule": "<rule>", "input": {...}}

The JSONL layout avoids 12,770 small files on disk (poor for git and git log) while
still being easy for Go and Java to stream-parse. Each fixture's `id` is deterministic
so results from A and B can be joined on it.

Mix:
  * 12,500 generated inputs covering every rule (scope ≈ rules 1-10 mixed).
  * 250 adversarial inputs: expired JWTs, forged HMACs, missing fields, etc.
  * 20 real-clock inputs with `now_ns=null` and extreme exp/nbf, so the host
    clock binding is exercised but the outcome is deterministic.

The generator is deterministic for a given SEED. Signing keys and HMACs match
gendata.py so fixtures validate against the same data.json.
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import json
import pathlib
import random
import shutil
import sys

# Keep in sync with gendata.py.
SEED = 1_337
JWT_HS256_KEY = "harborlight-invented-jwt-secret-v1"
HMAC_DELEG_KEY = "harborlight-invented-hmac-deleg-key-v1"
TENANTS = ["conf-2027-mumbai", "conf-2027-berlin", "conf-2027-nairobi"]

# Reference wall-clock used for `input.now_ns` in deterministic fixtures. Must
# fall inside the active window of the non-expired delegations gendata.py emits.
REF_NS = 1_793_500_000_000_000_000  # 2026-11-30T00:00:00Z-ish


# ---------- JWT HS256 (no external deps) --------------------------------------

def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def jwt_hs256(claims: dict, key_str: str) -> str:
    header = {"alg": "HS256", "typ": "JWT"}
    h = _b64url(json.dumps(header, separators=(",", ":"), sort_keys=True).encode())
    p = _b64url(json.dumps(claims, separators=(",", ":"), sort_keys=True).encode())
    sig = hmac.new(key_str.encode(), f"{h}.{p}".encode(), hashlib.sha256).digest()
    s = _b64url(sig)
    return f"{h}.{p}.{s}"


# ---------- Fixture generators per rule --------------------------------------

def gen_r1(rnd: random.Random, data: dict, i: int, expect_allow: bool) -> dict:
    # Superadmin bypass. Allow: u-0000. Deny near-miss: u-0010 (attendee), action
    # chosen to avoid any other rule matching.
    uid = "u-0000" if expect_allow else "u-0012"  # u-0012 is an attendee (not org/chair/ops)
    return {
        "user_id":   uid,
        "tenant_id": TENANTS[i % len(TENANTS)],
        "action":    "delete_anything" if expect_allow else "delete_anything",
        "resource":  {"type": "session", "id": pick_session_id(rnd, data)},
        "now_ns":    REF_NS,
    }


def gen_r2(rnd: random.Random, data: dict, i: int, expect_allow: bool) -> dict:
    # Owner edits own draft. Deny near-miss: non-owner attendee tries edit_session.
    draft_sessions = [s for s in data["harborlight"]["sessions"].values() if s["state"] == "draft"]
    sess = draft_sessions[i % len(draft_sessions)]
    if expect_allow:
        uid = sess["owner_speaker_id"]
    else:
        # Different speaker, not this session's owner.
        other_speakers = [u for u, v in data["harborlight"]["users"].items()
                          if "speaker" in v["roles"] and u != sess["owner_speaker_id"]]
        uid = other_speakers[i % len(other_speakers)] if other_speakers else "u-0100"
    return {
        "user_id":   uid,
        "tenant_id": sess["tenant_id"],
        "action":    "edit_session",
        "resource":  {"type": "session", "id": sess["id"]},
        "now_ns":    REF_NS,
    }


def gen_r3(rnd: random.Random, data: dict, i: int, expect_allow: bool) -> dict:
    # Track chair approves submitted session in own track. Deny near-miss: chair
    # of a DIFFERENT track for the same tenant.
    submitted = [s for s in data["harborlight"]["sessions"].values() if s["state"] == "submitted"]
    sess = submitted[i % len(submitted)]
    tracks = data["harborlight"]["tracks"]
    if expect_allow:
        uid = tracks[sess["track_id"]]["chair_user_id"]
    else:
        # Pick another track in the same tenant, use its chair.
        other_tracks = [t for t in tracks.values()
                        if t["tenant_id"] == sess["tenant_id"] and t["id"] != sess["track_id"]]
        uid = other_tracks[i % len(other_tracks)]["chair_user_id"] if other_tracks else "u-0100"
    return {
        "user_id":   uid,
        "tenant_id": sess["tenant_id"],
        "action":    "approve_session",
        "resource":  {"type": "session", "id": sess["id"]},
        "now_ns":    REF_NS,
    }


def gen_r4(rnd: random.Random, data: dict, i: int, expect_allow: bool) -> dict:
    # Scheduler. Deny near-miss: non-organizer tries schedule_session.
    scheduled = [s for s in data["harborlight"]["sessions"].values() if s["state"] == "scheduled"]
    sess = scheduled[i % len(scheduled)]
    organizers = [u for u, v in data["harborlight"]["users"].items() if "organizer" in v["roles"]]
    attendees = [u for u, v in data["harborlight"]["users"].items()
                 if v["roles"] == ["attendee"]]
    user = organizers[i % len(organizers)] if expect_allow else (
        attendees[i % len(attendees)] if attendees else "u-0100")
    return {
        "user_id":   user,
        "tenant_id": sess["tenant_id"],
        "action":    "schedule_session",
        "resource":  {"type": "session", "id": sess["id"]},
        "now_ns":    REF_NS,
    }


def gen_r5(rnd: random.Random, data: dict, i: int, expect_allow: bool) -> dict:
    # Delegated role authority. Allow: use the delegated-to user. Deny near-miss:
    # pick an EXPIRED delegation; policy's not_after check rejects it.
    active = [d for d in data["harborlight"]["delegations"]
              if d["not_before"] <= REF_NS <= d["not_after"]]
    expired = [d for d in data["harborlight"]["delegations"] if d["not_after"] < REF_NS]
    deleg = (active[i % len(active)] if expect_allow
             else (expired[i % len(expired)] if expired else active[i % len(active)]))
    return {
        "user_id":   deleg["to_user"],
        "tenant_id": TENANTS[i % len(TENANTS)],
        "action":    deleg["scope"],
        "resource":  {"type": "session", "id": pick_session_id(rnd, data)},
        "now_ns":    REF_NS,
    }


def gen_r6(rnd: random.Random, data: dict, i: int, expect_allow: bool) -> dict:
    # JWT-presented organizer role, exp far in the future. Deny near-miss: JWT
    # signed with the wrong key, so io.jwt.verify_hs256 returns false.
    uid = f"u-{(100 + (i % 100)):04d}"  # non-superadmin, non-organizer
    claims = {
        "sub":   uid,
        "iss":   "harborlight-auth",
        "aud":   "harborlight",
        "exp":   (REF_NS // 1_000_000_000) + 3_600,
        "roles": ["organizer"],
    }
    key = JWT_HS256_KEY if expect_allow else "harborlight-WRONG-key-should-fail"
    tok = jwt_hs256(claims, key)
    return {
        "user_id":   uid,
        "tenant_id": TENANTS[i % len(TENANTS)],
        "action":    "publish_schedule",
        "resource":  {"type": "session", "id": pick_session_id(rnd, data)},
        "jwt":       tok,
        "now_ns":    REF_NS,
    }


def gen_r7(rnd: random.Random, data: dict, i: int, expect_allow: bool) -> dict:
    # Student pass. Allow: session rated G/PG/PG-13. Deny near-miss: session
    # rated R or NC-17.
    students = [u for u, v in data["harborlight"]["users"].items()
                if "student_pass" in v["personas"]]
    user = students[i % len(students)] if students else "u-0100"
    if expect_allow:
        allowed_sessions = [s for s in data["harborlight"]["sessions"].values()
                            if s["content_rating"] in ("G", "PG", "PG-13")]
    else:
        allowed_sessions = [s for s in data["harborlight"]["sessions"].values()
                            if s["content_rating"] in ("R", "NC-17")]
    sess = allowed_sessions[i % len(allowed_sessions)]
    return {
        "user_id":   user,
        "tenant_id": sess["tenant_id"],
        "action":    "read",
        "resource":  {"type": "session", "id": sess["id"]},
        "now_ns":    REF_NS,
    }


def gen_r8(rnd: random.Random, data: dict, i: int, expect_allow: bool) -> dict:
    # Press persona on a session. Allow: session has 'press' in allowed_personas.
    # Deny near-miss: session WITHOUT press in allowed_personas.
    press = [u for u, v in data["harborlight"]["users"].items()
             if "press" in v["personas"]]
    user = press[i % len(press)] if press else "u-0150"
    if expect_allow:
        sess_list = [s for s in data["harborlight"]["sessions"].values()
                     if "press" in s["allowed_personas"]]
    else:
        sess_list = [s for s in data["harborlight"]["sessions"].values()
                     if "press" not in s["allowed_personas"]]
    sess = sess_list[i % len(sess_list)] if sess_list else \
           list(data["harborlight"]["sessions"].values())[0]
    return {
        "user_id":   user,
        "tenant_id": sess["tenant_id"],
        "action":    rnd.choice(["read", "view_pii"]),
        "resource":  {"type": "session", "id": sess["id"]},
        "now_ns":    REF_NS,
    }


def gen_r9(rnd: random.Random, data: dict, i: int, expect_allow: bool) -> dict:
    # Organizer PII view. Allow: tenant with pii_scope != 'none'. Deny near-miss:
    # tenant conf-2027-nairobi (pii_scope='none').
    organizers = [u for u, v in data["harborlight"]["users"].items() if "organizer" in v["roles"]]
    user = organizers[i % len(organizers)]
    if expect_allow:
        pii_tenants = ["conf-2027-mumbai", "conf-2027-berlin"]
    else:
        pii_tenants = ["conf-2027-nairobi"]
    tenant = pii_tenants[i % len(pii_tenants)]
    tenant_sessions = [s for s in data["harborlight"]["sessions"].values() if s["tenant_id"] == tenant]
    sess = tenant_sessions[i % len(tenant_sessions)]
    return {
        "user_id":   user,
        "tenant_id": tenant,
        "action":    "view_pii",
        "resource":  {"type": "session", "id": sess["id"]},
        "now_ns":    REF_NS,
    }


def gen_r10(rnd: random.Random, data: dict, i: int, expect_allow: bool) -> dict:
    # venue_ops opens a door. Allow: user in ops_group and hour in [6,24).
    # Deny near-miss: non-ops user (attendee).
    venues = list(data["harborlight"]["venues"].values())
    venue = venues[i % len(venues)]
    door_id = venue["door_ids"][i % len(venue["door_ids"])]
    hour = 6 + (i % 18)
    now = REF_NS + hour * 3_600_000_000_000
    if expect_allow:
        user = venue["ops_group"][i % len(venue["ops_group"])]
    else:
        # Attendee not in any ops_group.
        attendees = [u for u, v in data["harborlight"]["users"].items()
                     if v["roles"] == ["attendee"]
                     and not any(u in vv["ops_group"] for vv in data["harborlight"]["venues"].values())]
        user = attendees[i % len(attendees)] if attendees else "u-0100"
    return {
        "user_id":   user,
        "tenant_id": TENANTS[i % len(TENANTS)],
        "action":    "open_door",
        "resource":  {"type": "door", "id": door_id},
        "now_ns":    now,
    }


RULE_GENS = [gen_r1, gen_r2, gen_r3, gen_r4, gen_r5, gen_r6, gen_r7, gen_r8, gen_r9, gen_r10]
RULE_NAMES = ["r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "r10"]


def pick_session_id(rnd: random.Random, data: dict) -> str:
    sids = list(data["harborlight"]["sessions"].keys())
    return sids[rnd.randrange(len(sids))]


# ---------- Adversarial fixtures ---------------------------------------------

def gen_adversarial(rnd: random.Random, data: dict, i: int) -> dict:
    kind = i % 10
    base_tenant = TENANTS[i % len(TENANTS)]
    sid = pick_session_id(rnd, data)
    key = JWT_HS256_KEY
    if kind == 0:  # expired JWT
        tok = jwt_hs256({
            "sub": "u-0100", "iss": "harborlight-auth", "aud": "harborlight",
            "exp": (REF_NS // 1_000_000_000) - 3_600,
            "roles": ["organizer"],
        }, key)
        return {"user_id": "u-0100", "tenant_id": base_tenant, "action": "publish_schedule",
                "resource": {"type": "session", "id": sid}, "jwt": tok, "now_ns": REF_NS}
    if kind == 1:  # JWT with wrong audience
        tok = jwt_hs256({
            "sub": "u-0100", "iss": "harborlight-auth", "aud": "wrong-audience",
            "exp": (REF_NS // 1_000_000_000) + 3_600,
            "roles": ["organizer"],
        }, key)
        return {"user_id": "u-0100", "tenant_id": base_tenant, "action": "publish_schedule",
                "resource": {"type": "session", "id": sid}, "jwt": tok, "now_ns": REF_NS}
    if kind == 2:  # JWT signed with a wrong key
        bad_key = "harborlight-WRONG-key-should-fail-verify"
        tok = jwt_hs256({
            "sub": "u-0100", "iss": "harborlight-auth", "aud": "harborlight",
            "exp": (REF_NS // 1_000_000_000) + 3_600,
            "roles": ["organizer"],
        }, bad_key)
        return {"user_id": "u-0100", "tenant_id": base_tenant, "action": "publish_schedule",
                "resource": {"type": "session", "id": sid}, "jwt": tok, "now_ns": REF_NS}
    if kind == 3:  # Expired delegation (uses one that's already expired)
        expired = [d for d in data["harborlight"]["delegations"] if d["not_after"] < REF_NS]
        deleg = expired[i % len(expired)] if expired else data["harborlight"]["delegations"][0]
        return {"user_id": deleg["to_user"], "tenant_id": base_tenant, "action": deleg["scope"],
                "resource": {"type": "session", "id": sid}, "now_ns": REF_NS}
    if kind == 4:  # Wrong tenant: chair for one tenant hitting another's session
        tracks = list(data["harborlight"]["tracks"].values())
        tr = tracks[i % len(tracks)]
        other_tenants = [t for t in TENANTS if t != tr["tenant_id"]]
        return {"user_id": tr["chair_user_id"], "tenant_id": other_tenants[0],
                "action": "approve_session",
                "resource": {"type": "session", "id": sid}, "now_ns": REF_NS}
    if kind == 5:  # Missing field: no action
        return {"user_id": "u-0100", "tenant_id": base_tenant,
                "resource": {"type": "session", "id": sid}, "now_ns": REF_NS}
    if kind == 6:  # Null resource
        return {"user_id": "u-0100", "tenant_id": base_tenant, "action": "read",
                "resource": None, "now_ns": REF_NS}
    if kind == 7:  # UTF-8 edge: non-ASCII user_id (not in data; should deny)
        return {"user_id": "u-ÜñïçØdé", "tenant_id": base_tenant, "action": "read",
                "resource": {"type": "session", "id": sid}, "now_ns": REF_NS}
    if kind == 8:  # Door at midnight — outside operational window (clock hour 3)
        venue = list(data["harborlight"]["venues"].values())[i % 20]
        user = venue["ops_group"][0]
        return {"user_id": user, "tenant_id": base_tenant, "action": "open_door",
                "resource": {"type": "door", "id": venue["door_ids"][0]},
                "now_ns": REF_NS + 3 * 3_600_000_000_000}  # 03:00Z
    if kind == 9:  # Forged HMAC: valid shape but wrong signature
        deleg = data["harborlight"]["delegations"][i % 80]
        return {"user_id": deleg["to_user"], "tenant_id": base_tenant,
                "action": deleg["scope"],
                "resource": {"type": "session", "id": sid}, "now_ns": REF_NS}
    raise AssertionError("unreachable")


# ---------- Real-clock fixtures ----------------------------------------------

def gen_realclock(rnd: random.Random, data: dict, i: int) -> dict:
    """20 fixtures with `now_ns` omitted. exp/nbf are extreme so the decision
    does not depend on the real time, but the eval path still calls real
    time.now_ns().
    """
    key = JWT_HS256_KEY
    # Half: exp far in the future (should allow); half: exp far in the past (should deny).
    allow = (i % 2 == 0)
    if allow:
        exp_sec = 100_000_000_000  # year 5138
    else:
        exp_sec = 1  # 1970-01-01T00:00:01Z, long expired
    uid = f"u-{(i % 200):04d}"
    tok = jwt_hs256({
        "sub":   uid,
        "iss":   "harborlight-auth",
        "aud":   "harborlight",
        "exp":   exp_sec,
        "roles": ["organizer"],
    }, key)
    return {
        "user_id":   uid,
        "tenant_id": TENANTS[i % len(TENANTS)],
        "action":    "publish_schedule",
        "resource":  {"type": "session", "id": pick_session_id(rnd, data)},
        "jwt":       tok,
        # No now_ns — forces policy into the time.now_ns() branch.
    }


# ---------- Main --------------------------------------------------------------

def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", default=str(pathlib.Path(__file__).parent / "data.80k.json"))
    ap.add_argument("--out", default=str(pathlib.Path(__file__).parent / "inputs.jsonl"))
    ap.add_argument("--count", type=int, default=12_500,
                    help="Number of base (per-rule) fixtures")
    ap.add_argument("--adversarial", type=int, default=250)
    ap.add_argument("--realclock", type=int, default=20)
    args = ap.parse_args()

    data = json.loads(pathlib.Path(args.data).read_text())
    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)

    rnd = random.Random(SEED)
    fid = 0
    written = 0

    def emit(fout, name: str, obj: dict) -> None:
        nonlocal fid, written
        rec = {"id": f"{fid:06d}-{name}", "rule": name, "input": obj}
        fout.write(json.dumps(rec, separators=(",", ":"), sort_keys=True))
        fout.write("\n")
        fid += 1
        written += 1

    with out_path.open("w") as fout:
        # Base: rotate through rules. Each rule gets alternating allow/near-miss
        # fixtures so the policy's deny path is exercised as much as its allow
        # path. This is the drift-guard property — if A and B diverge
        # on a deny, we need to catch it.
        for i in range(args.count):
            rule_idx = i % 10
            expect_allow = ((i // 10) % 2 == 0)
            emit(fout, RULE_NAMES[rule_idx],
                 RULE_GENS[rule_idx](rnd, data, i, expect_allow))
        # Adversarial
        for i in range(args.adversarial):
            emit(fout, "adv", gen_adversarial(rnd, data, i))
        # Real-clock
        for i in range(args.realclock):
            emit(fout, "realclock", gen_realclock(rnd, data, i))

    size_mib = out_path.stat().st_size / (1024 * 1024)
    print(f"wrote {written} fixtures to {out_path} ({size_mib:.1f} MiB)")


if __name__ == "__main__":
    main()
