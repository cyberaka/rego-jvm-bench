plugins {
    java
    application
}

dependencies {
    implementation(project(":decision-core"))
    implementation(project(":policy-engine-wasm"))
    implementation(project(":policy-engine-remote"))
    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.0")
    // Repro driver uses OpaPolicy directly, bypassing WasmPolicyEngine.
    implementation("org.openpolicyagent:opa-java-wasm:2.1.1")
}

application {
    mainClass.set("net.harborlight.spike.cli.Main")
    applicationName = "java-cli"
}

tasks.register<CreateStartScripts>("createBenchScripts") {
    mainClass.set("net.harborlight.spike.cli.Bench")
    applicationName = "java-bench"
    outputDir = layout.buildDirectory.dir("bench-scripts").get().asFile
    classpath = files(tasks.named("jar")) + sourceSets.main.get().runtimeClasspath
}
tasks.register<CreateStartScripts>("createReproScripts") {
    mainClass.set("net.harborlight.spike.cli.ReproSetIntersection")
    applicationName = "java-repro-setintersection"
    outputDir = layout.buildDirectory.dir("repro-scripts").get().asFile
    classpath = files(tasks.named("jar")) + sourceSets.main.get().runtimeClasspath
}
tasks.named("distZip").configure { dependsOn("createBenchScripts", "createReproScripts") }
tasks.named("distTar").configure { dependsOn("createBenchScripts", "createReproScripts") }

distributions {
    main {
        contents {
            from(tasks.named("createBenchScripts")) {
                into("bin")
                filePermissions { unix("rwxr-xr-x") }
            }
            from(tasks.named("createReproScripts")) {
                into("bin")
                filePermissions { unix("rwxr-xr-x") }
            }
        }
    }
}

if (project.hasProperty("endive130")) {
    configurations.all {
        resolutionStrategy.eachDependency {
            if (requested.group == "run.endive") {
                useVersion("1.3.0")
                because("Testing Endive 1.3.0 fix for the decision-aggregation bug.")
            }
        }
    }
}
