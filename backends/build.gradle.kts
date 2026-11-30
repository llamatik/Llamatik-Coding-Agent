// Headless inference backends and the Llamatik server client. No com.intellij: shared by the IDE
// plugin, the CLI and the ACP agent.
plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(21)
}


dependencies {
    api(project(":agent-core"))
    // Native llama.cpp bridge (local inference).
    api(libs.llamatik.core)
    // Server discovery (mDNS). Everything else is plain JDK: the plugin runs on the IDE's own coroutines, ktor
    // and serialization, and the Llamatik network library (ktor 3.6, coroutines 1.11) cannot run on those.
    implementation(libs.jmdns)
    // Gson is a normal runtime dependency of the server client. The IDE plugin ships its own copy, so it
    // excludes com.google.code.gson:gson when depending on this artifact.
    implementation(libs.gson)

    testFixturesApi(project(":agent-core"))
    testFixturesImplementation(libs.gson)
    testImplementation(libs.junit)
}

tasks.test {
    // Real-model tests load the native library.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
