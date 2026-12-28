plugins {
    java
}

// Paper 26.x publishes its API as 26.<minor>.build.<N> and needs Java 25.
val paperApiVersion: String = (findProperty("paperApiVersion") as String?) ?: "26.3.build.+"

group = "dev.horizonvoice"
version = "0.3.0"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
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
