import io.papermc.fill.model.BuildChannel
import io.papermc.paperweight.attribute.DevBundleOutput
import io.papermc.paperweight.util.*
import org.gradle.api.tasks.compile.JavaCompile
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    `java-library`
    `maven-publish`
    idea
    kotlin("jvm") version "2.3.21"
    id("io.papermc.paperweight.core")
    id("io.papermc.fill.gradle") version "1.0.12"
}

kotlin {
    jvmToolchain(25)
}

val paperMavenPublicUrl = "https://repo.papermc.io/repository/maven-public/"

dependencies {
    mache("io.papermc:mache:26.3+build.2")
    // Lmili - use the Riceear launcher (Hyacinthusclip fork) from libs/, same as Mili.
    // The rebranded paperweight fork exposes this as `paperclip(...)` again; `hyacinthusclip(...)`
    // no longer exists on the plugin.
    paperclip(files(rootProject.layout.projectDirectory.file("libs/riceear.jar")))
}

paperweight {
    minecraftVersion = providers.gradleProperty("mcVersion")
    filterPatches = false
    gitFilePatches = false

    val folia = forks.register("folia") {
        rootDirectory = upstreamsDirectory().map { it.dir("folia") }
        upstream.patchDir("paperServer") {
            upstreamPath = "paper-server"
            excludes = setOf("src/minecraft", "patches", "build.gradle.kts")
            patchesDir = rootDirectory.dir("folia-server/paper-patches")
            outputDir = rootDirectory.dir("paper-server")
        }
    }

    val lmili = forks.register("lmili") {
        forks = folia
        upstream.patchRepo("paperServer") {
            upstreamRepo = folia.patchedRepo("paperServer")
            patchesDir = rootDirectory.dir("lmili-server/paper-patches/merged-v3")
            outputDir = rootDirectory.dir("paper-server")
        }

        upstream.patchDir("foliaServer") {
            upstreamPath = "folia-server"
            excludes = setOf("src/minecraft", "paper-patches", "minecraft-patches", "build.gradle.kts", "build.gradle.kts.patch")
            patchesDir = rootDirectory.dir("lmili-server/folia-patches")
            outputDir = rootDirectory.dir("folia-server")
        }
    }

    activeFork = lmili

    updatingMinecraft {
        // oldPaperCommit = "d4fe85375af18bfa88f44d7c1e6a61904ae550cc"
    }
}

tasks.generateDevelopmentBundle {
    libraryRepositories.addAll(
        "https://repo.maven.apache.org/maven2/",
        paperMavenPublicUrl,
    )
}

abstract class Services {
    @get:Inject
    abstract val archiveOperations: ArchiveOperations
}
val services = objects.newInstance<Services>()

if (project.providers.gradleProperty("publishDevBundle").isPresent) {
    val devBundleComponent = publishing.softwareComponentFactory.adhoc("devBundle")
    components.add(devBundleComponent)

    val devBundle = configurations.consumable("devBundle") {
        attributes.attribute(DevBundleOutput.ATTRIBUTE, objects.named(DevBundleOutput.ZIP))
        outgoing.artifact(tasks.generateDevelopmentBundle.flatMap { it.devBundleFile })
    }
    devBundleComponent.addVariantsFromConfiguration(devBundle) {}

    val runtime = configurations.consumable("serverRuntimeClasspath") {
        attributes.attribute(DevBundleOutput.ATTRIBUTE, objects.named(DevBundleOutput.SERVER_DEPENDENCIES))
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        extendsFrom(configurations.runtimeClasspath.get())
    }
    devBundleComponent.addVariantsFromConfiguration(runtime) {
        mapToMavenScope("runtime")
    }

    val compile = configurations.consumable("serverCompileClasspath") {
        attributes.attribute(DevBundleOutput.ATTRIBUTE, objects.named(DevBundleOutput.SERVER_DEPENDENCIES))
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
        extendsFrom(configurations.compileClasspath.get())
    }
    devBundleComponent.addVariantsFromConfiguration(compile) {
        mapToMavenScope("compile")
    }

    tasks.withType(GenerateMavenPom::class).configureEach {
        doLast {
            val text = destination.readText()
            // Remove dependencies from pom, dev bundle is designed for gradle module metadata consumers
            destination.writeText(
                text.substringBefore("<dependencies>") + text.substringAfter("</dependencies>")
            )
        }
    }

    publishing {
        publications.create<MavenPublication>("devBundle") {
            artifactId = "dev-bundle"
            from(devBundleComponent)
        }
    }
}

