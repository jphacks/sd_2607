plugins {
    id("com.android.application") version "8.13.2" apply false
    id("com.android.library") version "8.13.2" apply false
    kotlin("android") version "2.3.20" apply false
    kotlin("jvm") version "2.3.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.20" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.3.20" apply false
}

// The SDK as Maven artifacts: one group and version for all three, published only to a directory repository in this
// build's output (`./gradlew publish` → build/repo). Nothing is uploaded anywhere. The API is not stable yet.
// Configured here rather than in the module build files so the coordinates live in one place and apps/messenger,
// which includes the same modules by path, is unaffected.
val sdkGroup = "dev.jisaku.mosimo"
val sdkVersion = "0.4.0"
val mit = "MIT" to "https://opensource.org/licenses/MIT"
val apache = "Apache-2.0" to "https://www.apache.org/licenses/LICENSE-2.0"
// project path → (artifact id, licence). bpv7 is the vendored dtn7-kotlin snapshot (third_party/…/UPSTREAM.md).
val sdkArtifacts = mapOf(
    ":dtn7-bpv7" to ("bpv7" to apache),
    ":bundle-core" to ("bundle-core" to mit),
    ":mesh-android" to ("mesh-android" to mit),
)
sdkArtifacts.forEach { (path, spec) ->
    val (artifact, licence) = spec
    project(path) {
        group = sdkGroup
        version = sdkVersion
        apply(plugin = "maven-publish")
        configure<PublishingExtension> {
            repositories { maven { name = "sdk"; url = uri(rootProject.layout.buildDirectory.dir("repo")) } }
        }
        fun publish(component: String) = configure<PublishingExtension> {
            publications.create<MavenPublication>("sdk") {
                artifactId = artifact
                from(components[component])
                pom {
                    name.set("Mosimo $artifact")
                    description.set("Mosimo Android SDK: $artifact")
                    licenses { license { name.set(licence.first); url.set(licence.second) } }
                }
            }
        }
        pluginManager.withPlugin("java-library") {
            configure<JavaPluginExtension> { withSourcesJar() }
            publish("java")
        }
        pluginManager.withPlugin("com.android.library") {
            configure<com.android.build.api.dsl.LibraryExtension> { publishing { singleVariant("release") { withSourcesJar() } } }
            afterEvaluate { publish("release") }
        }
    }
}
// Apache-2.0 §4(a): the republished BPv7 jars carry the licence.
project(":dtn7-bpv7") {
    tasks.withType<Jar>().configureEach { from(file("../LICENSE.txt")) { into("META-INF"); rename { "LICENSE-dtn7-kotlin.txt" } } }
}
