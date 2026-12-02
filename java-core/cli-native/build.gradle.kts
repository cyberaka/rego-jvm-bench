plugins {
    java
    application
}

dependencies {
    implementation(project(":decision-core"))
    implementation(project(":policy-engine-remote"))
    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.0")
}

application {
    mainClass.set("net.harborlight.spike.clinative.Main")
    applicationName = "cli-native"
}

// Build a GraalVM native image of the remote-engine CLI.
//
// Prereqs: GRAALVM_HOME (or JAVA_HOME) points at a GraalVM distribution whose
// bin/ holds native-image. On this repo: GraalVM CE 25.0.1, macOS x64. See
// docs/RESULTS.md §3.2 for the pinned version and download.
//
// The invocation shells out to native-image against the installDist layout,
// so the native image sees the exact same jars the JVM `cli-native` script
// would see. Reachability config lives in
// src/main/resources/META-INF/native-image/net.harborlight.spike/cli-native/
// and is picked up automatically because it is on the classpath.
tasks.register<Exec>("nativeCompile") {
    group = "build"
    description = "Build a GraalVM native image of cli-native (needs GRAALVM_HOME)"
    dependsOn("installDist")

    val installDir = layout.buildDirectory.dir("install/cli-native").get().asFile
    val outputDir = layout.buildDirectory.dir("native/nativeCompile").get().asFile
    val graalHome = System.getenv("GRAALVM_HOME") ?: System.getenv("JAVA_HOME")
            ?: error("Set GRAALVM_HOME to a GraalVM distribution with bin/native-image")

    doFirst {
        outputDir.mkdirs()
        val libDir = installDir.resolve("lib")
        val cp = libDir.listFiles()!!.filter { it.name.endsWith(".jar") }
                .joinToString(":") { it.absolutePath }
        val args = mutableListOf(
            "$graalHome/bin/native-image",
            "-cp", cp,
            "-O2",
            "-H:Name=cli-native",
            "net.harborlight.spike.clinative.Main"
        )
        // Build-time Args (e.g. --no-fallback) live in
        // src/main/resources/META-INF/native-image/.../native-image.properties
        // and are applied automatically because the resources are on the classpath.
        // Extra build-time flags (e.g. -R:MaxHeapSize=64m) via -PnativeBuildArgs=...
        if (project.hasProperty("nativeBuildArgs")) {
            val extra = (project.property("nativeBuildArgs") as String).trim()
            if (extra.isNotEmpty()) args.addAll(extra.split(" "))
        }
        workingDir = outputDir
        commandLine = args
        println("native-image: $commandLine")
    }
}
