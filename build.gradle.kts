import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.zip.GZIPInputStream
import org.gradle.api.provider.Provider

plugins {
    kotlin("jvm") version "2.2.21"
    id("net.minecraftforge.gradle") version "6.0.24"
}

val minecraftVersion = "1.20.1"
val forgeVersion = "47.4.22" // Shared gameplay-notices provider's supported Forge baseline.
val visualValidationRun = providers.gradleProperty("tracesVisual").orNull == "true"
val shaderCompatibilityValidation = providers.gradleProperty("tracesShaderCompat").orNull == "true"
val observationFixture = providers.gradleProperty("tracesObservationFixture").orNull == "true"
val observationRunDir = providers.gradleProperty("tracesRunDir").orNull
val observationTwoClients = providers.gradleProperty("tracesTwoClients").orNull == "true"
val observationPort = providers.gradleProperty("tracesFixturePort").getOrElse("25585")
val observationRoot = if (observationFixture) {
    require(observationRunDir == null && !visualValidationRun) { "Observation requires its own fixture root, not tracesRunDir or tracesVisual" }
    require(observationPort.toIntOrNull()?.takeIf { it in 1..65535 }?.toString() == observationPort) { "Invalid observation port" }
    val root = Path.of(providers.gradleProperty("tracesFixtureRoot").orNull ?: error("Missing -PtracesFixtureRoot"))
    val attempts = layout.buildDirectory.dir("qualification/attempts").get().asFile.toPath().toAbsolutePath().normalize()
    require(root.isAbsolute && root == root.normalize() && root.fileName.toString() == "native" &&
        root.parent?.parent == attempts && UUID.fromString(root.parent.fileName.toString()).toString() == root.parent.fileName.toString() &&
        Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) && root.toRealPath() == root) {
        "Observation must use a real, allocated $attempts/<uuid>/native"
    }
    for (name in listOf("server", "client", "client-a", "client-b")) {
        val working = root.resolve(name)
        require(working.toFile().canonicalFile == working.toFile() &&
            (!Files.exists(working, LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(working, LinkOption.NOFOLLOW_LINKS))) {
            "Observation directory must not alias another world: $working"
        }
    }
    root
} else null
val echoPrototypeEnabled = providers.gradleProperty("tracesModCacheDir").isPresent

fun requestedVisualRun(): Path {
    val run = Path.of(providers.gradleProperty("tracesVisualRunDir").orNull
        ?: error("Specify an allocated -PtracesVisualRunDir under build/visual-validation/attempt-*/run"))
    val attempts = layout.buildDirectory.dir("visual-validation").get().asFile.toPath().toAbsolutePath().normalize()
    require(run.isAbsolute && run == run.normalize() && run.fileName.toString() == "run" &&
        run.parent?.parent == attempts && Regex("attempt-[A-Za-z0-9]{10}").matches(run.parent.fileName.toString())) {
        "Visual validation must use a unique attempt under $attempts"
    }
    return run
}

val visualRun = if (visualValidationRun) {
    require(!observationFixture && observationRunDir == null) { "Visual validation cannot use an observation run directory" }
    requestedVisualRun()
} else null

base {
    archivesName.set("player-footprints-and-death-echoes")
}

version = "0.1.0"
group = "com.goodcontent"

java.toolchain.languageVersion.set(JavaLanguageVersion.of(17))

repositories {
    mavenCentral()
    maven("https://maven.minecraftforge.net")
    maven("https://thedarkcolour.github.io/KotlinForForge/")
    maven("https://www.cursemaven.com") { content { includeGroup("curse.maven") } }
    providers.gradleProperty("tracesModCacheDir").orNull?.let { modCacheDir ->
        flatDir {
            dirs(file(modCacheDir))
        }
    }
    if (shaderCompatibilityValidation) {
        flatDir {
            dirs(layout.buildDirectory.dir("shader-compat/deps"))
        }
    }
}

