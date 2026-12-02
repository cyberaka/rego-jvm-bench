# Harborlight — invented conference-management SaaS, rego policy for rego-jvm-spike.
# All names, ids and keys are fiction. 10 coverage rules exercising distinct
# built-in families so the wasm-vs-go comparison is meaningful.
#
# Target: OPA v1.x (rego.v1 syntax).
#
# Entry point: data.harborlight.decision
#   {
#     "allow": bool,
#     "allowed_rules": [string],      # rules that fired
#     "deny_reasons": [string],       # non-fatal reasons rules declined
#     "audit": string                 # sprintf-built audit line
#   }
#
# Input shape:
#   {
#     "user_id":   "u-...",
#     "tenant_id": "conf-...",
#     "action":    "edit_session" | "approve_session" | "schedule_session" |
#                  "view_pii" | "open_door" | "publish_schedule" | ...,
#     "resource":  { "type": "session" | "track" | "venue" | "door", "id": "..." },
#     "jwt":       "<compact JWS, HS256>",         # optional; rule 6
#     "now_ns":    <int>                           # optional; host clock used if absent
#   }
#
# Data doc at data.harborlight:
#   users, tracks, sessions, venues, delegations, signing_keys, tenant_config

package harborlight

import rego.v1

# ----- top-level decision ------------------------------------------------------

default decision := {
	"allow": false,
	"allowed_rules": [],
	"deny_reasons": ["no_rule_matched"],
	"audit": "",
}

decision := out if {
	fired := allowed_rules
	count(fired) > 0
	out := {
		"allow": true,
		"allowed_rules": fired,
		"deny_reasons": [],
		"audit": audit_line,
	}
}

# A pretty audit line to exercise sprintf. We sort allowed_rules into a stable
# array before rendering — otherwise sprintf %v on a set emits non-deterministic
# order, which would break the A/B disagreement check.
audit_line := sprintf(
	"user=%s tenant=%s action=%s resource=%s/%s rules=%v",
	[
		input.user_id,
		input.tenant_id,
		input.action,
		input.resource.type,
		input.resource.id,
		sort([r | some r in allowed_rules]),
	],
)

# Aggregate — set of rule names that fired.
allowed_rules contains "r1_superadmin"            if r1_superadmin
allowed_rules contains "r2_owner_edits_draft"     if r2_owner_edits_draft
allowed_rules contains "r3_chair_approves"        if r3_chair_approves
allowed_rules contains "r4_scheduler_slot_free"   if r4_scheduler_slot_free
allowed_rules contains "r5_delegated_authority"   if r5_delegated_authority
allowed_rules contains "r6_jwt_role"              if r6_jwt_role
allowed_rules contains "r7_student_pass_content"  if r7_student_pass_content
allowed_rules contains "r8_press_permissions"     if r8_press_permissions
allowed_rules contains "r9_pii_view"              if r9_pii_view
allowed_rules contains "r10_venue_door_open"      if r10_venue_door_open

# ----- helpers -----------------------------------------------------------------

user_roles contains r if {
	some r in data.harborlight.users[input.user_id].roles
}

user_personas contains p if {
	some p in data.harborlight.users[input.user_id].personas
}

# Clock: use input.now_ns if provided (deterministic fixtures); otherwise the
# host clock via time.now_ns(). The 20 real-clock fixtures set input.now_ns to
# null so the else branch runs.
now_ns := input.now_ns if {
	is_number(input.now_ns)
} else := time.now_ns()

# ----- Rule 1: superadmin bypass (control, pure role check) --------------------

r1_superadmin if {
	"superadmin" in user_roles
}

# ----- Rule 2: owner edits own draft (object comparison) -----------------------

r2_owner_edits_draft if {
	input.action == "edit_session"
	input.resource.type == "session"
	session := data.harborlight.sessions[input.resource.id]
	session.owner_speaker_id == input.user_id
	session.state == "draft"
}

# ----- Rule 3: track chair approves sessions in own track (graph lookup) -------

r3_chair_approves if {
	input.action == "approve_session"
	input.resource.type == "session"
	session := data.harborlight.sessions[input.resource.id]
	track := data.harborlight.tracks[session.track_id]
	track.tenant_id == input.tenant_id
	track.chair_user_id == input.user_id
	session.state == "submitted"
}

# ----- Rule 4: scheduler honours venue availability (time.parse_rfc3339_ns) ----

