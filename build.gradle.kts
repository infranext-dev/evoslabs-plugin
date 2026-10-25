plugins {
    java
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

group = "com.evoslabs"
description = "Link a Paper server to EvosLabs and load workspace scripts on demand."
// CI passes -Pversion=<tag without v>; local builds stay on the snapshot line.
version = providers.gradleProperty("version").orElse("0.1.0-SNAPSHOT").get()

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://jitpack.io")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.+")
    // The plugin compiles against the newest Skript API and falls back to the
    // /sk command on older servers, so this is compile-only and never shaded.
    compileOnly("com.github.SkriptLang:Skript:2.17.1")

    testImplementation("org.junit.jupiter:junit-jupiter:5.11.0")
    testImplementation("com.google.code.gson:gson:2.14.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

tasks {
    compileJava {
        options.encoding = "UTF-8"
        options.release.set(25)
    }
    processResources {
        filesMatching(listOf("plugin.yml", "paper-plugin.yml")) {
            expand("version" to project.version)
        }
    }
    test {
        useJUnitPlatform()
        testLogging {
            events("passed", "failed", "skipped")
        }
    }
    jar {
        // A release artifact reads better as EvosLabs-1.2.3.jar than as
        // evoslabs-plugin-1.2.3.jar when it is uploaded to a server.
        archiveBaseName.set("EvosLabs")
        isReproducibleFileOrder = true
        isPreserveFileTimestamps = false
        manifest {
            attributes(
                "Implementation-Title" to "EvosLabs",
                "Implementation-Version" to project.version,
                "Implementation-Vendor" to "EvosLabs",
                "Implementation-URL" to "https://evoslabs.dev/",
            )
        }
    }

    /**
     * A local Paper server with Skript installed. The plugin jar is built and
     * copied into run/plugins automatically; pair it with MOCK_AGENT=1 on the
     * backend to exercise linking end to end.
     */
    runServer {
        minecraftVersion("26.3")
        downloadPlugins {
            modrinth("skript", "2.17.1")
        }
    }
}
