// PolicyEngine impl that calls a real OPA server (opa run --server) over HTTP.
// Together with decision-core's AttributeSource port this gives us contestant D:
// one Java core, engine delegated to real OPA, no wasm in the hot path.
plugins {
    java
    `java-library`
}

dependencies {
    api(project(":decision-core"))
    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.0")
}
