// LMili Nexus 客户端 Mod（Fabric / MC 26.2 / mojmap 官方命名空间）
//
// 说明：26.2 客户端 jar 直接以 Mojang 官方可读名分发，无需 Yarn/intermediary 映射；
// 因此本工程不依赖 Fabric Loom，用 JDK 25 + 本地 jar 编译即可。依赖路径按以下顺序解析：
//   1) Gradle 属性 -Pnexus.mcJar / -Pnexus.loaderJar / -Pnexus.apiJar
//   2) 环境变量 NEXUS_MC_JAR / NEXUS_LOADER_JAR / NEXUS_API_JAR
//   3) 本机常见位置（.minecraftx 实例，见下）

plugins {
    java
}

version = "26.2-R0.1"

base {
    archivesName.set("lmili-nexus-client")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
    withSourcesJar()
}

val userHome = System.getProperty("user.home")
val instanceDir = File("$userHome/.minecraftx/instances/26.2-fabric0.20.1")

fun resolveJar(propName: String, envName: String, vararg candidates: File): File {
    (project.findProperty(propName) as String?)?.let { return File(it) }
    System.getenv(envName)?.let { return File(it) }
    candidates.firstOrNull { it.isFile }?.let { return it }
    error("找不到 $propName 指定的 jar；请用 -P$propName=<path> 或环境变量 $envName 提供")
}

fun firstMatching(dir: File, pattern: String): File? =
    dir.takeIf { it.isDirectory }?.listFiles()?.firstOrNull { it.isFile && it.name.matches(Regex(pattern)) }

val mcJar = resolveJar(
    "nexus.mcJar", "NEXUS_MC_JAR",
    File("$userHome/.minecraftx/versions/26.2/26.2.jar"),
    File("$userHome/.minecraft/versions/26.2/26.2.jar")
)

val loaderJar = resolveJar(
    "nexus.loaderJar", "NEXUS_LOADER_JAR",
    File("$userHome/.minecraftx/libraries/net/fabricmc/fabric-loader/0.20.1").listFiles()
        ?.firstOrNull { it.name.endsWith(".jar") && !it.name.contains("sources") }
        ?: File("$userHome/.minecraftx/libraries/net/fabricmc/fabric-loader/0.20.1/missing")
)

val apiJar = resolveJar(
    "nexus.apiJar", "NEXUS_API_JAR",
    firstMatching(File("${instanceDir.path}/mods"), "fabric-api-.*\\.jar")
        ?: File("${instanceDir.path}/mods/missing")
)

// fabric-api 主 jar 只含聚合入口，真实 API 类位于 META-INF/jars/*.jar 嵌套模块中
// （networking-api-v1、fabric-api-base 等）。编译/测试前必须解包这些嵌套 jar，
// 否则 ClientPlayNetworking、Event 等符号不可见。
val apiNestedDir = layout.buildDirectory.dir("nexus-api-nested")
val unpackApiNested by tasks.registering(Copy::class) {
    from(zipTree(apiJar)) {
        include("META-INF/jars/*.jar")
    }
    into(apiNestedDir)
}
val apiNestedJars = fileTree(apiNestedDir) {
    include("**/*.jar")
    builtBy(unpackApiNested)
}

repositories {
    mavenCentral()
}

// 客户端运行所需的非 MC 库（org.slf4j、com.mojang.logging、netty 等）不在 26.2.jar 内，
// 而是由 Loader 从 libraries 目录加载；编译与测试同样需要它们。
val libsDir = File("$userHome/.minecraftx/libraries")
val mcLibraries = fileTree(libsDir) { include("**/*.jar") }

dependencies {
    val compileDeps = files(mcJar, loaderJar, apiJar, apiNestedJars, mcLibraries)
    compileOnly(compileDeps)
    testImplementation(compileDeps)

    testRuntimeOnly(mcLibraries)
    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.0.3")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed", "skipped")
    }
}
