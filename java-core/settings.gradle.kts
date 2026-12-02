rootProject.name = "java-core"

include(
    ":decision-core",
)
val maybe = listOf("policy-engine-wasm", "policy-engine-remote", "cli",
                   "service", "sidecar", "in-process")
for (name in maybe) {
    if (file(name).isDirectory) include(":$name")
}