fun betterContentJar(repository: String, artifact: String): Provider<java.io.File> = providers.provider {
    val directory = providers.environmentVariable("BC_CUSTOM_MOD_JAR_DIR").orNull
    require(directory == null || directory.isNotBlank()) { "BC_CUSTOM_MOD_JAR_DIR must not be blank" }
    val jar = if (directory == null) file("../$repository/build/libs/$artifact") else file(directory).resolve(artifact)
    require(jar.isFile) { "Missing Good Content provider $artifact at $jar; build $repository first or set BC_CUSTOM_MOD_JAR_DIR" }
    jar
}

val gameplayNoticesJar = files(betterContentJar("hud-notification-library", "hud-notification-library-1.0.1.jar"))

dependencies {
    minecraft("net.minecraftforge:forge:${minecraftVersion}-${forgeVersion}")
    compileOnly(gameplayNoticesJar)
    runtimeOnly(gameplayNoticesJar)
    testImplementation(gameplayNoticesJar)
    implementation("thedarkcolour:kotlinforforge:4.12.0")
    compileOnly(fg.deobf("curse.maven:quark-243121:6427817"))
    compileOnly(fg.deobf("curse.maven:zeta-968868:7335229"))
    if (shaderCompatibilityValidation) {
        runtimeOnly(fg.deobf("shader.compat:embeddium:0.3.31+mc1.20.1"))
        runtimeOnly(fg.deobf("shader.compat:oculus-mc1.20.1:1.8.0"))
    }
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
}

sourceSets {
    // Compile the Robot capture assertions and their image/diagnostic regressions with the JVM suite.
    named("test") { java.srcDir("scripts/visual-validation") }
    create("echoPrototype") {
        compileClasspath += sourceSets["main"].output + sourceSets["main"].compileClasspath
        runtimeClasspath += sourceSets["main"].output + sourceSets["main"].runtimeClasspath + output
        kotlin {
            setSrcDirs(listOf("src/echoPrototype/kotlin"))
        }
        resources {
            setSrcDirs(listOf("src/echoPrototype/resources"))
        }
    }

    create("gametest") {
        compileClasspath += sourceSets["main"].output + sourceSets["main"].compileClasspath + sourceSets["test"].runtimeClasspath
        runtimeClasspath += sourceSets["main"].output + sourceSets["test"].runtimeClasspath + sourceSets["main"].runtimeClasspath + sourceSets["gametest"].output
        kotlin {
            setSrcDirs(listOf("src/gametest/kotlin"))
        }
        resources {
            setSrcDirs(listOf("src/gametest/resources"))
        }
    }
}

// Give the separate native probes the same internal access as unit tests,
// without exposing the receipt protocol as a public API.
kotlin.target.compilations.getByName("gametest").associateWith(kotlin.target.compilations.getByName("main"))
configurations["gametestImplementation"].extendsFrom(configurations["testImplementation"])
configurations["echoPrototypeImplementation"].extendsFrom(configurations["implementation"])
configurations["echoPrototypeRuntimeOnly"].extendsFrom(configurations["runtimeOnly"])

dependencies {
    if (echoPrototypeEnabled) {
        "echoPrototypeRuntimeOnly"(fg.deobf("echo.prototype:Zeta:1.0-31"))
        "echoPrototypeRuntimeOnly"(fg.deobf("echo.prototype:Quark:4.0-462"))
        "echoPrototypeImplementation"(fg.deobf("echo.prototype:player-animation-lib-forge:1.0.2-rc1+1.20"))
        testImplementation(sourceSets["echoPrototype"].output)
    }
}

if (!echoPrototypeEnabled) {
    sourceSets["test"].kotlin.exclude("**/EchoPrototypeTest.kt")
    tasks.configureEach {
        if (name != "verifyEchoPrototype" && name.contains("EchoPrototype", ignoreCase = true)) enabled = false
    }
}

// Every native attempt is retained independently; never reset the shared client run/saves.
val nativeRunDirectory = project.file("run-gametest/attempts/${UUID.randomUUID()}")

