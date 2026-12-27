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
    mainClass = "weft.MainKt"
    applicationName = "weft"
    applicationDefaultJvmArgs = listOf(continuations, "-Xss16m")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    jvmArgs(continuations)
    // The test classes share nothing, so each gets its own JVM when there are cores to spare.
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    // Resolve example files from the project root.
    workingDir = projectDir
}

val interpreterTest = tasks.register<Test>("interpreterTest") {
    description = "Runs the tests on the interpreter instead of the compiler."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    systemProperty("weft.interpret", "true")
}
tasks.check { dependsOn(interpreterTest) }
