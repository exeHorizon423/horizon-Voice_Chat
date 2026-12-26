plugins {
    java
}

// The Paper API version for Minecraft 26.3. If the build cannot find it, change this one line
// (see https://papermc.io/downloads/paper for the exact version string).
val paperApiVersion: String = (findProperty("paperApiVersion") as String?) ?: "26.3-R0.1-SNAPSHOT"

group = "dev.horizonvoice"
version = "0.1.0"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")
}

// The pure-Java core is compiled straight into the plugin jar.
sourceSets {
    main {
        java.srcDir("../core/src/main/java")
    }
}

tasks.processResources {
    filesMatching("plugin.yml") {
        expand("version" to project.version)
    }
}

tasks.jar {
    archiveFileName.set("HorizonVoice-${project.version}.jar")
}
