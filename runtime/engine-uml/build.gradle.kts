plugins {
    `java-library`
}

dependencies {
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

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}