// LMili start - paper-api 与 paper-server 存在同名 package-info.java（fork 过滤产生的
// 冗余），合并进同一 sourceSet 编译会让 javac 报「package ... has already been
// annotated」。这里按两个目录的实际交集动态生成排除清单（而非硬编码），
// 这样无论上游/分支如何变化都能正确去重；目录不存在时（尚未 applyAllPatches）返回空。
val paperApiSrcRoot = rootProject.layout.projectDirectory.dir("paper-api/src/main/java").asFile
val paperServerSrcRoot = rootProject.layout.projectDirectory.dir("paper-server/src/main/java").asFile
fun duplicatePaperApiPackageInfos(): List<String> {
    if (!paperApiSrcRoot.isDirectory || !paperServerSrcRoot.isDirectory) return emptyList()
    val serverPkgInfos = HashSet<String>()
    paperServerSrcRoot.walkTopDown()
        .filter { it.isFile && it.name == "package-info.java" }
        .forEach { serverPkgInfos.add(it.toRelativeString(paperServerSrcRoot)) }
    if (serverPkgInfos.isEmpty()) return emptyList()
    return paperApiSrcRoot.walkTopDown()
        .filter { it.isFile && it.name == "package-info.java" }
        .map { it.toRelativeString(paperApiSrcRoot) }
        .filter { serverPkgInfos.contains(it) }
        .sorted()
        .toList()
}
// LMili end

sourceSets {
    main {
        java { srcDir("../paper-server/src/main/java"); srcDir("../paper-server/src/generated/java") }
        resources { srcDir("../paper-server/src/main/resources") }
        java { srcDir("../folia-server/src/main/java") }
        resources { srcDir("../folia-server/src/main/resources") }
        // LMili start - lmili-api 不再打包/传递 Paper API，服务端接管 paper-api 源：
        // 一方面供自身编译，另一方面继续为插件运行期提供 org/bukkit / io/papermc 类型。
        java {
            srcDir("../paper-api/src/main/java")
            srcDir("../paper-api/src/generated/java")
            exclude(duplicatePaperApiPackageInfos())
        }
        // LMili end
        java { srcDir("src/main/java") }
        resources { srcDir("src/main/resources") }
    }
    test {
        java { srcDir("../paper-server/src/test/java") }
        resources { srcDir("../paper-server/src/test/resources") }
        java { srcDir("../folia-server/src/test/java") }
        resources { srcDir("../folia-server/src/test/resources") }
        // LMili start - fix: 本模块自有测试此前从未进入 test sourceSet（CI 覆盖率为 0）
        java { srcDir("src/test/java") }
        resources { srcDir("src/test/resources") }
        // LMili end
    }
}
val log4jPlugins = sourceSets.create("log4jPlugins") {
    java { srcDir("../paper-server/src/log4jPlugins/java") }
}
configurations.named(log4jPlugins.compileClasspathConfigurationName) {
    extendsFrom(configurations.compileClasspath.get())
}
val alsoShade: Configuration = configurations.create("alsoShade")

// Gradle 9.6+ 把 `by configurations.consumable(...)` 的 getValue 委托标记为 error，
// 直接持有 provider/配置对象即可。
val runtimeConfiguration = configurations.consumable("runtimeConfiguration") {
    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
    extendsFrom(configurations.getByName(sourceSets.main.get().runtimeElementsConfigurationName))
}

// Configure mockito agent that is needed in newer java versions
val mockitoAgent = configurations.register("mockitoAgent")
abstract class MockitoAgentProvider : CommandLineArgumentProvider {
    @get:CompileClasspath
    abstract val fileCollection: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> {
        return listOf("-javaagent:" + fileCollection.files.single().absolutePath)
    }
}

