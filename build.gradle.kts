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

    // Minimal CycloneDX 1.6 SBOM for release/runtime Maven dependencies (no extra Gradle plugin required).
    tasks.register("writeCycloneDxSbom") {
        val requestedConfiguration = providers.gradleProperty("sbomConfiguration")
        val outputFile = layout.buildDirectory.file("sbom/${project.name}-sbom.cdx.json")
        outputs.file(outputFile)
        doLast {
            val configName = requestedConfiguration.orNull ?: when {
                configurations.findByName("releaseRuntimeClasspath") != null -> "releaseRuntimeClasspath"
                else -> "runtimeClasspath"
            }
            val config = configurations.getByName(configName)
            val modules = config.incoming.artifactView { lenient(true) }.artifacts.artifacts
                .mapNotNull { it.id.componentIdentifier as? org.gradle.api.artifacts.component.ModuleComponentIdentifier }
                .distinctBy { Triple(it.group, it.module, it.version) }
                .sortedWith(compareBy({ it.group }, { it.module }, { it.version }))
            val components = modules.map { id ->
                val ref = "pkg:maven/${id.group}/${id.module}@${id.version}"
                mapOf(
                    "type" to "library",
                    "bom-ref" to ref,
                    "group" to id.group,
                    "name" to id.module,
                    "version" to id.version,
                    "purl" to ref,
                )
            }
            val sbom = mapOf(
                "bomFormat" to "CycloneDX",
                "specVersion" to "1.6",
                "serialNumber" to "urn:uuid:${java.util.UUID.nameUUIDFromBytes(("OmniShelf:" + project.name + ":" + configName + ":" + components.hashCode()).toByteArray())}",
                "version" to 1,
                "metadata" to mapOf("component" to mapOf("type" to "application", "name" to project.name, "version" to (project.findProperty("versionName") ?: "dev").toString())),
                "components" to components,
            )
            val file = outputFile.get().asFile
            file.parentFile.mkdirs()
            file.writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(sbom)) + "\n")
        }
    }
}
