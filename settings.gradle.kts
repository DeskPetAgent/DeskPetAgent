pluginManagement {
    repositories {
        google()
        // 国内镜像加速 Maven Central 上的 Kotlin / coroutines / KSP 构件。
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        gradlePluginPortal()
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
    }
}

rootProject.name = "DeskPetAgent"
include(":app")