dependencies {
    implementation(project(":lmili-api")) // Mili
    // LMili start - lmili-api 拆分后不再传递 maven-resolver 实现库，而服务端编译
    // paper-api 源（LibraryLoader / MavenLibraryResolver）与运行期插件库下载都需要它们。
    implementation("org.apache.maven.resolver:maven-resolver-connector-basic:1.9.18")
    implementation("org.apache.maven.resolver:maven-resolver-transport-http:1.9.18")
    // LMili end
    // LMili start - Dependenices insert
    implementation("net.objecthunter:exp4j:0.4.8")
    implementation("io.netty:netty-all:4.2.15.Final") // used for io_uring
    implementation("com.electronwill.night-config:toml:3.8.3") // Night config
    implementation("com.github.luben:zstd-jni:1.5.4-1")
    implementation("net.openhft:zero-allocation-hashing:0.16")
    implementation("io.github.classgraph:classgraph:4.8.158")
    implementation("net.openhft:affinity:3.23.3")
    // Leaves start - leaves plugin
    implementation("org.spongepowered:configurate-gson:4.2.0-SNAPSHOT") {
        exclude(group = "com.google.code.gson", module = "gson")
        exclude(group = "com.google.guava", module = "guava")
    }
    // Leaves end - leaves plugin
    // LMili end
    implementation(platform("ca.spottedleaf.leafpile:bom:1.3.3"))
    implementation("ca.spottedleaf.leafpile:common")
    implementation("ca.spottedleaf.leafpile:concurrentutil")
    implementation("ca.spottedleaf.leafpile:converter")
    implementation("ca.spottedleaf.leafpile:ioutil")
    implementation("ca.spottedleaf.leafpile:profiler")
    implementation("org.jline:jline-terminal-ffm:4.4.6")
    implementation("net.minecrell:terminalconsoleappender:1.3.0")
    implementation("net.kyori:adventure-text-serializer-ansi")

    /*
      Required to add the missing Log4j2Plugins.dat file from log4j-core
      which has been removed by Mojang. Without it, log4j has to classload
      all its classes to check if they are plugins.
      Scanning takes about 1-2 seconds so adding this speeds up the server start.
     */
    implementation("org.apache.logging.log4j:log4j-core:2.26.0")
    log4jPlugins.annotationProcessorConfigurationName("org.apache.logging.log4j:log4j-core:2.26.0") // Needed to generate meta for our Log4j plugins
    runtimeOnly(log4jPlugins.output)
    alsoShade(log4jPlugins.output)

    implementation("com.velocitypowered:velocity-native:3.4.0-SNAPSHOT") { // VelocityNT ReastLib
        isTransitive = false
    }
    implementation("io.netty:netty-codec-haproxy:4.2.16.Final") // Add support for proxy protocol
    implementation("org.apache.logging.log4j:log4j-iostreams:2.26.0")
    implementation("org.ow2.asm:asm-commons:9.9.1")
    implementation("org.spongepowered:configurate-yaml:4.2.0")

    // Deps that were previously in the API but have now been moved here for backwards compat, eventually to be removed
    runtimeOnly("commons-lang:commons-lang:2.6")
    runtimeOnly("org.xerial:sqlite-jdbc:3.49.1.0")
    runtimeOnly("com.mysql:mysql-connector-j:9.2.0")
    runtimeOnly("com.lmax:disruptor:3.4.4")
    implementation("com.googlecode.json-simple:json-simple:1.1.1") { // change to runtimeOnly once Timings is removed
        isTransitive = false // includes junit
    }

    testImplementation("io.github.classgraph:classgraph:4.8.184") // For mob goal test
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.0.3")
    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testImplementation("org.junit.platform:junit-platform-suite-engine:6.0.3")
    testImplementation("org.hamcrest:hamcrest:2.2")
    testImplementation("org.mockito:mockito-core:5.22.0")
    mockitoAgent("org.mockito:mockito-core:5.22.0") { isTransitive = false } // Configure mockito agent that is needed in newer java versions
    testImplementation("org.ow2.asm:asm-tree:9.9.1")
    testImplementation("org.junit-pioneer:junit-pioneer:2.3.0") // CartesianTest

    // Spark
    implementation("me.lucko:spark-api:0.1-20240720.200737-2")
    implementation("me.lucko:spark-paper:1.10.152")

    // bStats
    implementation("org.bstats:bstats-base:3.1.0")
}

