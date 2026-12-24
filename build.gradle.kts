plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

// Test classes share nothing, so several run at once, each in its own JVM. CI's four CPUs are busy with lint and the
// app meanwhile, so they get one. So does --no-parallel, which tools/native-image-metadata.sh needs: its tracing
// agent can only follow one test JVM at a time.
val testJvms = if (gradle.startParameter.isParallelProjectExecutionEnabled) {
    (Runtime.getRuntime().availableProcessors() / 4).coerceIn(1, 4)
} else {
    1
}
subprojects {
    tasks.withType<Test>().configureEach { maxParallelForks = testJvms }
}
