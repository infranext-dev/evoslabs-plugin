plugins {
    java
    id("xyz.jpenilla.run-paper") version "3.1.0"
    id("com.gradleup.shadow") version "9.6.1"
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

val oldestApi = configurations.create("oldestApi")
val forwardApi = configurations.create("forwardApi")

dependencies {
    compileOnly("org.jetbrains:annotations:24.1.0")
    implementation("com.google.code.gson:gson:2.14.0")
    "oldestApi"("io.papermc.paper:paper-api:1.21-R0.1-SNAPSHOT")
    "oldestApi"("com.github.SkriptLang:Skript:2.9.0")
    "forwardApi"("io.papermc.paper:paper-api:26.3.build.278-stable")
    "forwardApi"("com.github.SkriptLang:Skript:2.17.2")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The main and test classpaths compile and run against the oldest supported
// Paper/Skript pair; the separate forward compile below proves the same
// sources still build against the pinned current pair. Paper and Skript stay
// off the plugin runtime classpath: they are compile-only and never shaded.
configurations.compileClasspath.get().extendsFrom(oldestApi)
configurations.testCompileClasspath.get().extendsFrom(oldestApi)
configurations.testRuntimeClasspath.get().extendsFrom(oldestApi)

val forwardCompileClasspath = configurations.create("forwardCompileClasspath") {
    extendsFrom(configurations.implementation.get(), configurations.compileOnly.get(), forwardApi)
}

val compileForwardJava by tasks.registering(JavaCompile::class) {
    source = sourceSets.main.get().java
    classpath = forwardCompileClasspath
    destinationDirectory.set(layout.buildDirectory.dir("classes/java/forward"))
    options.release.set(21)
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

// One bytecode line for every compile task: Java 21 (class major 65).
tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(21)
}

fun registerTestLauncher(name: String, javaMajor: Int) {
    tasks.register<Test>(name) {
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        javaLauncher.set(javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(javaMajor))
        })
        useJUnitPlatform()
        testLogging {
            events("passed", "failed", "skipped")
        }
    }
}

registerTestLauncher("testJava21", 21)
registerTestLauncher("testJava25", 25)
tasks.check { dependsOn(compileForwardJava, "testJava21", "testJava25") }

tasks {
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
     * copied into run/plugins automatically; point config.yml at a local test
     * API server to exercise linking end to end.
     */
    runServer {
        minecraftVersion("26.3")
        downloadPlugins {
            modrinth("skript", "2.17.1")
        }
    }
}

tasks.jar {
    archiveClassifier.set("plain")
}

tasks.shadowJar {
    archiveBaseName.set("EvosLabs")
    archiveClassifier.set("")
    relocate("com.google.gson", "com.evoslabs.plugin.libs.gson")
    dependencies {
        include(dependency("com.google.code.gson:gson:2.14.0"))
    }
}

tasks.build { dependsOn(tasks.shadowJar) }

// Live-verification row preparation tasks (writes launch descriptors under
// build/live/ only; never launches a server).
apply(from = "gradle/live-verification.gradle.kts")
