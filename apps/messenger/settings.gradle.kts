pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
// -PmosimoSdkVersion=<v>: take the SDK from the Maven repository `apps/android/gradlew -p apps/android publish` builds
// (apps/android/build/repo) instead of the source tree. Off by default; it checks the published artifacts stand alone.
val sdkVersion = providers.gradleProperty("mosimoSdkVersion").orNull
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        if (sdkVersion != null) maven { url = uri("../android/build/repo") }
    }
}
rootProject.name = "hanashi"
include(":app", ":mosimo-dm")
// The Mosimo mesh SDK is reused in place from apps/android, not copied.
include(":bundle-core", ":mesh-android", ":dtn7-bpv7")
project(":bundle-core").projectDir = file("../android/bundle-core")
project(":mesh-android").projectDir = file("../android/mesh-android")
project(":dtn7-bpv7").projectDir = file("../../third_party/sd_2607-dtn7-kotlin/bpv7")
if (sdkVersion != null) gradle.beforeProject {
    configurations.configureEach {
        resolutionStrategy.dependencySubstitution {
            mapOf("bundle-core" to "bundle-core", "mesh-android" to "mesh-android", "dtn7-bpv7" to "bpv7").forEach { (path, artifact) ->
                substitute(project(":$path")).using(module("dev.jisaku.mosimo:$artifact:$sdkVersion"))
            }
        }
    }
}