// LMili start - 内置 spark 插件（源码并入本仓库的 lmili-spark/*，CI 无需外部检出即可构建）
// 上游/Maven 的 spark 无法在 LMili 上运行（Folia 强制禁用了服务端内置 spark），
// 因此把 spark-lmili 的 shadowJar 产物嵌入服务端 jar 的 builtin-plugins/，
// 由 fun.bm.mili.lmili.bootstrap.BundledPluginInstaller 在进程入口释放到 plugins/。
// 惰性解析：lmili-server 的配置阶段早于 spark-lmili 的 shadow 插件应用，
// 必须用 Provider 延迟到任务图构建时再取产物（archiveFile 会携带任务依赖元数据，
// 且相比直接暴露 Task 对象对 configuration cache 友好）。
val bundledSparkJarProvider = provider {
    project(":lmili-spark:spark-lmili").tasks.named<Jar>("shadowJar").get().archiveFile
}
tasks.named<Jar>("jar") {
    from(bundledSparkJarProvider) {
        into("builtin-plugins")
        rename { "spark-lmili.jar" }
    }
}
// LMili end

// Pufferfish Start
tasks.withType<JavaCompile> {
    val compilerArgs = options.compilerArgs
    compilerArgs.add("--add-modules=jdk.incubator.vector")
}
// Pufferfish End

// LMili start - Hide unnecessary warnings
tasks.withType<JavaCompile> {
    val compilerArgs = options.compilerArgs
    compilerArgs.add("-Xlint:-module")
    compilerArgs.add("-Xlint:-removal")
    compilerArgs.add("-Xlint:-dep-ann")
}
// LMili end


tasks.jar {
    manifest {
        val git = Git(rootProject.layout.projectDirectory.path)
        val mcVersion = rootProject.providers.gradleProperty("mcVersion").get()
        val build = System.getenv("BUILD_NUMBER") ?: null
        val buildTime = Instant.now() // Always use current as build time
        val gitHash = git.exec(providers, "rev-parse", "--short=7", "HEAD").get().trim()
        val implementationVersion = "$mcVersion-${build ?: "DEV"}-$gitHash"
        val date = git.exec(providers, "show", "-s", "--format=%ci", gitHash).get().trim()
        val gitBranch = git.exec(providers, "rev-parse", "--abbrev-ref", "HEAD").get().trim()
        attributes(
            "Main-Class" to "org.bukkit.craftbukkit.Main",
            "Implementation-Title" to "Mili",
            "Implementation-Version" to implementationVersion,
            "Implementation-Vendor" to date,
            "Specification-Title" to "Mili",
            "Specification-Version" to project.version,
            "Specification-Vendor" to "LMili",
            "Brand-Id" to "lmili:mili",
            "Brand-Name" to "Mili",
            "Build-Number" to (build ?: ""),
            "Build-Time" to buildTime.toString(),
            "Git-Branch" to gitBranch,
            "Git-Commit" to gitHash,
        )
        for (tld in setOf("net", "com", "org")) {
            attributes("$tld/bukkit", "Sealed" to true)
        }
    }
}

// Compile tests with -parameters for better junit parameterized test names
tasks.compileTestJava {
    options.compilerArgs.add("-parameters")
}

tasks.named<JavaCompile>(log4jPlugins.compileJavaTaskName) {
    options.compilerArgs.addAll(
        listOf(
            "-Alog4j.graalvm.groupId=${project.group}",
            "-Alog4j.graalvm.artifactId=${project.name}"
        )
    )
}

// Bump compile tasks to 1GB memory to avoid OOMs
tasks.withType<JavaCompile>().configureEach {
    options.forkOptions.memoryMaximumSize = "1G"
}