minecraft {
    mappings("official", minecraftVersion)

    runs {
        val baseClient = create("client") {
            workingDirectory(visualRun?.toFile() ?: observationRoot?.resolve("client")?.toFile() ?: project.file(observationRunDir ?: "run"))
            if (observationRoot != null) {
                property("traces.observationFixture", "true")
                property("traces.observationTwoClients", observationTwoClients.toString())
                jvmArgs("-Xmx2G", "-XX:ActiveProcessorCount=2")
                args("--quickPlayMultiplayer", "127.0.0.1:$observationPort", "--width", "1280", "--height", "720")
            }
            if (visualValidationRun) {
                args("--quickPlaySingleplayer", "Traces Visual", "--width", "1280", "--height", "720")
                property("traces.visualValidation", "true")
                property("traces.visualFixtureRun", checkNotNull(visualRun).toString())
            }
            if (shaderCompatibilityValidation) {
                property("mixin.env.remapRefMap", "true")
                property("mixin.env.refMapRemappingFile", project.file("build/createSrgToMcp/output.srg").absolutePath)
            }
            property("forge.logging.markers", "REGISTRIES")
            property("forge.logging.console.level", "debug")
            mods {
                create("footprints_and_death_echoes") {
                    source(sourceSets["main"])
                    source(sourceSets["test"])
                }
            }
        }

        create("echoPrototypeClient") {
            parent(baseClient)
            workingDirectory(project.file("build/echo-prototype-run"))
            args("--quickPlaySingleplayer", "Echo Prototype", "--width", "1280", "--height", "720")
            property("traces.echoPrototype", "true")
            property("traces.visualValidation", "true")
            property("mixin.env.remapRefMap", "true")
            property("mixin.env.refMapRemappingFile", project.file("build/createSrgToMcp/output.srg").absolutePath)
            property("forge.logging.console.level", "info")
            mods {
                create("footprints_and_death_echoes_echo_prototype") {
                    source(sourceSets["echoPrototype"])
                }
            }
        }

        create("server") {
            workingDirectory(observationRoot?.resolve("server")?.toFile() ?: project.file(observationRunDir ?: "run"))
            if (observationRoot != null) {
                property("traces.observationFixture", (!observationTwoClients).toString())
                property("traces.observationFixtureRoot", observationRoot.toString())
                property("traces.observationTwoClients", observationTwoClients.toString())
                jvmArgs("-Xmx2G", "-XX:ActiveProcessorCount=2")
            }
            args("--nogui")
            property("forge.logging.markers", "REGISTRIES")
            property("forge.logging.console.level", "debug")
            mods {
                create("footprints_and_death_echoes") {
                    source(sourceSets["main"])
                    source(sourceSets["test"])
                }
            }
        }

        create("gameTestServer") {
            workingDirectory(nativeRunDirectory)
            args("--nogui")
            property("forge.enabledGameTestNamespaces", "footprints_and_death_echoes")
            property("forge.logging.markers", "REGISTRIES")
            property("forge.logging.console.level", "debug")
            mods {
                create("footprints_and_death_echoes") {
                    source(sourceSets["main"])
                    source(sourceSets["gametest"])
                }
            }
        }
    }
}

