pluginManagement {
    val weightVersion: String by settings

    repositories {
        gradlePluginPortal()
        mavenLocal()
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://repo.menthamc.org/repository/maven-public/")
    }

    plugins {
        id("moe.luminolmc.hyacinthusweight.patcher") version weightVersion
        id("moe.luminolmc.hyacinthusweight.core") version weightVersion
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "lmili"

// LMili start - 内置 spark fork（源码并入本仓库，CI 无需任何外部检出即可构建）
// 上游/Maven 的 spark 无法在 LMili 上运行（Folia 强制禁用了服务端内置 spark），
// 因此把 lucko/spark 的 api / common / lmili(插件) 三模块维护在 lmili-spark/ 下。
include("lmili-spark:spark-api")
include("lmili-spark:spark-common")
include("lmili-spark:spark-lmili")
// LMili end

include("lmili-api")
include("lmili-server")
include(":lmili-api-dev:example:LMiliTestPlugin")
project(":lmili-api-dev:example:LMiliTestPlugin").projectDir = file("lmili-api-dev/example/LMiliTestPlugin")
