# 按需验证

本目录维护 Gradle 验证入口。用户视角端到端验证优先使用项目级技能 [verify-starflow](../.agents/skills/verify-starflow/SKILL.md) 与功能地图 [features/README.md](../.agents/skills/verify-starflow/features/README.md)；单元测试仅按需聚焦运行，不把全套检查作为日常固定步骤。

## 入口

从仓库根目录调用 Gradle Wrapper，保留默认 daemon 和缓存。

| 任务 / 命令 | 范围 |
|---|---|
| `python .agents/skills/verify-starflow/scripts/control_starflow.py <launch\|doctor\|drive\|evidence\|cleanup>` | 用户视角端到端验证闭环（隔离运行、驱动真实 Activity/Fragment/持久化、落盘 View 树与状态证据） |
| `:app:compileVerifyStarFlow` | 只编译 `com.moe.starflow.verify.*` 验证驱动与共享夹具，不执行测试 |
| `:app:verifyStarFlow -PverifyJourney=<id\|all>` | 仅编译并运行用户路径验证驱动，跳过其余单元测试 |
| `:app:verificationPlan -PtestClasses=完整类名` | 输出选集并核对实际 Kotlin 编译输入，不编译、不执行测试 |
| `:app:testFocused -PtestClasses=完整类名` | 只编译指定行为单测与共享夹具，再运行指定类 |
| `:app:testDebugUnitTest` / `:app:testAllUnit` | 调试单元测试全集（不含 `verify-starflow` 驱动），仅在用户明确要求时运行 |

用户路径优先通过 `control_starflow.py` 验证并留存 `out/verify-starflow/evidence/<run-id>/` 证据；需要底层行为回归时再选 1–3 个测试跑 `:app:testFocused`。用户要求不测试时不运行测试或 lint。

## 编译裁剪

`gradle/verification.gradle` 在配置阶段将未选中的测试源文件同时排除出 Kotlin 编译、kapt stubs 和 Java 编译。JUnit 的运行过滤单独保留，避免历史编译输出混入本次运行。正式应用代码仍按正常依赖编译。

测试文件采用 `*Test.kt`、`*Tests.kt` 或对应 Java 命名，文件名与顶层类名一致；共享夹具使用独立文件，不使用这些后缀。测试之间不要继承或引用其他测试类的私有实现；共用逻辑放在夹具中。

## 测试编写准则（TDD）

新增或修改测试遵循红→绿→重构的垂直切片流程（见 [AGENTS.md](../AGENTS.md#构建测试与设备)）：先确定公共边界（seam），一次写一条失败的行为测试再补最小实现。禁止新增源码文本/正则守卫、重言式常量/data class 断言、私有方法反射测试、内部调用顺序断言和自研类 mock 漂移。

## 失败处理

只检查当前命令生成的结果与当次 `out/verify-starflow/evidence/<run-id>/` 证据；旧报告不是本轮结论。断言失败先区分产品行为、测试夹具与运行环境，不自动扩大到整包回归、完整 lint 或未经授权的真机操作。连接设备仍遵循 [安全安装说明](../guard/README.md)。
