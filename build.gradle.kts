plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.roborazzi) apply false
}

// P3-4: single source of truth for the strict JVM compile contract. Every
// `java-library` module in this build (currently the 14 runtime/* modules)
// compiles with these flags; they used to be duplicated verbatim in each
// runtime/*/build.gradle.kts. The Android modules (:app, :accel-extension)
// never carried these flags and are deliberately not covered. A module that
// genuinely needs different options overrides them in its own script:
// module-level configureEach actions register after this one, and set()
// replaces the release value.
subprojects {
    plugins.withId("java-library") {
        tasks.withType<JavaCompile>().configureEach {
            options.encoding = "UTF-8"
            options.release.set(17)
            options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
        }
    }
}

// Windows hosts whose ANSI code page is not UTF-8 (for example CP936) force a
// split: Gradle writes the worker @argfile with the daemon's default charset,
// while the java launcher expands it with the native code page. The daemon
// therefore keeps its default charset native (see gradle.properties) so both
// sides agree, which is what makes a non-ASCII checkout path buildable at all.
// Test JVMs are separate processes and are pinned to UTF-8 here so test
// behaviour never depends on the host locale.
subprojects {
    tasks.withType<Test>().configureEach {
        jvmArgs("-Dfile.encoding=UTF-8")
    }
}

// PVM-09: both embedded and extension builds must put the pairing marker in
// the SAME APK as the verified compiler. No inputs => no task or asset.
abstract class StagePvmPairing : Exec() {
    @get:OutputDirectory
    abstract val generatedAssets: DirectoryProperty
}

subprojects {
    plugins.withId("com.android.application") {
        val compiler = providers.gradleProperty("orchestella.pvmCompiler.libDir")
            .orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { rootProject.file(it) }
        val payload = providers.gradleProperty("orchestella.fastlane.payloadLibDir")
            .orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { rootProject.file(it) }
        if (compiler != null && payload != null) {
            val python = providers.environmentVariable("PYTHON").orNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (System.getProperty("os.name").lowercase().contains("windows")) "python" else "python3"
            val tools = rootProject.file("tools/pvm-compiler")
            val revision = providers.exec {
                workingDir(rootProject.projectDir)
                commandLine("git", "rev-parse", "--verify", "HEAD")
            }.standardOutput.asText.map { it.trim() }
            extensions.getByType<com.android.build.api.variant.ApplicationAndroidComponentsExtension>()
                .onVariants { variant ->
                    val output = variant.outputs.single()
                    val identity = variant.applicationId.zip(output.versionCode) { id, code -> "$id:$code" }
                        .zip(output.versionName) { id, name -> "$id:$name" }
                        .zip(revision) { id, sha -> "$id:${variant.name}:$sha" }
                    val stage = tasks.register<StagePvmPairing>(
                        "stagePvmPairing" + variant.name.replaceFirstChar { it.uppercaseChar() },
                    ) {
                        inputs.dir(compiler)
                        inputs.dir(payload)
                        inputs.files(tools.resolve("stage_pairing.py"), tools.resolve("assemble_payload_libs.py"))
                        inputs.property("buildIdentity", identity)
                        generatedAssets.set(layout.buildDirectory.dir("generated/pvmPairing/${variant.name}/assets"))
                        doFirst {
                            commandLine(
                                python, "-B", tools.resolve("stage_pairing.py"),
                                "--compiler", compiler, "--payload", payload,
                                "--identity", identity.get(), "--output", generatedAssets.get().asFile,
                            )
                        }
                    }
                    variant.sources.assets?.addGeneratedSourceDirectory(stage, StagePvmPairing::generatedAssets)
                }
        }
    }
}
