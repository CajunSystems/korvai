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

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_21 } }
java { targetCompatibility = JavaVersion.VERSION_21 }

application {
    mainClass = "weft.MainKt"
    applicationName = "weft"
}

tasks.test {
    useJUnitPlatform()
    // The test classes share nothing, so each gets its own JVM when there are cores to spare.
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    // Resolve example files from the project root.
    workingDir = projectDir
}
