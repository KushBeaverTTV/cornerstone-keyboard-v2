// Standalone desktop grader for the swipe decoder. Not part of the app build.
// It compiles several copies of the app's `predict` package side by side (see sync.sh)
// and scores each one on recorded human swipes.
plugins {
    kotlin("jvm") version "2.3.21"
    kotlin("plugin.serialization") version "2.3.21"
    application
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
}

sourceSets {
    main {
        kotlin.srcDir("src/main/kotlin")
        kotlin.srcDir("gen")
    }
}

application {
    mainClass.set("eval.MainKt")
    applicationDefaultJvmArgs = listOf("-Xmx8g", "-Xss4m")
}