fun copyClosedVisualTemplate(destination: Path, excludes: List<String>) {
    val source = project.file("run/saves/New World").toPath().toAbsolutePath().normalize()
    require(Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS) && source.toRealPath() == source) {
        "Provide a complete, closed disposable source save at $source"
    }
    val level = source.resolve("level.dat")
    val lock = source.resolve("session.lock")
    require(Files.isRegularFile(level, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS)) {
        "Source fixture requires a readable level.dat and its vanilla session.lock"
    }
    FileChannel.open(lock, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
        val session = channel.tryLock() ?: throw GradleException("Close the source save before copying: $source")
        session.use {
            GZIPInputStream(Files.newInputStream(level, LinkOption.NOFOLLOW_LINKS)).use { stream ->
                check(stream.read() == 10) { "Incomplete level.dat NBT root in $source" }
                val buffer = ByteArray(8192)
                var readTotal = 1
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    readTotal += count
                    check(readTotal <= 16 * 1024 * 1024) { "Source fixture level.dat exceeds its read bound" }
                }
            }
            Files.walk(source).use { paths -> check(paths.noneMatch(Files::isSymbolicLink)) { "Source fixture contains an alias" } }
            Files.createDirectories(destination.parent)
            Files.createDirectory(destination) // refuse stale destinations; never update an old world in place
            project.copy {
                from(source.toFile())
                into(destination.toFile())
                exclude(excludes)
            }
            check(Files.isRegularFile(destination.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)) { "Fixture copy omitted level.dat" }
        }
    }
}

tasks {
    jar {
        // Keep the development artifact from ever sharing the pack-facing filename.
        // ForgeGradle's reobfJar consumes this classifier just fine, while the
        // staged runtime JAR below remains the only unclassified artifact.
        archiveClassifier.set("dev")
    }

    withType<JavaCompile> {
        options.encoding = "UTF-8"
    }

    test {
        useJUnitPlatform()
    }

    withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            freeCompilerArgs.add("-Xjsr305=strict")
        }
    }

    register("verifyFast") {
        group = "verification"
        description = "Compile + unit checks for fast feedback"
        dependsOn("compileKotlin", "compileJava", "test", "verifyNativeSetup")
    }

    register("verifyEchoPrototype") {
        group = "verification"
        description = "Compile the non-shipping echo prototype and run its focused codec tests"
        if (echoPrototypeEnabled) dependsOn("compileEchoPrototypeKotlin", "test")
        else doFirst { throw GradleException("verifyEchoPrototype requires -PtracesModCacheDir with the pinned prototype dependencies") }
    }

    register("prepareEchoPrototypeWorld") {
        group = "verification"
        description = "Prepare the disposable one-world echo prototype client"
        doLast {
            copyClosedVisualTemplate(layout.buildDirectory.dir("echo-prototype-run/saves/Echo Prototype").get().asFile.toPath(),
                listOf("session.lock", "data/traces/**", "data/footprints_and_death_echoes/**"))
            val options = layout.buildDirectory.file("echo-prototype-run/options.txt").get().asFile
            options.parentFile.mkdirs()
            if (!options.exists()) options.writeText("tutorialStep:none\n")
        }
    }

    register("headlessGameTest") {
        group = "verification"
        description = "Run dedicated-server gametests headless"
        dependsOn("runGameTestServer")
    }

    register<Copy>("prepareGametestStructures") {
        from("src/gametest/resources/gameteststructures")
        into(nativeRunDirectory.resolve("gameteststructures"))
        include("*.snbt")
    }

    register("verifyFull") {
        group = "verification"
        description = "Fast verify and headless GameTest"
        dependsOn("verifyFast", "verifyNativeDiagnostics")
    }

    register("prepareVisualValidation") {
        group = "verification"
        description = "Create a new, trace-clean visual validation attempt; never reuses a destination"
        doLast {
            val run = requestedVisualRun()
            require(run.parent.toRealPath() == run.parent) { "Visual attempt parent may not use an alias" }
            Files.createDirectory(run) // CREATE_NEW semantics; never copy into an existing run.
            val runDir = run.toFile()
            val world = run.resolve("saves/Traces Visual")
            copyClosedVisualTemplate(world, listOf("session.lock", ".traces-disposable-fixture", "data/traces/**",
                "data/footprints_and_death_echoes/**", "data/footprints_and_death_echoes_death_traces.dat*",
                "data/footprints_and_death_echoes_annotation_updates.dat*"))
            val clientConfig = runDir.resolve("config/footprints_and_death_echoes-client.toml")
            clientConfig.parentFile.mkdirs()
            clientConfig.writeText("""
                revealByDefault = false
                maxRenderDistance = 16
                recencyWindowMinutes = 20
                annotationLabelDistance = 32
                visualDiagnostics = true
            """.trimIndent() + "\n")
            val serverConfig = runDir.resolve("saves/Traces Visual/serverconfig/footprints_and_death_echoes-server.toml")
            serverConfig.parentFile.mkdirs()
            serverConfig.writeText("""
                saveQueueMax = 64
                shardCacheSize = 128
                referenceDensity = 8.0
                minVisibleAlpha = 0.07
                maxRenderDistance = 32
                rainExposureFactor = 0.91
                devVisualFixture = true
            """.trimIndent() + "\n")
            Files.writeString(world.resolve(".traces-disposable-fixture"), "traces-visual-fixture-v1\n${run.parent.fileName}\n",
                StandardOpenOption.CREATE_NEW)
        }
    }
}