// Mili - multiple resource source sets (paper-server/folia-server/mili) may contain
// files with the same name (e.g. mili.properties); let the later source set win
tasks.withType<ProcessResources>().configureEach {
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    // Mili start - fix: 展开 mili.properties 的 bstats_plugin_id 占位符。
    // 此前从未配置 expand，占位符原样进 jar，运行时只能按未配置禁用并
    // 打印一行非数字提示。值来自 gradle.properties 的 bstats_plugin_id
    // （默认 0 = 禁用），仅作用于 mili.properties，不影响其它资源。
    val bstatsPluginId = project.findProperty("bstats_plugin_id")?.toString() ?: "0"
    inputs.property("bstats_plugin_id", bstatsPluginId)
    filesMatching("mili.properties") {
        expand("bstats_plugin_id" to bstatsPluginId)
    }
    // Mili end
}

val scanJarForBadCalls: TaskProvider<io.papermc.paperweight.tasks.ScanJarForBadCalls> =
    tasks.register<io.papermc.paperweight.tasks.ScanJarForBadCalls>("scanJarForBadCalls") {
    badAnnotations.add("Lio/papermc/paper/annotation/DoNotUse;")
    jarToScan.set(tasks.jar.flatMap { it.archiveFile })
    classpath.from(configurations.compileClasspath)
}
tasks.check {
    dependsOn(scanJarForBadCalls)
}

// Use TCA for console improvements
tasks.jar {
    val archiveOperations = services.archiveOperations
    from(alsoShade.elements.map {
        it.map { f ->
            if (f.asFile.isFile) {
                archiveOperations.zipTree(f.asFile)
            } else {
                f.asFile
            }
        }
    })
}

tasks.test {
    // 修复：原 include("**/**TestSuite.class") 与仓库中全部测试类名（*Test）不匹配，
    // 导致 lmili-server 侧测试（MiliCoordinatorTest / PluginI18nTest 等）在 CI 永不执行
    // （server 端测试覆盖率为 0）。同时保留 *TestSuite 命名以兼容聚合套件用法。
    include("**/*Test.class", "**/*TestSuite.class")
    workingDir = temporaryDir
    useJUnitPlatform {
        forkEvery = 1
        excludeTags("Slow")
    }

    // Configure mockito agent that is needed in newer java versions
    val provider = objects.newInstance<MockitoAgentProvider>()
    provider.fileCollection.from(mockitoAgent)
    jvmArgumentProviders.add(provider)
}

val generatedDir: java.nio.file.Path = layout.projectDirectory.dir("src/generated/java").asFile.toPath()
idea {
    module {
        generatedSourceDirs.add(generatedDir.toFile())
    }
}
sourceSets {
    main {
        java {
            srcDir(generatedDir)
        }
    }
}

fun TaskContainer.registerRunTask(
    name: String,
    block: JavaExec.() -> Unit
): TaskProvider<JavaExec> = register<JavaExec>(name) {
    group = "runs"
    mainClass.set("org.bukkit.craftbukkit.Main")
    standardInput = System.`in`
    workingDir = rootProject.layout.projectDirectory
        .dir(providers.gradleProperty("paper.runWorkDir").getOrElse("run"))
        .asFile
    javaLauncher.set(project.javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(25))
        // TODO - JB runtime 25 has issues with spark rn
        // vendor.set(JvmVendorSpec.JETBRAINS)
    })
    jvmArgs(
        "-Xms512M",
        "-Xmx2G",
        "-XX:+UseSerialGC",
        // Allow plugins (e.g. spark) and our own backend to reflect into JDK internals
        "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
    )

    if (rootProject.childProjects["test-plugin"] != null) {
        val testPluginJar = rootProject.project(":test-plugin").tasks.jar.flatMap { it.archiveFile }
        inputs.file(testPluginJar)
        args("-add-plugin=${testPluginJar.get().asFile.absolutePath}")
    }

    args("--nogui")
    systemProperty("net.kyori.adventure.text.warnWhenLegacyFormattingDetected", true)
    if (providers.gradleProperty("paper.runDisableWatchdog").getOrElse("false") == "true") {
        systemProperty("disable.watchdog", true)
    }
    systemProperty("io.papermc.paper.suppress.sout.nags", true)
    systemProperty("paper.maxChatCommandInputSize", 32767)
    systemProperty("paper.disableMigrationDelay", true)
    systemProperty("paper.updatingMinecraft", providers.gradleProperty("updatingMinecraft").getOrElse("false").toBoolean())

    val memoryGb = providers.gradleProperty("paper.runMemoryGb").getOrElse("2")
    minHeapSize = "${memoryGb}G"
    maxHeapSize = "${memoryGb}G"

    doFirst {
        workingDir.mkdirs()
    }

    block(this)
}

