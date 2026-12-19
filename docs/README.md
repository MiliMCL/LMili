# LMili 文档索引

本目录是 LMili（Minecraft 26.2 服务端核心）的文档中心。建议先读 [WIKI.md](WIKI.md) 建立整体图景，再按需要深入。

## 快速入口

| 文档 | 内容 |
| --- | --- |
| [WIKI.md](WIKI.md) | 五张卡片架构、启动顺序时间线、调度 API 选择树、配置与命令速查 |
| [LMili项目介绍.md](LMili项目介绍.md) | 项目定位、模块职责、版本与构建坐标、补丁体系概览 |
| [PROJECT_SUMMARY_AND_POSITIONING.md](PROJECT_SUMMARY_AND_POSITIONING.md) | 与同类核心的定位对比、已接通项与已知缺口、验收点 |
| [CONFIG_FORMAT.md](CONFIG_FORMAT.md) | TOML 配置格式、`@ConfigInfo` 约束、加载期自检与模板导出 |

## 插件开发

| 文档 | 内容 |
| --- | --- |
| [LMili核心插件开发指南.md](LMili核心插件开发指南.md) | 最小可用插件、三条硬规则、调度 API 用法、常见坑与验证清单 |
| [UNIFIED_SCHEDULER_API.md](UNIFIED_SCHEDULER_API.md) | `Mili.scheduler()` / `UnifiedSchedulerAPI` / 两个同名 `PluginScheduler` 消歧与签名 |
| [Plugin-Identity-System-zh.md](Plugin-Identity-System-zh.md) | `lmili.json`、PluginId、状态机、运行时上下文、`/pluginid` 排查 |
| [LMili插件统一管理与开放能力设计.md](LMili插件统一管理与开放能力设计.md) | 区块调度开放、渲染下发与预加载、内容嵌入与专有时间刻、运行时插件加载的统一设计 |
| [LMili插件开发者契约.md](LMili插件开发者契约.md) | 面向插件开发者的对外的元数据声明、运行时义务、调度与冲突处置契约 |

## 维护与内部

| 文档 | 内容 |
| --- | --- |
| [PATCH_MAINTENANCE_GUIDE.md](PATCH_MAINTENANCE_GUIDE.md) | 补丁目录与导出流程、上游升级步骤、标记规范 |
| [CENTRAL_COORDINATOR.md](CENTRAL_COORDINATOR.md) | 中央协调器与统一运行时的内部设计 |
| [API_GUIDELINES.md](API_GUIDELINES.md) | API 设计与兼容性约定 |
| [FIDELITY_MATRIX.md](FIDELITY_MATRIX.md) | `chunk-parallel-mode` 等开关的行为契约矩阵 |
| [BENCHMARK_METHODOLOGY.md](BENCHMARK_METHODOLOGY.md) | 基准测试方法学与采样口径 |
| [REFACTOR_PLAN_*.md](REFACTOR_PLAN_Chunk_Pipeline.md) | 既有重构计划存档 |
| [nexus/](nexus/README.md) | Nexus 服务端—客户端通道协议与用法 |

## 根目录元文件

- [README.md](../README.md) / [README_EN.md](../README_EN.md)：项目门面
- [CHANGELOG.md](../CHANGELOG.md)：变更记录
- [SKILL.md](../SKILL.md)：代码审查与修复工作流
- [CODEBUDDY.md](../CODEBUDDY.md)：AI 助手协作约定
