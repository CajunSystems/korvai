import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    application
}

repositories { mavenCentral() }

/** Such as 0.5.0, which .github/workflows/release.yml gives. Nothing for a korvai that somebody builds. */
val release = providers.gradleProperty("release").getOrElse("")

// A library that examples/stock.krv uses. Not on the class path of the tests, as programs load their libraries themselves.
val h2 by configurations.creating

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-collections-immutable:0.5.2")
    testImplementation(kotlin("test"))
    h2("com.h2database:h2:2.4.240")
}

kotlin {
    jvmToolchain(25)
    compilerOptions { jvmTarget = JvmTarget.JVM_25 }
}

application {
    mainClass = "korvai.MainKt"
    applicationName = "korvai"
    // Libraries of a program may load code that is not for the JVM.
    applicationDefaultJvmArgs = listOf("-Xss16m", "--enable-native-access=ALL-UNNAMED")
}

// `korvai agents` writes the page for AI agents into projects, so each korvai has the one that fits it.
tasks.processResources {
    from("site/content/agents.md") { into("korvai") }
    filesMatching("korvai/release") { expand("release" to release) }
    inputs.property("release", release)
}

// The name is also that of the folder in the archives.
distributions.main {
    distributionBaseName = if (release == "") "korvai" else "korvai-$release"
    contents { from("LICENSE") }
}
tasks.distTar {
    archiveExtension = "tar.gz"
    compression = Compression.GZIP
}

tasks.withType<Test>().configureEach {
    // For the random tests alone: each goes on for so many seconds, with programs that no other run has.
    val seconds = providers.gradleProperty("seconds").orNull?.toLong()
    useJUnitPlatform { if (seconds != null) includeTags("random") }
    if (seconds != null) {
        systemProperty("korvai.seconds", seconds)
        // How far it gets depends on the time, so having passed before says nothing.
        outputs.upToDateWhen { false }
    }
    providers.gradleProperty("first").orNull?.toInt()?.let { systemProperty("korvai.first", it) }
    // Needs GraalVM; `nativeTest` runs it.
    exclude("korvai/NativeBuild*")
    // A newer JDK than the one that korvai is built with, such as with -Pjdk=27.
    providers.gradleProperty("jdk").orNull?.let { v -> javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(v) } }
    // The test classes share nothing, so each gets its own JVM when there are cores to spare.
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    // Resolve example files from the project root.
    workingDir = projectDir
    val jar: FileCollection = h2
    inputs.files(jar).withPropertyName("h2")
    jvmArgumentProviders.add { listOf("-Dkorvai.h2=${jar.singleFile}") }
    // A process without room for more files can still load classes from a jar, which is open already, but not from a directory.
    val own: FileCollection = files(tasks.jar)
    inputs.files(own).withPropertyName("own")
    jvmArgumentProviders.add { listOf("-Dkorvai.jar=${own.singleFile}") }
}

fun testVariant(name: String, about: String, configure: Test.() -> Unit) = tasks.register<Test>(name) {
    description = about
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    configure()
}

val interpreterTest = testVariant("interpreterTest", "Runs the tests on the interpreter instead of the compiler.") {
    systemProperty("korvai.interpret", "true")
}

// Otherwise a program pauses only where it has to wait, and hardly any code that goes on after a pause would run.
val pausesTest = testVariant("pausesTest", "Runs the tests while pausing at every operation and with a stack that is soon full.") {
    systemProperty("korvai.rt.pauses", "true")
    systemProperty("korvai.rt.depth", "3")
    // These do not run programs.
    exclude("korvai/rt/*", "korvai/Shrink*")
}

val pausesInterpreterTest = testVariant("pausesInterpreterTest", "The same as pausesTest, on the interpreter.") {
    systemProperties(pausesTest.get().systemProperties)
    systemProperty("korvai.interpret", "true")
    exclude(pausesTest.get().excludes)
}
tasks.check { dependsOn(interpreterTest, pausesTest, pausesInterpreterTest) }

// ---- The runtime, korvai.rt ----

fun runtimeTool(name: String, about: String, main: String, configure: JavaExec.() -> Unit = {}) = tasks.register<JavaExec>(name) {
    description = about
    group = "verification"
    mainClass = main
    classpath = sourceSets.test.get().runtimeClasspath
    configure()
}

runtimeTool("stress", "Runs random programs on korvai.rt, for -Pseconds=n with each of -Pworkers=n,n,...", "korvai.rt.Stress") {
    enableAssertions = true
    args(providers.gradleProperty("seconds").getOrElse("30"))
    args(providers.gradleProperty("workers").getOrElse("1,2,14,64").split(','))
}
runtimeTool("runtimeBench", "Measures korvai.rt.", "korvai.rt.BenchKt")

// ---- korvai itself as a native executable, in build/native ----

val nativeResources = layout.buildDirectory.dir("native/resources")

/** The jar that `korvai build` takes the runtime from, as an executable has no class path. */
val runtimeJar = tasks.register<Jar>("runtimeJar") {
    destinationDirectory = nativeResources.map { it.dir("korvai") }
    archiveFileName = "runtime.jar"
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    from({ configurations.runtimeClasspath.get().map { zipTree(it) } })
}

fun Exec.nativeImage(name: String, main: String, classes: FileCollection, options: List<String> = emptyList()) {
    val graal = providers.environmentVariable("GRAALVM_HOME")
    val out = layout.buildDirectory.file("native/$name")
    val settings = layout.projectDirectory.dir("src/main/native")
    dependsOn(runtimeJar)
    inputs.files(classes, settings)
    inputs.property("graal", graal.orElse(""))
    outputs.file(out)
    executable = graal.map { "$it/bin/native-image" }.getOrElse("native-image")
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(
            "-H:ConfigurationFileDirectories=$settings", "-R:StackSize=16m",
            // As in the jars that korvai makes, see Build.kt.
            "--initialize-at-run-time=sun.net.InetAddressCachePolicy",
            // By default, it is for processors from about 2015 on.
            "-march=compatibility",
            "-cp", classes.asPath, main, "-o", out.get().asFile.path,
        ) + options
    })
}

val nativeKorvai = tasks.register<Exec>("nativeKorvai") {
    description = "Builds korvai as a native executable. Needs GraalVM for JDK 25.0.3 or later in GRAALVM_HOME."
    group = "build"
    nativeImage("korvai", "korvai.MainKt", files(nativeResources, tasks.jar, configurations.runtimeClasspath))
}

val nativeTests = tasks.register<Exec>("nativeTests") {
    // Tests are found by reflection, and the time that optimising them takes does not pay.
    nativeImage(
        "tests", "korvai.NativeTestsKt", files(nativeResources, sourceSets.test.get().runtimeClasspath),
        listOf("-H:+UnlockExperimentalVMOptions", "-H:Preserve=package=korvai,package=korvai.rt", "-Ob"),
    )
    mustRunAfter(nativeKorvai)
}

tasks.register<Exec>("nativeTest") {
    description = "Runs the tests in a native executable. Needs GraalVM for JDK 25.0.3 or later in GRAALVM_HOME."
    group = "verification"
    dependsOn(nativeKorvai, nativeTests)
    inputs.files(h2)
    executable = layout.buildDirectory.file("native/tests").get().asFile.path
    val jar: FileCollection = h2
    argumentProviders.add { listOf("-Dkorvai.h2=${jar.singleFile}") }
}
