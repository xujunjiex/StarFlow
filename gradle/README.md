# 按需验证

用户视角端到端验证优先使用 [verify-starflow](../.agents/skills/verify-starflow/SKILL.md)；单测按需聚焦运行，规则见 [AGENTS.md](../AGENTS.md#验证tdd-与设备安全)。

| 入口 | 作用 |
|---|---|
| `python .agents/skills/verify-starflow/scripts/control_starflow.py <launch\|doctor\|drive\|evidence\|cleanup>` | 隔离驱动 5 条核心用户路径并落盘 `out/verify-starflow/evidence/<run-id>/` 证据 |
| `.\gradlew.bat :app:compileVerifyStarFlow` | 仅编译 `com.moe.starflow.verify.*` 驱动与共享夹具 |
| `.\gradlew.bat :app:verifyStarFlow -PverifyJourney=<id\|all>` | 仅编译并运行用户路径驱动 |
| `.\gradlew.bat :app:verificationPlan -PtestClasses=完整类名` | 校验编译裁剪选集，不编译、不执行 |
| `.\gradlew.bat :app:testFocused -PtestClasses=完整类名` | 仅编译并运行指定 1–3 个单测类（逗号分隔，不支持通配符） |
| `.\gradlew.bat :app:testAllUnit` | 运行全部调试单测（不含验证驱动），仅在用户明确要求时执行 |
| `python gradle/check_readme.py` | README 发布门禁：版本行、图片归位/分组/标签/引用；规则单测为 `python -m unittest discover -s gradle -p "test_check_readme.py"` |

## 裁剪约定

- `gradle/verification.gradle` 在配置期同时裁剪 Kotlin/Java 编译、kapt stubs 与 JUnit 过滤；测试文件名须与顶层类名一致（`*Test.kt`/`*Tests.kt`），共享夹具不使用这些后缀。
- 只依据当次命令结果判断，旧报告不算本轮结论；连接设备操作统一走 [guard/README.md](../guard/README.md)。
