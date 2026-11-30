plugins {
    `java-library`
}

dependencies {
    api(project(":runtime:contract"))
    api(project(":runtime:distro"))
    testImplementation(libs.junit)
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}
