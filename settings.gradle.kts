pluginManagement {
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "com.android.application" || requested.id.id.startsWith("com.android.")) {
                useModule("com.android.tools.build:gradle:8.12.0")
            }
            if (requested.id.id == "org.jetbrains.kotlin.android" || requested.id.id == "kotlin-android" || requested.id.id.startsWith("org.jetbrains.kotlin.android")) {
                useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:2.2.10")
            }
            if (requested.id.id == "org.jetbrains.kotlin.plugin.compose") {
                useModule("org.jetbrains.kotlin:compose-compiler-gradle-plugin:2.2.10")
            }
        }
    }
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
    }
}

rootProject.name = "KokoroReader"
include(":app")
