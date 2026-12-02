rootProject.name = "java-core"

include(
    ":decision-core",
)
val maybe = listOf("policy-engine-wasm", "policy-engine-remote", "cli",
                   "cli-native",
                   "service", "sidecar", "in-process")
for (name in maybe) {
    if (file(name).isDirectory) include(":$name")
}
