#!/usr/bin/env python3
"""Seeded generator for Harborlight data.json.

Invented names, ids, keys. Not related to any real organisation.

Usage:
    python3 gendata.py                     # writes data.80k.json
    python3 gendata.py --scale 1m          # writes data.1m.json  (~10k sessions)
    python3 gendata.py --scale 10m         # writes data.10m.json (~120k sessions)

The 80k scale is the default primary fixture; 1m and 10m are for the data-size
sweep in the benchmark harness. The policy and rules are unchanged across
scales — only data.sessions grows.
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import json
import os
import pathlib
import random
from typing import Any

SEED = 1_337

# Invented signing keys. Plain UTF-8 so OPA's io.jwt.verify_hs256 and
# crypto.hmac.sha256 (both of which take the key as a string) and Python's
# hmac module (which takes bytes) agree on exactly the same bytes.
# Not real secrets, not reused anywhere.
SIGNING_KEYS = {
    "jwt_hs256":         "harborlight-invented-jwt-secret-v1",
    "hmac_delegations":  "harborlight-invented-hmac-deleg-key-v1",
}

TENANTS = ["conf-2027-mumbai", "conf-2027-berlin", "conf-2027-nairobi"]

ROLES_POOL = ["attendee", "speaker", "track_chair", "organizer", "venue_ops", "superadmin"]
PERSONA_POOL = ["verified_contributor", "student_pass", "waitlisted", "press"]

CONTENT_RATINGS = ["G", "PG", "PG-13", "R", "NC-17"]
STATES = ["draft", "submitted", "accepted", "scheduled", "live", "archived"]

# A padding field to tune the 1m / 10m scale without changing rule-relevant
# attributes. This simulates realistic session metadata (abstracts, bios etc.).
PADDING_WORDS = (
    "accessibility ambient architecture bandwidth cognition compile context "
    "deployment distillation emergence feedback gradient heuristic inference "
    "latency manifold migration observer orchestration pipeline provenance "
    "quorum resilience sampling schema telemetry throughput topology trace"
).split()


def pick(rnd: random.Random, seq, n: int):
    return rnd.sample(seq, k=min(n, len(seq)))


def gen_users(rnd: random.Random, n: int = 200) -> dict[str, dict]:
    users: dict[str, dict] = {}
    for i in range(n):
        uid = f"u-{i:04d}"
        # Role mix: 1 superadmin, 3 organizers per tenant, 8 track_chairs per tenant,
        # 4 venue_ops per tenant, ~30% speakers, rest attendees.
        roles = ["attendee"]
        if i == 0:
            roles = ["superadmin"]
        elif i < 10:
            roles = ["organizer"]
        elif i < 30:
            roles = ["track_chair"]
        elif i < 42:
            roles = ["venue_ops"]
        elif i < 100:
            roles = ["speaker", "attendee"]
        personas = pick(rnd, PERSONA_POOL, k := rnd.randint(0, 2))
        users[uid] = {
            "id": uid,
            "display_name": f"Invented User {i}",
            "roles": roles,
            "personas": personas,
            "tenant_id": TENANTS[i % len(TENANTS)],
        }
    return users


def gen_tracks(rnd: random.Random, users: dict) -> dict[str, dict]:
    tracks: dict[str, dict] = {}
    chair_ids = [u for u, v in users.items() if "track_chair" in v["roles"]]
    for i in range(40):
        tid = f"t-{i:03d}"
        tracks[tid] = {
            "id": tid,
            "name": f"Track {i}",
            "tenant_id": TENANTS[i % len(TENANTS)],
            "chair_user_id": chair_ids[i % len(chair_ids)],
        }
    return tracks


def gen_venues(rnd: random.Random, users: dict) -> dict[str, dict]:
    venues: dict[str, dict] = {}
    ops = [u for u, v in users.items() if "venue_ops" in v["roles"]]
    for i in range(20):
        vid = f"v-{i:03d}"
        group = pick(rnd, ops, 3)
        door_ids = [f"door-{vid}-{j}" for j in range(3)]
        # Two blackout windows per venue.
        blackout = [
            {
                "start_at": f"2027-03-{10 + i:02d}T02:00:00Z",
                "end_at":   f"2027-03-{10 + i:02d}T05:00:00Z",
            },
            {
                "start_at": f"2027-03-{20 + (i % 8):02d}T23:00:00Z",
                "end_at":   f"2027-03-{21 + (i % 8):02d}T01:00:00Z",
            },
        ]
        venues[vid] = {
            "id": vid,
            "name": f"Hall {chr(ord('A') + (i % 26))}{i}",
            "ops_group": group,
            "door_ids": door_ids,
            "blackout": blackout,
        }
    return venues


def pad_text(rnd: random.Random, n_words: int) -> str:
    return " ".join(rnd.choice(PADDING_WORDS) for _ in range(n_words))


def gen_sessions(rnd: random.Random, users: dict, tracks: dict, venues: dict,
                 count: int, pad_words: int) -> dict[str, dict]:
    sessions: dict[str, dict] = {}
    speaker_ids = [u for u, v in users.items() if "speaker" in v["roles"]]
    track_ids = list(tracks.keys())
    venue_ids = list(venues.keys())
    for i in range(count):
        sid = f"s-{i:06d}"
        tenant = TENANTS[i % len(TENANTS)]
        tenant_tracks = [t for t in track_ids if tracks[t]["tenant_id"] == tenant]
        track_id = tenant_tracks[i % len(tenant_tracks)]
        state = STATES[i % len(STATES)]
        # Start/end within the conference days, non-overlapping-ish.
        day = 10 + (i % 5)
        hour = 9 + (i % 10)
        minute = (i * 15) % 60
        start_at = f"2027-03-{day:02d}T{hour:02d}:{minute:02d}:00Z"
        end_at = f"2027-03-{day:02d}T{hour:02d}:{(minute + 45) % 60:02d}:00Z"
        if (minute + 45) >= 60:
            end_at = f"2027-03-{day:02d}T{(hour + 1):02d}:{(minute + 45) % 60:02d}:00Z"
        allowed_personas = pick(rnd, PERSONA_POOL, rnd.randint(0, 3))
        entry = {
            "id": sid,
            "owner_speaker_id": speaker_ids[i % len(speaker_ids)],
            "track_id": track_id,
            "venue_id": venue_ids[i % len(venue_ids)],
            "tenant_id": tenant,
            "state": state,
            "content_rating": CONTENT_RATINGS[i % len(CONTENT_RATINGS)],
            "allowed_personas": allowed_personas,
            "start_at": start_at,
            "end_at": end_at,
        }
        if pad_words:
            entry["abstract"] = pad_text(rnd, pad_words)
            entry["speaker_bio"] = pad_text(rnd, pad_words // 2)
        sessions[sid] = entry
    return sessions


def gen_delegations(rnd: random.Random, users: dict, hmac_key_str: str) -> list[dict]:
    uids = list(users.keys())
    key = hmac_key_str.encode()
    delegations: list[dict] = []
    # ~80 delegations, half expired, half active-at-reference-time.
    reference_ns = 1_793_500_000_000_000_000  # 2026-11-30T00:00:00Z-ish
    for i in range(80):
        from_u = uids[(i * 7) % len(uids)]
        to_u = uids[(i * 11 + 3) % len(uids)]
        role = ["track_chair", "organizer", "venue_ops"][i % 3]
        scope = ["approve_session", "schedule_session", "open_door"][i % 3]
        if i % 2 == 0:
            not_before = reference_ns - 86_400_000_000_000  # 1 day before
            not_after  = reference_ns + 86_400_000_000_000  # 1 day after
        else:
            not_before = reference_ns - 30 * 86_400_000_000_000
            not_after  = reference_ns - 29 * 86_400_000_000_000  # expired
        msg = f"{from_u}|{to_u}|{role}|{scope}|{not_before}|{not_after}".encode()
        # OPA's crypto.hmac.sha256(msg, key) returns a hex string, so match that.
        sig = hmac.new(key, msg, hashlib.sha256).hexdigest()
        delegations.append({
            "id": f"deleg-{i:03d}",
            "from_user": from_u,
            "to_user":   to_u,
            "role":      role,
            "scope":     scope,
            "not_before": not_before,
            "not_after":  not_after,
            "hmac_sig":   sig,
        })
    return delegations


def gen_tenant_config() -> dict[str, dict]:
    return {
        "conf-2027-mumbai":  {"pii_scope": "minimal"},
        "conf-2027-berlin":  {"pii_scope": "full"},
        "conf-2027-nairobi": {"pii_scope": "none"},
    }


SCALE_PARAMS = {
    "80k":  {"sessions": 250,     "pad_words": 0},
    "1m":   {"sessions": 2_500,   "pad_words": 25},
    "10m":  {"sessions": 25_000,  "pad_words": 55},
}


def build(scale: str) -> dict[str, Any]:
    rnd = random.Random(SEED)
    users  = gen_users(rnd)
    tracks = gen_tracks(rnd, users)
    venues = gen_venues(rnd, users)
    params = SCALE_PARAMS[scale]
    sessions = gen_sessions(rnd, users, tracks, venues,
                            count=params["sessions"], pad_words=params["pad_words"])
    delegations = gen_delegations(rnd, users, SIGNING_KEYS["hmac_delegations"])
    return {
        "harborlight": {
            "users":        users,
            "tracks":       tracks,
            "venues":       venues,
            "sessions":     sessions,
            "delegations":  delegations,
            "signing_keys": SIGNING_KEYS,
            "tenant_config": gen_tenant_config(),
        },
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--scale", choices=SCALE_PARAMS.keys(), default="80k")
    ap.add_argument("--out", default=None, help="Output path (default fixtures/data.<scale>.json)")
    args = ap.parse_args()

    data = build(args.scale)
    out_path = pathlib.Path(args.out) if args.out else \
               pathlib.Path(__file__).parent / f"data.{args.scale}.json"
    out_path.write_text(json.dumps(data, separators=(",", ":"), sort_keys=True))
    size_kib = out_path.stat().st_size // 1024
    print(f"wrote {out_path} ({size_kib} KiB, scale={args.scale}, "
          f"sessions={len(data['harborlight']['sessions'])})")


if __name__ == "__main__":
    main()