tasks.registerRunTask("runServer") {
    description = "Spin up a test server from the Mojang mapped server jar"
    classpath(tasks.jar)
    classpath(configurations.runtimeClasspath)
}

tasks.registerRunTask("runDevServer") {
    description = "Spin up a test server without assembling a jar"
    classpath(sourceSets.main.map { it.runtimeClasspath })
}

tasks.registerRunTask("runBundler") {
    description = "Spin up a test server from the Mojang mapped bundler jar"
    classpath(tasks.createBundlerJar.flatMap { it.outputZip })
    mainClass.set(null as String?)
}
tasks.registerRunTask("runPaperclip") {
    description = "Spin up a test server from the Mojang mapped Paperclip jar"
    classpath(tasks.createPaperclipJar.flatMap { it.outputZip })
    mainClass.set(null as String?)
}

// --- LMili: 修复 Riceear(hyacinthusclip) 无法启动 paperclip 的问题 ---
// Riceear 的 PatchEntry.applyPatch 会在「原始 server jar」（download-context 下载的
// Mojang vanilla jar）内部查找 META-INF/versions/<ver>/<server>.jar.patch，而
// hyacinthusweight 生成的 paperclip 只把该 patch 打包在 clip 自身内部，
// 因此运行时必然抛 NoSuchFileException（服务器无法启动）。
// 修法（生成期）：把 patched server jar 直接嵌入 clip 的 META-INF/versions/<ver>/，
// 并移除 patches.list，让 Riceear 命中内嵌加载分支（"Located target jar inside jar"），
// 服务端无需在运行时打补丁即可启动。
val embedServerInPaperclip: TaskProvider<Task> = tasks.register<Task>("embedServerInPaperclip") {
    val paperclip = tasks.createPaperclipJar.flatMap { it.outputZip }
    val serverJar = tasks.jar.flatMap { it.archiveFile }

    inputs.file(paperclip)
    inputs.file(serverJar)

    doLast {
        val clipFile = paperclip.get().asFile
        val serverFile = serverJar.get().asFile

        // versions.list 每行：<outputHash>\t<mcVersion>\t<相对路径>，相对路径是相对于 META-INF/versions/ 的
        val versionsEntry = ZipFile(clipFile).use { zip ->
            val entry = zip.getEntry("META-INF/versions.list")
                ?: error("paperclip 缺少 META-INF/versions.list: $clipFile")
            zip.getInputStream(entry).readBytes().decodeToString()
        }.lines().filter { it.isNotBlank() }
            .mapNotNull { line -> line.split('\t').getOrNull(2)?.takeIf { path -> path.isNotBlank() } }
            .firstOrNull()
            ?: error("无法从 META-INF/versions.list 解析版本条目路径")
        val clipEntryName = "META-INF/versions/$versionsEntry"

        val tmp = clipFile.toPath().resolveSibling(clipFile.name + ".tmp")
        ZipOutputStream(tmp.toFile().outputStream().buffered()).use { out ->
            ZipFile(clipFile).use { zip ->
                for (entry in zip.entries()) {
                    // 丢弃运行时补丁清单（patch 与 original 不同容器，Riceear 必然失败），并避免与嵌入条目重名
                    if (entry.name == "META-INF/patches.list" || entry.name == clipEntryName) continue
                    out.putNextEntry(ZipEntry(entry.name))
                    if (!entry.isDirectory) {
                        zip.getInputStream(entry).use { input -> input.copyTo(out) }
                    }
                    out.closeEntry()
                }
            }
            out.putNextEntry(ZipEntry(clipEntryName))
            serverFile.inputStream().use { input -> input.copyTo(out) }
            out.closeEntry()
        }
        Files.move(
            tmp,
            clipFile.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
        )
        logger.lifecycle("[LMili] paperclip 已内嵌 patched server 条目 '{}' 并移除 patches.list", clipEntryName)
    }
}

