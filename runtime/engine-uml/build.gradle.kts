plugins {
    `java-library`
}

dependencies {
    api(project(":runtime:capability"))
    api(project(":runtime:contract"))
    api(project(":runtime:distro"))
    testImplementation(libs.junit)
}

// Use the same tracked init script as the app's guest_init packaging task.
tasks.processTestResources {
    from(rootProject.file("guest-assets/initramfs/init")) {
        rename { "guest_init" }
    }
}

// W03-01: guest-assets/shell is the single authoritative source for the guest
// shell environment. QEMU embeds those files through sync-guest-init.py and the
// APK asset sync; UML must not keep a hand-maintained text-block copy. This task
// compiles the exact bytes into generated Java constants, so the same content is
// available on the JVM and inside the APK without depending on library-module
// Java resources (which AGP does not package for plain java-library modules).
val guestShellAssetDir = rootProject.layout.projectDirectory.dir("guest-assets/shell")
val guestShellGeneratedDir = layout.buildDirectory.dir("generated/sources/guestShell/java")

val guestShellScripts = mapOf(
    "PROMPT" to "orchestella-prompt.sh",
    "ENV" to "00-orchestella-env.sh",
    "GRAPHICS" to "10-orchestella-graphics.sh",
    "TERMINAL" to "20-orchestella-terminal-integration.sh",
    "ALIASES" to "aliases.sh",
)

/** Escapes one script into a pure-ASCII Java string literal. */
fun escapeGuestShellScript(scriptName: String, text: String): String {
    require(!text.contains('\r')) {
        "guest shell script must use LF line endings only: $scriptName"
    }
    val out = StringBuilder(text.length + 32)
    for (ch in text) {
        when {
            ch == '\\' -> out.append("\\\\")
            ch == '"' -> out.append("\\\"")
            ch == '\n' -> out.append("\\n")
            ch == '\t' -> out.append("\\t")
            ch.code in 0x20..0x7E -> out.append(ch)
            // Escape everything else, including the prompt glyphs ❯ / ✘, so the
            // generated file stays ASCII and cannot be mangled by a toolchain
            // encoding default.
            else -> out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
        }
    }
    return out.toString()
}

val generateGuestShellSources = tasks.register("generateGuestShellSources") {
    val sourceDir = guestShellAssetDir.asFile
    val outputDir = guestShellGeneratedDir
    inputs.files(guestShellScripts.values.map { File(sourceDir, it) })
        .withPropertyName("guestShellScripts")
    outputs.dir(outputDir).withPropertyName("generatedSources")

    doLast {
        val packageDir = outputDir.get().asFile
            .resolve("io/github/nyzeep/orchestella/runtime/engineuml")
        packageDir.mkdirs()
        val body = StringBuilder(16 * 1024)
        body.append("package io.github.nyzeep.orchestella.runtime.engineuml;\n\n")
        body.append("/**\n")
        body.append(" * GENERATED FILE - do not edit.\n")
        body.append(" *\n")
        body.append(" * <p>Verbatim bytes of the authoritative {@code guest-assets/shell/*.sh} assets,\n")
        body.append(" * produced by {@code :runtime:engine-uml:generateGuestShellSources}. Editing a shell\n")
        body.append(" * script means editing the asset; this class only mirrors it, so the QEMU and UML\n")
        body.append(" * paths cannot drift apart.\n")
        body.append(" */\n")
        body.append("final class UmlGuestShellScriptSource {\n")
        body.append("    private UmlGuestShellScriptSource() {}\n\n")
        for ((constant, fileName) in guestShellScripts) {
            val file = File(sourceDir, fileName)
            check(file.isFile) { "missing authoritative guest shell script: $file" }
            val text = file.readText(Charsets.UTF_8)
            check(text.isNotEmpty()) { "empty authoritative guest shell script: $file" }
            body.append("    /** {@code guest-assets/shell/").append(fileName).append("} */\n")
            body.append("    static final String ").append(constant).append(" = \"")
            body.append(escapeGuestShellScript(fileName, text))
            body.append("\";\n\n")
        }
        body.append("}\n")
        packageDir.resolve("UmlGuestShellScriptSource.java").writeText(
            body.toString(),
            Charsets.US_ASCII,
        )
    }
}

sourceSets["main"].java.srcDir(guestShellGeneratedDir)

tasks.named<JavaCompile>("compileJava") {
    dependsOn(generateGuestShellSources)
    options.encoding = "UTF-8"
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