tasks.matching { it.name == "runClient" && visualValidationRun }.configureEach {
    doFirst {
        val run = checkNotNull(visualRun)
        val world = run.resolve("saves/Traces Visual")
        check(world.toRealPath() == world && Files.isRegularFile(world.resolve(".traces-disposable-fixture"), LinkOption.NOFOLLOW_LINKS)) {
            "Run prepareVisualValidation for this attempt before launching the client"
        }
    }
}

tasks.matching { observationFixture && it.name in setOf("runServer", "runClient", "runEchoPrototypeClient") }.configureEach {
    doFirst { error("Export observation launches and use the runner's disposable world and loopback preflight") }
}

val reobfuscatedJar = layout.buildDirectory.file("reobfJar/output.jar") // ForgeGradle 6.0.24 workDir for the producer
tasks.matching { it.name == "reobfJar" }.configureEach { outputs.file(reobfuscatedJar) }
val stageRuntimeJar by tasks.registering {
    group = "build"
    description = "Stages the required reobfuscated runtime jar under the canonical pack filename."
    val reobfRuntime = tasks.named("reobfJar") // ForgeGradle creates this during project evaluation.
    val source = reobfRuntime.flatMap { reobfuscatedJar }
    val destination = layout.buildDirectory.file("libs/player-footprints-and-death-echoes-$version.jar")
    dependsOn(reobfRuntime)
    inputs.file(source)
    outputs.file(destination)
    doLast {
        val produced = source.get().asFile
        val staged = destination.get().asFile
        require(produced.isFile && produced.length() > 0) { "Missing reobfuscated runtime JAR at $produced" }
        produced.copyTo(staged, overwrite = true)
        check(Files.mismatch(produced.toPath(), staged.toPath()) == -1L) { "Staged runtime JAR differs from its producer" }
    }
}

tasks.named("assemble") {
    dependsOn(stageRuntimeJar)
}

val verifyNativeSetup by tasks.registering(Exec::class) {
    commandLine("python3", "-B", "-m", "unittest", "discover", "-s", "scripts", "-p", "test_*.py")
}
val prepareNativeProperties by tasks.registering(Exec::class) {
    commandLine("python3", "-B", "scripts/ensure_native_properties.py", nativeRunDirectory.absolutePath)
}
val verifyNativeDiagnostics by tasks.registering(Exec::class) {
    dependsOn("headlessGameTest")
    commandLine("python3", "-B", "scripts/verify_native_log.py", nativeRunDirectory.resolve("logs/latest.log").absolutePath)
}
tasks.matching {
    it.name == "runGameTestServer" || it.name.contains("RunGameTestServer") ||
        it.name in setOf("prepareGametestStructures", "prepareNativeProperties", "verifyNativeDiagnostics")
}.configureEach {
    notCompatibleWithConfigurationCache("Native fixture work belongs to the current invocation UUID")
}
tasks.matching {
    it.name == "runGameTestServer"
}.configureEach {
    dependsOn("prepareGametestStructures", prepareNativeProperties)
}

tasks.matching {
    it.name == "runEchoPrototypeClient"
}.configureEach {
    dependsOn("prepareEchoPrototypeWorld")
}
