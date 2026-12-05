# LMili 配置格式说明

## 为什么仍是一份 TOML

LMili 的配置没有「换一种格式」，仍然是单个 TOML 文件 `lmili_config.toml`。这一点是有意的取舍：服务端要直接读写的配置需要解析器足够小、可带注释、支持表格与嵌套键、可在运行时原地改写并保留用户手写内容。TOML 在这四项上都成立，而 LMili 的 `TomlConfigData` 已经把加载、保存、注释读写和嵌套键补齐了；换成 YAML 只会引入缩进敏感性与更重的解析依赖，换成 JSON 则失去注释能力——两者都会让「用户改配置」变难。因此真正要动的不是容器格式，而是格式的**可读性、容错性与自解释性**。

## 模块组织

模块位于 `fun.bm.mili.config.modules`（编译期扫描的包名，见 `ConfigManager.initConfigs()`），
按 `@ConfigClassInfo(category = ...)` 分类：`experiment`、`fixes`、`function`、`misc`、
`optimizations`（`nexus` 模块也归入 `function` 类别）。`unsupported` 与 `removed` 是
`EnumConfigCategory` 中的预留类别，当前没有模块使用。全量共 68 个模块类。字段是静态字段，
键名由 `@ConfigInfo.name()` 给出。

## 三处让配置变简单的改动

第一处是**取值约束声明**。配置字段上的 `@ConfigInfo` 新增了 `range()` 与 `choices()` 两个可选属性。
前者写作 `{最小值, 最大值}`（含端点），对 `int` / `long` / `double` / `float` 字段生效；后者是一组允许的
字符串（大小写不敏感比较）。两者都不声明时行为与旧版本完全一致。约束的意义在于把错误提前：用户把
`experiment.region_tick_pool.worker-count` 写成 9999 之后，加载阶段就会看到一行提示，说明允许范围是多少，
并且运行值会被改回默认值，而不是等到运行期表现为区域 tick 卡死或线程爆炸。

第二处是**加载期自检与自愈**。`handleExistingConfig` 在把文件里的值写入静态字段之后会校验一次约束。
越界或不在候选集合内的值会被记为一条诊断，计数器加一，运行值与文件值同时回落到默认值；如果该字段
标注了 `@HotReloadUnsupported`（`ConfigsInstance` 中记为局部变量 `doNotReload`），则只修正文件并记录问题，
不动运行态。所有修正只在启动日志里以 WARN 汇总一次。诊断清单被限制在五十条以内
（`ConfigsInstance.getValidationIssues()`，超出会附一条「其余问题已省略」），同时提供
`getValidationResetCount()` 与只读的问题清单，供诊断页面或管理命令取用。

第三处也是最强的一处：**首次启动导出全量模板**。默认配置文件只补写当前缺失的键，老用户的文件缺少新模块的键时无从发现。现在首次启动（`alreadyInit` 之前）会额外生成
`<name>_global_config.example.toml`（本工程即 `lmili_global_config.example.toml`），
里面按模块列出全部键、默认值与 `@ConfigInfo.comments()` 里的中文说明。它只在文件不存在时生成，
绝不会覆盖用户已经存在的任何内容。

## 使用约束注解

给一个数值字段加范围约束：

```java
@ConfigInfo(
        name = "grace-period-seconds",
        comments = "世界内零玩家多久后开始剥离（秒）。",
        range = {0, 3600})
public static int gracePeriodSeconds = 10;
```

字符串模式类字段则使用 `choices`：

```java
@ConfigInfo(
        name = "chunk-parallel-mode",
        comments = "region 内 chunk tick 的并行模式...",
        choices = {"parallel", "serial"})
public static EnumChunkParallelMode chunkParallelMode = EnumChunkParallelMode.PARALLEL;
```

比较时忽略大小写，因此 `Normal` 也能通过校验；一旦写了 `normall` 这类拼写错误，加载时会得到明确提示并被改回默认值。

## 校验顺序与失败语义

字段处理的实际顺序是：读取文件值、必要时做类型转换（转换失败且允许自动重置时先回退默认值）、
写入运行字段、然后才做约束校验。这个顺序是必要的——只有拿到转换后的真实类型，才能判断它是不是
`Number` 或 `String`，否则约束注解会对错误的类型产生误判。校验失败时的行为分两种情况：支持热重载的
字段运行值立即回落默认值，下一次 reload 就能生效；标注 `@HotReloadUnsupported` 的字段只修正磁盘文件，
运行值维持到下次重启。两种情况都会写入诊断清单与计数，并在启动时汇总。

## 向后兼容

这次改造没有新增第二种配置格式，也没有改变任何既有键名与既有 TOML 结构。未声明约束的字段走原来的路径；声明了约束但取值合法时同样无感。唯一的可见变化有两处：首次启动会多出一个 `.example.toml` 文件，以及当配置确实越界时日志里多出一行 WARN。
