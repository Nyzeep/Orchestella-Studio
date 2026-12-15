plugins {
    java
}

repositories {
    // Prefer Google's official Maven Central mirror before mavenCentral() so
    // uncached CI containers do not fail with HTTP 429 from repo.maven.apache.org.
    // Every artifact remains SHA-256 verified by guest-assets/gradle/verification-metadata.xml.
    maven {
        url = uri("https://maven-central.storage-download.googleapis.com/maven2")
    }
    mavenCentral()
}

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
    systemProperty("guestAssetsProjectDir", projectDir.absolutePath)
}

tasks.jar {
    archiveFileName = "guest-assets-tools.jar"
    manifest {
        attributes["Main-Class"] = "io.github.nyzeep.orchestella.guestassets.GuestAssetsTool"
    }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
