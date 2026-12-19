pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Prebuilt libbox AAR (sing-box core v1.14.10) - see README "Supply chain".
        maven(url = "https://jitpack.io")
    }
}
rootProject.name = "Arielvpn-v3"
include(":app")
