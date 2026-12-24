---
title: LMili 项目代码审查与 bug 修复工作流
scope: workspace
owner: "Mili"
summary: |
  面向 LMili（基于 Folia 的 Minecraft 26.3 服务端核心）的系统性代码审查与修复工作流。覆盖 Java 源码并发安全、NPE、整数溢出、时间尺度混淆、线程静默死亡，以及统一调度、插件身份、Nexus、配置系统的接线核实。
tags: [code-review, bug-fix, concurrency, minecraft, lmili]
---

# LMili 代码审查与 bug 修复工作流

## 目标

对 LMili（基于 Paper → Folia fork 链的 Minecraft 26.3 服务端核心，包名 `fun.bm.mili`）进行系统性 bug 排查与修复，覆盖 Java 源码中的并发安全、NPE、整数溢出、时间尺度混淆、线程静默死亡等问题，并核实文档/API 断言与当前代码一致。

## 适用场景

- 全项目代码审查（Java）
- 区域调度系统稳定性优化
- 插件身份系统（`lmili.json` / PluginId / PluginStatus）接线排查
- Nexus 服务端—客户端通道排查
- 配置模块（TOML + `@ConfigInfo`）行为核对
- 网络连接稳定性优化

## 何时触发

- 大规模代码变更后需要全面审查
- 服务器线程静默死亡或 OOM 崩溃
- region tick 停摆、任务 ID 碰撞或跨区任务丢失
- 插件加载被拒（`NO lmili.json` / 非 `LMILI_REQUIRED`）
- 文档与代码口径可能不一致

## 前提条件

- JDK 25
- 项目已 `applyAllPatches` 并可成功编译
- 低配机器构建时限制堆：`-Xmx768m~1400m`、`--no-daemon`、`--max-workers=1`

## 工作流步骤

### 1. 环境准备

```powershell
JDK 25
.\gradlew.bat :lmili-server:compileJava --no-daemon --max-workers=1
```

首次构建必须先应用补丁：

```powershell
.\gradlew.bat applyAllPatches --no-configuration-cache --no-build-cache --no-daemon --max-workers=1
```

### 2. Java 代码审查

按严重程度分类排查：

**致命级 — 线程静默死亡**：
- 搜索 `catch(Exception)`，在调度器/线程上下文中改为 `catch(Throwable)`
- 涉及 `ScheduledExecutorService`、`CompletableFuture`、线程池的所有 catch 块
- region 线程与全局 tick 线程边界上的任务隔离（不得跨边界直接读写 moonrise region 状态）

**致命级 — 数据损坏**：
- 检查浮点位操作（如 `SCORE_MASK` 破坏 double 位布局）
- 检查 writeIndex 溢出（`Math.floorMod` 替代 `%`）
- 检查时间尺度混淆（游戏刻 vs 毫秒 vs 系统时间）

**资源泄漏级**：
- 检查 Map/Queue 无限增长（TTL 清理或上限）
- 检查 `Deflater`/`RandomAccessFile`/`FileChannel` 未在 finally 关闭
- 检查 UUID/PluginId 注册后未注销

**并发竞态级**：
- 检查 `volatile boolean` 初始化标志（改为 `AtomicBoolean.compareAndSet`）
- 检查异步遍历 Bukkit 集合（先快照为 ArrayList）
- 检查 `getLocation()` 多次调用竞态（调用一次存入局部变量）
- 检查 `.equals()` 模式 NPE（改为 `Objects.equals()`）

**平台交互级**：
- 插件自建线程（`new Thread` / `Executors` / `supplyAsync` / `Thread.sleep`）一律视为问题，应走 `Mili.scheduler()`
- 世界创建、跨世界方块读取触碰 region 线程校验的路径需单独核实
- `o_linear` 区块存储等共享数据结构的竞态

### 3. 验证

```powershell
# 编译
.\gradlew.bat :lmili-server:compileJava --no-daemon --max-workers=1

# 单元测试（注意：compileTestJava 存在与本次改动无关的既有失败项）
.\gradlew.bat :lmili-server:test --no-daemon --max-workers=1

# 产出可运行服务端
.\gradlew.bat :lmili-server:createPaperclipJar --no-daemon --max-workers=1

# 本地跑起来验收
.\gradlew.bat :lmili-server:runPaperclip --no-daemon --max-workers=1
```

### 4. 修复标记

所有对生成树（paper-server / folia-server）的改动必须先在对应子仓库 `git commit`，再导出补丁并用 `// Mili start` / `// Mili end` 包裹：

```powershell
.\gradlew.bat :lmili-server:rebuildPaperServerFeaturePatches
.\gradlew.bat :lmili-server:rebuildMinecraftFeaturePatches
.\gradlew.bat :lmili-server:rebuildAllServerPatches
```

根项目**没有** `rebuildPatches` 任务。补丁目录与数量见 [docs/PATCH_MAINTENANCE_GUIDE.md](docs/PATCH_MAINTENANCE_GUIDE.md)。

## 质量门

- `:lmili-server:compileJava` 通过
- 新增/修改的对外行为在文档中有一致描述（以代码为准改文档）
- 没有引入自建线程或非 LMILI_REQUIRED 的调度委托

## 异常处理

- 编译错误先确认 JDK 是 25（不是 21）
- `applyAllPatches` 报补丁冲突：不要手工改生成树了事，回到子仓库修提交再重导
- 启动期大量 `[LMili][PluginID] ... forced disabled`：说明插件缺 `lmili.json` 或 delegation 值不对
- 调度 API 返回 no-op：标准启动路径下公共调度器在加载任何插件之前已注册（`DedicatedServer` → `RegionizedServer.init()`），STARTUP 插件 `onEnable` 可直接用；出现 no-op 说明走了非标准启动路径或注册被挪后，属回归

## 维护记录

- 版本 0.4 — 适配 LMili 26.2：模块名 `lmili-api` / `lmili-server`，任务前缀 `:lmili-server:`，JDK 路径 `~/.gradle/jdks/temurin-25/jdk-25.0.5.1+2`；补充身份系统、Nexus、配置系统与补丁导出流程。
- 版本 0.3 — 移除 Rust/JNI 相关内容（项目已纯净化为 Folia + API + 稳定性修复）
- 版本 0.2 — 适配 Mili 26.2 分支，JDK 25
