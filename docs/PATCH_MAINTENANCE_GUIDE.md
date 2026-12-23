# LMili 补丁维护指南

本文描述当前仓库的补丁体系与真实维护流程。**本仓库的改动不能只靠主仓库提交生效**——
`paper-server/`、`folia-server/`、`paper-api/`、`lmili-server/src/minecraft/` 都是 paperweight 生成的
独立 git 仓库/源码树，且被 `.gitignore` 忽略（`/paper-server`、`/folia-server`、`/paper-api`、
`/lmili-server/src/minecraft`），必须导出成补丁文件才会进入版本控制。

## 1. 上游基线

构建从 PaperMC/Folia 拉取源码，基线 commit 记录在 `gradle.properties`：

```
foliaRef=57f643f10e0a9d01024773232d38ae666067d593
```

`settings.gradle.kts` 用 `paperweight.upstreams.register("folia") = github("PaperMC", "Folia")`，
并引入 `moe.luminolmc.hyacinthusweight.patcher` / `hyacinthusweight.core`（版本见 `weightVersion`）。
paperclip 侧是 `hyacinthusclip`（版本见 `clipVersion`）。

## 2. 目录与数量（实测）

| 位置 | 内容 | 是否参与构建 |
| --- | --- | --- |
| `lmili-server/minecraft-patches/merged-v3/` | 32 个合并补丁（01–06 consolidated + 07–34 定向修复，缺 05/16） | 是 |
| `lmili-server/minecraft-patches/sources/` | 5 个 file patch（`LMiliWatchdogThread` + `scheduler/LMili{Async,GlobalRegion,Region}Scheduler`、`LMiliRepeatingSchedule`） | 是 |
| `lmili-server/minecraft-patches/features/`、`resources/` | 空 | 否 |
| `lmili-server/paper-patches/merged-v3/` | 顶层 7 个（01/02/03/04/06 + `95-remove-folia-supported-check` + `99-wire-lmili-schedulers`） | 是 |
| `lmili-server/paper-patches/merged-v3/features/` | 6 个（95–100） | 是 |
| `lmili-server/folia-patches/{features,files}/` | 均为空（folia-server 仅有 1 个 file-patch 提交留在生成仓库历史里） | 否 |
| `lmili-api/paper-patches/merged-v3/` | 4 个（01/03/04/06） | 是 |
| `lmili-api/paper-patches/features/` | 4 个同名副本 | 是 |
| `lmili-api/paper-patches/features-original/` | 11 个原始补丁 | **仅存档** |

要点：

- **没有** `paper-patches/features/` 这种原始目录，也没有 `lophine-patches/`；特征补丁都在 `merged-v3/features/`。
- `scripts/merge_patches_v3.py` 是当前口径（跨补丁行号依赖 + 每个文件只出现在一个补丁）；
  `merge_patches.py` / `merge_patches_v2.py` 是历史版本。
- `lmili-server/src/minecraft/java/` 是 **paperweight 生成的源码树**（本地保留、不入库，`.gitignore` 已排除）；
  每次构建/CI 由 `applyAllPatches` 从 `minecraft-patches/{features,sources,resources}` 重建。
  本地仍需保留它：NMS 侧改动的 commit→rebuild→tag `file` 前移闭环依赖其中的 git 历史。

## 3. 导出流程

以改 Paper 侧代码为例：

```bash
# 1) 在生成仓库里改代码（例如 paper-server/）
cd paper-server
git status                     # 确认改动在这个子仓库里

# 2) 在该子仓库本地 commit（必须！rebuild 任务依赖子仓库的提交历史）
git add -A && git commit -m "lmili: 你的改动说明"

# 3) 导出补丁
./gradlew :lmili-server:rebuildPaperServerFeaturePatches      # 只重建 feature 补丁
#   :lmili-server:rebuildPaperServerFilePatches                # 只重建 file 补丁
#   :lmili-server:rebuildPaperServerPatches                    # 两者都重建
#   :lmili-server:rebuildAllServerPatches                      # 全部
#   Minecraft 侧：:lmili-server:rebuildMinecraftFeaturePatches / ...FilePatches / ...SourcePatches / ...ResourcePatches

# 4) 检查生成的 .patch，然后在主仓库提交补丁文件
```

