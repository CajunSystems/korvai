import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    application
}

repositories { mavenCentral() }

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-collections-immutable:0.5.2")
    testImplementation(kotlin("test"))
}

// Handlers suspend the computation they handle with the JDK's own continuations, which it does not export.
val continuations = "--add-exports=java.base/jdk.internal.vm=ALL-UNNAMED"

kotlin {
    jvmToolchain(25)
    compilerOptions { jvmTarget = JvmTarget.JVM_25 }
}
tasks.compileJava { options.compilerArgs.add(continuations) }

application {
    mainClass = "korvai.MainKt"
    applicationName = "korvai"
    applicationDefaultJvmArgs = listOf(continuations, "-Xss16m")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Needs GraalVM; `nativeTest` runs it.
    exclude("korvai/NativeBuild*")
    jvmArgs(continuations)
    // The test classes share nothing, so each gets its own JVM when there are cores to spare.
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    // Resolve example files from the project root.
    workingDir = projectDir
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

// The JDK may change or drop its continuations in any release, so what replaces them has to keep working.
val fallbackTest = testVariant("fallbackTest", "Runs the tests without the JDK's internal continuations.") {
    setJvmArgs(jvmArgs.orEmpty() - continuations)
    systemProperty("korvai.fallback", "true")
}

// The new runtime does not have everything yet: tests that need more are skipped, and say what for.
val fibersTest = testVariant("fibersTest", "Runs the tests on the new runtime, korvai.rt.") {
    systemProperty("korvai.fibers", "true")
    // Clusters come last, and the others do not run programs in this process.
    exclude("korvai/LiveCluster*", "korvai/rt/*", "korvai/Shrink*")
}

// Otherwise a program pauses only where it has to wait, and hardly any code that goes on after a pause would run.
val pausesTest = testVariant("pausesTest", "Runs the tests on the new runtime, pausing at every operation and with a stack that is soon full.") {
    systemProperty("korvai.fibers", "true")
    systemProperty("korvai.rt.pauses", "true")
    systemProperty("korvai.rt.depth", "3")
    exclude(fibersTest.get().excludes)
}

// The same two, on the interpreter.
val fibersInterpreterTest = testVariant("fibersInterpreterTest", "Runs the tests on the new runtime and its interpreter.") {
    systemProperties(fibersTest.get().systemProperties)
    systemProperty("korvai.interpret", "true")
    exclude(fibersTest.get().excludes)
}
val pausesInterpreterTest = testVariant("pausesInterpreterTest", "The same as pausesTest, on the interpreter.") {
    systemProperties(pausesTest.get().systemProperties)
    systemProperty("korvai.interpret", "true")
    exclude(fibersTest.get().excludes)
}
tasks.check { dependsOn(interpreterTest, fallbackTest, fibersTest, pausesTest, fibersInterpreterTest, pausesInterpreterTest) }

// ---- The new runtime, korvai.rt ----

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
            "--no-fallback", continuations, "-H:ConfigurationFileDirectories=$settings", "-R:StackSize=16m",
            // As in the jars that korvai makes, see Build.kt.
            "--initialize-at-run-time=sun.net.InetAddressCachePolicy",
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
        listOf("-H:+UnlockExperimentalVMOptions", "-H:Preserve=package=korvai", "-Ob"),
    )
    mustRunAfter(nativeKorvai)
}

tasks.register<Exec>("nativeTest") {
    description = "Runs the tests in a native executable. Needs GraalVM for JDK 25.0.3 or later in GRAALVM_HOME."
    group = "verification"
    dependsOn(nativeKorvai, nativeTests)
    commandLine(layout.buildDirectory.file("native/tests").get().asFile.path)
}
