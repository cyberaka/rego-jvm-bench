# Step 3 of the root-cause ladder. Uses harborlight's exact data doc shape
# and the exact failing input, but only the r8 rule. If this returns false
# under Endive, the trigger is the data size/shape, not the operator.
package setbug3

import rego.v1

default has_press := false

has_press if {
	input.action in {"read", "view_pii"}
	input.resource.type == "session"
	session := data.harborlight.sessions[input.resource.id]
	user_set := {p | some p in data.harborlight.users[input.user_id].personas}
	sess_set := {p | some p in session.allowed_personas}
	overlap := user_set & sess_set
	"press" in overlap
}
