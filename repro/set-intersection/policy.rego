# Minimal repro of the Endive-vs-OPA-wasm divergence on set intersection.
#
# Expected (per OPA rego interpreter and OPA's own wasm target): has_press = true
# Observed: Endive 1.2.0 (via org.openpolicyagent:opa-java-wasm:2.1.1) returns false.
package setbug

import rego.v1

default has_press := false

has_press if {
	user_set := {p | some p in data.users.abhi.personas}
	sess_set := {p | some p in data.sessions.s1.allowed_personas}
	"press" in (user_set & sess_set)
}