r4_scheduler_slot_free if {
	input.action == "schedule_session"
	input.resource.type == "session"
	"organizer" in user_roles
	session := data.harborlight.sessions[input.resource.id]
	venue := data.harborlight.venues[session.venue_id]

	start_ns := time.parse_rfc3339_ns(session.start_at)
	end_ns := time.parse_rfc3339_ns(session.end_at)
	end_ns > start_ns

	not overlap_with_blackout(venue, start_ns, end_ns)
}

overlap_with_blackout(venue, start_ns, end_ns) if {
	some block in venue.blackout
	block_start := time.parse_rfc3339_ns(block.start_at)
	block_end := time.parse_rfc3339_ns(block.end_at)
	start_ns < block_end
	end_ns > block_start
}

# ----- Rule 5: delegated role authority (hmac + time) --------------------------
# Delegation record in data: {from_user, to_user, role, scope, not_before, not_after, hmac_sig}
# hmac_sig = hex(hmac_sha256(signing_key, from_user|to_user|role|scope|not_before|not_after))

r5_delegated_authority if {
	some d in data.harborlight.delegations
	d.to_user == input.user_id
	d.scope == input.action
	d.not_before <= now_ns
	d.not_after >= now_ns

	msg := sprintf("%s|%s|%s|%s|%d|%d", [d.from_user, d.to_user, d.role, d.scope, d.not_before, d.not_after])
	key := data.harborlight.signing_keys.hmac_delegations
	crypto.hmac.sha256(msg, key) == d.hmac_sig
}

# ----- Rule 6: JWT-presented role (io.jwt.verify_hs256) ------------------------

r6_jwt_role if {
	is_string(input.jwt)
	jwt_ok
	claims := jwt_claims
	claims.aud == "harborlight"
	claims.iss == "harborlight-auth"
	# exp is seconds since epoch; convert to ns for consistency
	claims.exp * 1000000000 > now_ns
	"organizer" in claims.roles
	input.action in {"publish_schedule", "impersonate"}
}

jwt_ok if {
	io.jwt.verify_hs256(input.jwt, data.harborlight.signing_keys.jwt_hs256)
}

jwt_claims := claims if {
	[_, claims, _] := io.jwt.decode(input.jwt)
}

# ----- Rule 7: student pass content restrictions (regex.match) -----------------

r7_student_pass_content if {
	input.action == "read"
	input.resource.type == "session"
	"student_pass" in user_personas
	session := data.harborlight.sessions[input.resource.id]
	regex.match(`^(G|PG|PG-13)$`, session.content_rating)
}

# ----- Rule 8: press permissions (set comprehension + intersection) ------------
# JSON arrays in the data doc aren't rego sets, so we build sets via
# comprehension then intersect. This exercises set comprehension and `&`.

r8_press_permissions if {
	input.action in {"read", "view_pii"}
	input.resource.type == "session"
	session := data.harborlight.sessions[input.resource.id]
	user_set := {p | some p in data.harborlight.users[input.user_id].personas}
	sess_set := {p | some p in session.allowed_personas}
	overlap := user_set & sess_set
	"press" in overlap
}

# ----- Rule 9: PII view guard with audit reason (sprintf + nested object.get) --

r9_pii_view if {
	input.action == "view_pii"
	input.resource.type == "session"
	"organizer" in user_roles
	session := data.harborlight.sessions[input.resource.id]
	track := data.harborlight.tracks[session.track_id]
	track.tenant_id == input.tenant_id

	# Nested object.get — fall back cleanly when deeply optional attrs are absent.
	pii_scope := object.get(data.harborlight.tenant_config, [input.tenant_id, "pii_scope"], "none")
	pii_scope in {"minimal", "full"}
}

# ----- Rule 10: venue ops door opens (in + time.clock time-of-day) -------------

r10_venue_door_open if {
	input.action == "open_door"
	input.resource.type == "door"
	venue := door_venue(input.resource.id)
	ops_user_in_group(venue.ops_group)

	# Only during operational hours: 06:00 – 23:59 local-UTC.
	clock := time.clock([now_ns, "UTC"])
	hour := clock[0]
	hour >= 6
	hour < 24
}

door_venue(door_id) := venue if {
	some v in data.harborlight.venues
	door_id in v.door_ids
	venue := v
}

ops_user_in_group(group) if {
	input.user_id in group
}
