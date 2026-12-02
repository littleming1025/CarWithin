pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Xposed API 82 只发布在官方仓库，Maven Central 没有；编译期依赖，运行时由 LSPosed 提供。
        maven { url = uri("https://api.xposed.info/") }
    }
}

rootProject.name = "CarWithin"
include(":app")
// LSPosed 模块：独立 APK，不参与 :app 的构建
include(":xposed")