不先 commit 就 rebuild，会因为 stash/checkout 机制导出 0 个补丁。改名或删除补丁后**不要重复跑同一条 rebuild**
（重建过程会重写目标目录，可能把刚生成的补丁删掉）；必要时先备份。

常用构建/运行任务（`./gradlew :lmili-server:tasks --all` 可核对）：

| 用途 | 任务 |
| --- | --- |
| paperclip 产物 | `:lmili-server:createPaperclipJar`（finalizedBy `embedServerInPaperclip`） |
| 启动 | `:lmili-server:runServer` / `runDevServer` / `runPaperclip` / `runBundler` |
| 测试 | `:lmili-server:test`（`**/*Test`+`**/*TestSuite`，`forkEvery=1`，排除 `Slow`） |
| 补丁应用 | 根 `applyAllPatches`；server 侧 `applyAllServerPatches` / `applyMinecraftPatches` / `applyPaperServerPatches` / `applyFoliaServerPatches` |
| 补丁重建 | 见上表 + `rebuildAllServerPatches` |

注意：根项目**不存在** `rebuildPatches` 这个任务，CI 脚本里的提法是误导。

## 4. 标记规范

自有改动用注释包裹，便于与上游区分：

```java
// Mili start - fix: 说明
... 你的代码 ...
// Mili end
```

构建脚本里也使用同一约定（可见 `lmili-server/build.gradle.kts` 的 `// LMili start - ...` / `// LMili end`）。
上游遗留标记（`// Luminol - ...`、`// Leaves start/end`、`// Pufferfish start/end`）保留原样。

## 5. 上游升级步骤

1. 更新 `gradle.properties` 的 `foliaRef` 到新基线 commit。
2. 清理生成仓库并重新 apply：根 `./gradlew applyAllPatches`（= `applyFoliaPatches` + `applyAllServerPatches`）。
3. 逐个处理冲突：冲突时**优先保留 LMili 自有修改**（尤其调度接线、身份引导、配置系统），再补回上游新行为。
4. 核对关键改动是否仍然生效：例如 `99-wire-lmili-schedulers`、`95-remove-folia-supported-check`；
   启动顺序（调度器先于插件启用）由 `lmili-server/src/minecraft/java` 的源码直接承载——
   `DedicatedServer` 在 `loadPlugins` 前调用 `RegionizedServer.init()`，`MinecraftServer.initPostWorld`
   保留幂等兜底调用。上游同步最容易覆盖这三处，需重点检查 `RegionizedServer.initialised`
   与 `TickRegions.start()` 的幂等分支没有被还原。
5. 全量重建补丁并 diff 检查：`./gradlew :lmili-server:rebuildAllServerPatches`。
6. 编译验证：`./gradlew :lmili-server:compileJava`；低配机加
   `--offline --no-daemon -Dorg.gradle.jvmargs="-Xmx1400m -XX:+UseG1GC"`。
7. 跑测试与实服：`:lmili-server:test`；起服确认 `[LMili][PluginID] Registered ...` 与
   `/pld list`、`/bar tps` 正常。

## 6. 检查脚本

- `scripts/check_java_structure.py`：免 JVM 的括号/方法结构检查。
- `scripts/check_java_symbols.py`：包名↔目录一致性、import 可解析性、改名残留、同源根重名类。
- `scripts/inject_kotlin.py`：强制 Kotlin 版本（当前 2.3.21）。
- `scripts/SetENV.sh`：CI 发布环境变量。

## 7. 常见错误

- **改了 `paper-server/` 但主仓库没变化**：生成仓库被 gitignore，必须导出补丁。
- **rebuild 输出 0 个补丁**：忘了在子仓库 commit。
- **`Unknown toolchains`/`release 25` 报错**：JDK 不是 25；本机可用 `~/.gradle/jdks/temurin-25/jdk-25.0.5.1+2`。
- **编译报 `NoClassDefFoundError` 类在 `fun.bm.mili.api` 下**：引用了 Central 精简版 API，改用最新 release 或本地完整版。