tasks.named("createPaperclipJar") {
    finalizedBy(embedServerInPaperclip)
}

fill {
    project("lmili")
    versionFamily(paperweight.minecraftVersion.map { it.split(".", "-").takeWhile { part -> part.toIntOrNull() != null }.take(2).joinToString(".") })
    version(paperweight.minecraftVersion)

    build {
        channel = providers.gradleProperty("channel").map { BuildChannel.valueOf(it.uppercase()) }

        downloads {
            register("server:default") {
                file = tasks.createPaperclipJar.flatMap { it.outputZip }
                nameResolver.set { project, _, version, build -> "$project-$version-$build.jar" }
            }
        }
    }
}

// --- Mili start: normalize minecraft source file-name casing before compiling ---
// paper 上游补丁的文件名沿用旧 vanilla 大小写（如 EnderMan.java / RedStoneWireBlock.java），
// 而 public 类名已是 Enderman / RedstoneWireBlock。Windows 大小写不敏感会折叠成同一文件，
// Linux 下会多出一个文件并让 javac 报 "class X is public, should be declared in a file named X.java"。
// 挂在 compileJava 的 doFirst：保证在所有 paperweight 任务（含 runLmiliSetup 这类会 reset 工作区的）
// 之后、javac 之前执行，改名不会被重置覆盖。
tasks.named<JavaCompile>("compileJava") {
    doFirst {
        val javaRoot = layout.projectDirectory.dir("src/minecraft/java").asFile
        if (!javaRoot.isDirectory) {
            logger.lifecycle("[LMili] normalize: $javaRoot is not a directory, skipping")
            return@doFirst
        }
        fun git(vararg args: String) {
            val exit = ProcessBuilder(listOf("git") + args).directory(javaRoot).start().waitFor()
            if (exit != 0) {
                throw GradleException("git ${args.joinToString(separator = " ")} failed in $javaRoot (exit $exit)")
            }
        }
        val rootPath = javaRoot.toPath()
        fun rel(file: File): String = rootPath.relativize(file.toPath()).toString().replace('\\', '/')
        val pattern = Regex(
            """^public\s+(?:final\s+|abstract\s+|sealed\s+|non-sealed\s+)*(?:class|interface|enum|record)\s+(\w+)""",
            RegexOption.MULTILINE,
        )
        var scanned = 0
        var changed = 0
        javaRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".java") }.forEach { f ->
            scanned++
            val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
            val type = pattern.find(text)?.groupValues?.get(1) ?: return@forEach
            if (f.nameWithoutExtension == type) return@forEach
            val target = File(f.parentFile, "$type.java")
            if (target.exists()) {
                // Both casings present. Identical bytes means the old name is a stale
                // duplicate; differing bytes keeps the correctly named file.
                if (runCatching { f.readBytes().contentEquals(target.readBytes()) }.getOrDefault(false)) {
                    runCatching { f.delete() }
                    git("rm", "--ignore-unmatch", rel(f))
                    logger.lifecycle("[LMili] normalized minecraft source file name (duplicate): ${f.name} removed")
                    changed++
                } else {
                    logger.warn("[LMili] case-only file clash, keeping $target over $f")
                }
                return@forEach
            }
            git("mv", rel(f), rel(target))
            logger.lifecycle("[LMili] normalized minecraft source file name: ${f.name} -> ${target.name}")
            changed++
        }
        logger.lifecycle("[LMili] normalize minecraft source file names: scanned=$scanned changed=$changed")
        if (changed > 0) {
            git("add", "-A")
            git("commit", "--allow-empty", "-m", "normalize minecraft source file name casing")
        }
    }
}
// --- Mili end ---
