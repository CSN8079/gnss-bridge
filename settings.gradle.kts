// Pass -DchinaMirrors=true (or add `systemProp.chinaMirrors=true` to ~/.gradle/gradle.properties)
// to resolve through Aliyun mirrors first. Requests still fall through to the canonical repos.
// pluginManagement {} is evaluated before the rest of this script, so the check is inlined.
pluginManagement {
    repositories {
        if (System.getProperty("chinaMirrors")?.toBoolean() == true) {
            maven("https://maven.aliyun.com/repository/gradle-plugin")
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/central")
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (System.getProperty("chinaMirrors")?.toBoolean() == true) {
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/central")
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "GnssBridge"
include(":app")
