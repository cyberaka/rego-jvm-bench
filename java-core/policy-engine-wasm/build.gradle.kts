// Embedded OPA via wasm: Endive + opa-java-wasm 2.x.
plugins {
    java
    `java-library`
}

dependencies {
    api(project(":decision-core"))
    // The SDK pulls run.endive:runtime 1.2.0 transitively; we don't force 1.3.0
    // to avoid ABI drift (opa-java-wasm 2.1.1 was built against 1.2.0).
    implementation("org.openpolicyagent:opa-java-wasm:2.1.1")
    // Jackson comes transitively but we use it directly too.
    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.0")

    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
