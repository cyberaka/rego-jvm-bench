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

// Maven repository override. If -PmavenRepoUrl=<url> is passed on the
// command line, or MAVEN_REPO_URL=<url> is set in the environment, every
// subproject resolves dependencies from that URL instead of Maven Central.
// Useful behind a corporate proxy or an internal mirror. Default stays
// mavenCentral(). No credentials are hardcoded; callers that need auth
// supply it via standard Gradle properties (-PrepoUser=..., -PrepoPass=...)
// or ~/.gradle/gradle.properties on the build machine.
val mavenRepoUrl: String? = (findProperty("mavenRepoUrl") as String?)
        ?: System.getenv("MAVEN_REPO_URL")

allprojects {
    repositories {
        if (mavenRepoUrl != null) {
            maven { url = uri(mavenRepoUrl) }
        } else {
            mavenCentral()
        }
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
