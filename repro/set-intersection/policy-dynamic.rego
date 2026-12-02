# Step 2 of the root-cause ladder. Same operators as policy.rego but the
# comprehension sources are dynamic (indexed by `input`), matching harborlight's
# rule 8 shape. If this one returns false under Endive, the dynamic-lookup is
# the trigger, not set intersection per se.
package setbug2

import rego.v1

default has_press := false

has_press if {
	user_set := {p | some p in data.users[input.uid].personas}
	sess_set := {p | some p in data.sessions[input.sid].allowed_personas}
	"press" in (user_set & sess_set)
}
