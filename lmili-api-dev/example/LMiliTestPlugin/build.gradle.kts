plugins {
    `java-library`
}

group = "fun.bm.mili"
version = "1.0.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.menthamc.org/repository/maven-public/")
}

dependencies {
    // LMili API (from root project) —— 拆分后只含 fun.bm.mili.* 自有 API，
    // 不再打包/传递 Paper / Folia / Bukkit。
    compileOnly(project(":lmili-api"))

    // Paper API（编译期）：lmili-api 的签名引用 org.bukkit 类型，且本示例
    // 直接使用 org.bukkit.*，需自行声明服务端 API 依赖（运行时由服务端提供）。
    compileOnly("io.papermc.paper:paper-api:26.3.build.278-stable")
}

tasks.jar {
    archiveFileName.set("LMiliTestPlugin.jar")
}

// 构建后自动复制到服务器 plugins 目录（使用 E:\Temp 中转避免 Program Files 文件消失问题）
tasks.register<Copy>("deployToServer") {
    dependsOn(tasks.jar)
    from(tasks.jar.get().archiveFile)
    into("E:/Temp/plugins")
    doLast {
        println("Deployed to E:/Temp/plugins/${tasks.jar.get().archiveFile.get().asFile.name}")
    }
}
