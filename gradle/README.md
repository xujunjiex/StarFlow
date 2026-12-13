# 按需验证

本目录维护 Gradle 验证入口与旧源码守卫清单。用户视角端到端验证优先使用项目级技能 [verify-starflow](../.agents/skills/verify-starflow/SKILL.md) 与功能地图 [features/README.md](../.agents/skills/verify-starflow/features/README.md)；单元测试仅按需聚焦运行，不把全套检查作为日常固定步骤。

## 入口

从仓库根目录调用 Gradle Wrapper，保留默认 daemon 和缓存。

| 任务 / 命令 | 范围 |
|---|---|
| `python .agents/skills/verify-starflow/scripts/control_starflow.py <launch\|doctor\|drive\|evidence\|cleanup>` | 用户视角端到端验证闭环（隔离运行、驱动真实 Activity/Fragment/持久化、落盘 View 树与状态证据） |
| `:app:compileVerifyStarFlow` | 只编译 `com.moe.starflow.verify.*` 验证驱动与共享夹具，不执行测试 |
| `:app:verifyStarFlow -PverifyJourney=<id\|all>` | 仅编译并运行用户路径验证驱动，跳过其余 300+ 单测 |
| `:app:verificationPlan -PtestClasses=完整类名` | 输出选集并核对实际 Kotlin 编译输入，不编译、不执行测试 |
| `:app:testFocused -PtestClasses=完整类名` | 只编译指定行为单测与共享夹具，再运行指定类 |
| `:app:testDebugUnitTest` | 既有调试单元测试入口，默认排除验证驱动与纯源码文本守卫 |
| `:app:testSourceGuards` | 显式运行 `gradle/source-guards.txt` 中的旧源码守卫 |
| `:app:testAllUnit` | 显式运行全部调试单元测试（不含验证驱动），包含旧源码守卫 |

用户路径优先通过 `control_starflow.py` 验证并留存 `out/verify-starflow/evidence/<run-id>/` 证据；需要细粒度单测补充时再选 1–3 个行为测试跑 `:app:testFocused`。完整测试套件仅在用户明确要求时运行；用户要求不测试时不运行测试或 lint。

## 编译裁剪

`gradle/verification.gradle` 在配置阶段将未选中的测试源文件同时排除出 Kotlin 编译、kapt stubs 和 Java 编译。JUnit 的运行过滤单独保留，避免历史编译输出混入本次运行。正式应用代码仍按正常依赖编译。

测试文件采用 `*Test.kt`、`*Tests.kt` 或对应 Java 命名，文件名与顶层类名一致；共享夹具使用独立文件，不使用这些后缀。测试之间不要继承或引用其他测试类的私有实现；共用逻辑放在夹具中，否则单独编译该测试时应当失败并修正依赖，不自动扩大运行范围。

## 源码守卫

`gradle/source-guards.txt` 仅收录已确认通过读取源码并匹配字符串、正则或位置来检查实现的旧守卫。保留原文件以便确有接线审查需求时显式运行 `:app:testSourceGuards`，不再新增实现文本匹配守卫。

## 失败处理

只检查当前命令生成的结果与当次 `out/verify-starflow/evidence/<run-id>/` 证据；旧报告不是本轮结论。断言失败先区分产品行为、夹具、环境与过时源码匹配，不自动扩大到整包回归、完整 lint 或未经授权的真机操作。连接设备仍遵循 [安全安装说明](../guard/README.md)。
