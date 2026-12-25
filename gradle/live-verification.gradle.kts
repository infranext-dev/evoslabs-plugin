// Task 9 live-verification row preparation (binding controller ruling B1).
//
// This script intentionally does NOT use run-paper's RunServer task, its
// resolver, or any generateLaunchScript/run.sh surface (absent from the pinned
// run-paper 3.1.0). Instead it registers harness-local *preparation* tasks named
// exactly live1_21, live1_21_4, live1_21_11, and live26_3. Each task:
//   - depends on the exact empty-classifier shadowJar,
//   - selects the row's Java toolchain,
//   - writes a machine-readable launch descriptor under ignored build/live/<row>/
//     carrying the row/task, the pinned official artifact coordinates, the
//     resolved Java launcher, and the shadowJar path.
// Preparation never launches a server. scripts/live_verify.py reads the
// descriptor, independently re-verifies the pinned coordinates against the
// official metadata, downloads/verifies the exact artifacts, and only then
// launches Paper directly as a managed Java subprocess.

import groovy.json.JsonOutput
import org.gradle.api.tasks.bundling.Jar
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService

val liveToolchains = extensions.getByType<JavaToolchainService>()
val liveShadowJar = tasks.named<Jar>("shadowJar")

fun registerLiveRow(
    taskName: String,
    row: String,
    javaVersion: Int,
    paperVersion: String,
    paperBuild: Int,
    paperName: String,
    paperSha256: String,
    paperSize: Long,
    skriptVersion: String,
    skriptName: String,
    skriptSha256: String,
    skriptSize: Long,
) {
    val launcher = liveToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(javaVersion))
    }
    // Official artifact locations (B1 pinned table). Paper binaries are only ever
    // fetched from the metadata-provided URL on exact host fill-data.papermc.io;
    // Skript from the official GitHub release asset (GitHub's own redirect to
    // release-assets.githubusercontent.com is authorized).
    val paperUrl =
        "https://fill-data.papermc.io/v1/objects/$paperSha256/$paperName"
    val skriptUrl =
        "https://github.com/SkriptLang/Skript/releases/download/$skriptVersion/$skriptName"

    tasks.register(taskName) {
        group = "live verification"
        description =
            "Write the $row live launch descriptor (preparation only; no server launch)."
        dependsOn(liveShadowJar)
        val rowDir = layout.buildDirectory.dir("live/$row")
        val descriptorFile = rowDir.map { it.file("launch-descriptor.json") }
        inputs.property("row", row)
        inputs.property("paperBuild", paperBuild)
        inputs.property("skriptVersion", skriptVersion)
        outputs.file(descriptorFile)
        doLast {
            val jarFile = liveShadowJar.get().archiveFile.get().asFile
            val javaExecutable = launcher.get().executablePath.asFile.absolutePath
            val runDirectory = rowDir.get().dir("server").asFile.absolutePath
            val descriptor = linkedMapOf<String, Any?>(
                "row" to row,
                "task" to taskName,
                "java" to linkedMapOf<String, Any?>(
                    "languageVersion" to javaVersion,
                    "executable" to javaExecutable,
                ),
                "pluginJar" to jarFile.absolutePath,
                "runDirectory" to runDirectory,
                "paper" to linkedMapOf<String, Any?>(
                    "version" to paperVersion,
                    "build" to paperBuild,
                    "name" to paperName,
                    "sha256" to paperSha256,
                    "size" to paperSize,
                    "url" to paperUrl,
                    "metadataUrl" to
                        "https://fill.papermc.io/v3/projects/paper/versions/$paperVersion/builds",
                ),
                "skript" to linkedMapOf<String, Any?>(
                    "version" to skriptVersion,
                    "name" to skriptName,
                    "sha256" to skriptSha256,
                    "size" to skriptSize,
                    "url" to skriptUrl,
                    "metadataUrl" to
                        "https://api.github.com/repos/SkriptLang/Skript/releases/tags/$skriptVersion",
                ),
            )
            val out = descriptorFile.get().asFile
            out.parentFile.mkdirs()
            out.writeText(JsonOutput.toJson(descriptor) + "\n")
            logger.lifecycle("live descriptor written: ${out.absolutePath}")
        }
    }
}

// Oldest candidate floor: Paper 1.21 build 130 / Java 21 / Skript 2.9.0.
registerLiveRow(
    taskName = "live1_21",
    row = "1.21",
    javaVersion = 21,
    paperVersion = "1.21",
    paperBuild = 130,
    paperName = "paper-1.21-130.jar",
    paperSha256 = "ab9bb1afc3cea6978a0c03ce8448aa654fe8a9c4dddf341e7cbda1b0edaa73f5",
    paperSize = 49049109L,
    skriptVersion = "2.9.0",
    skriptName = "Skript-2.9.0.jar",
    skriptSha256 = "966d09b95c45966d256ab93e0951baf29f10e6f949fddb1b8e91c916b4a28740",
    skriptSize = 3340673L,
)

// Pre-2.11 row: Paper 1.21.4 build 232 / Java 21 / Skript 2.10.0.
registerLiveRow(
    taskName = "live1_21_4",
    row = "1.21.4",
    javaVersion = 21,
    paperVersion = "1.21.4",
    paperBuild = 232,
    paperName = "paper-1.21.4-232.jar",
    paperSha256 = "5ee4f542f628a14c644410b08c94ea42e772ef4d29fe92973636b6813d4eaffc",
    paperSize = 51437498L,
    skriptVersion = "2.10.0",
    skriptName = "Skript-2.10.0.jar",
    skriptSha256 = "ac2a094c1426cee1a7186744bdcc28ec8413679465c82486d59efa434a5933aa",
    skriptSize = 3833334L,
)

// Latest 1.21 patch row: Paper 1.21.11 build 133 / Java 21 / Skript 2.17.2.
registerLiveRow(
    taskName = "live1_21_11",
    row = "1.21.11",
    javaVersion = 21,
    paperVersion = "1.21.11",
    paperBuild = 133,
    paperName = "paper-1.21.11-133.jar",
    paperSha256 = "2b1e11c038d4ea44d7932c3bbd00c41b120f7e5b7824dd008fdc4dd18e5e8db1",
    paperSize = 54844192L,
    skriptVersion = "2.17.2",
    skriptName = "Skript-2.17.2.jar",
    skriptSha256 = "046d28f809b1d8834dad34ea91d727e4b25e8a2b587cbb9c80bd98482659866a",
    skriptSize = 5486335L,
)

// Current Paper row: Paper 26.3 build 278 / Java 25 / Skript 2.17.2.
registerLiveRow(
    taskName = "live26_3",
    row = "26.3",
    javaVersion = 25,
    paperVersion = "26.3",
    paperBuild = 278,
    paperName = "paper-26.3-278.jar",
    paperSha256 = "4f241ca112ac83c862ef6ccb06fa9b6f89a2e65a3ca20d0d3e0ab90815683a80",
    paperSize = 55330203L,
    skriptVersion = "2.17.2",
    skriptName = "Skript-2.17.2.jar",
    skriptSha256 = "046d28f809b1d8834dad34ea91d727e4b25e8a2b587cbb9c80bd98482659866a",
    skriptSize = 5486335L,
)
