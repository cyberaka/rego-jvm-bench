// Root build for rego-jvm-spike's Java side.
//
// decision-core is plain Java with no framework deps (ports only).
// policy-engine-wasm pulls in org.openpolicyagent:opa-java-wasm which transitively
// brings in run.endive.
// cli is the export tool that mirrors go-baseline's "export" subcommand so the
// A/B decisions.jsonl are directly diffable.

plugins {
    java
}

allprojects {
    repositories {
        mavenCentral()
    }
}

subprojects {
    apply(plugin = "java")

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(25))
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}
