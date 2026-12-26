# 仓库协作规则

StarFlow 是 Android 10+ 翻译应用；源码与测试是实现真值，架构与构建入口见 [CLAUDE.md](CLAUDE.md)。

## 任务范围与变更纪律

- 一次只完成一个可独立验收的改动；功能修复、结构重构和无关清理分开处理，保留已有未提交改动。
- 新增状态优先从已有事实派生；新增组件或后台任务须明确创建、更新与取消/释放所有权。
- 同一缺陷存在于两个以上对称实现（双悬浮窗服务、多代 OCR、本地模型持有器）时提取最小共用辅助单元，禁止复制粘贴补丁。
- 单次修复预计新增 >150 行生产代码或重构 >2,000 行大文件时，先给出最小方案与拆解评估。
- 符号重命名、删除或迁移后同步核对受影响的指南文档；不向仓库写入代理、设备标识、凭据或私钥。

## 本地与远端边界

- 仅本地维护（不提交）：`docs/`、`tools/`、`.reference/`、根目录 `/models/`、APK、QA 截图、日志与临时样本。
- 纳入远端：`sr/`、`guard/`、`patches/`、`app/src/main/res/` 产品资源、`.agents/skills/`、根 `AGENTS.md` / `CLAUDE.md` 与模块 `CLAUDE.md`。
- `app/src/main/assets/` 仅存放应用运行时必需资产；`llamacpp/src/main/cpp/llama.cpp/` 遵循上游规则。

## README 与发布

- 每次版本更新必须同步更新 README：顶部 `当前版本：X.Y.Z` 与 `app/build.gradle` 的 `versionName` 一致，并核对功能说明、下载链接、构建说明、项目结构与致谢。
- README 新增或替换的演示图必须放在对应功能的 `###` 小节正文；同一功能 2–3 张图一行居中、图下 `<sub>` 标签与图片一一对应；不得把无关图片集中堆在概述或节首，不得出现单图一组或未引用图片资源。详细规范见 [release-replace](.agents/skills/release-replace/SKILL.md)。
- 发布前必须运行 `python gradle/check_readme.py` 并通过；门禁失败不得提交发布改动、打 tag 或上传 APK。

## 验证、TDD 与设备安全

- 使用 Gradle Wrapper 复用 daemon 与增量缓存；日常不加 `clean`、`--rerun-tasks` 或 `--no-daemon`。用户要求不测试时不追加测试或 lint。
- **用户路径验证**：行为修复优先用 [verify-starflow](.agents/skills/verify-starflow/SKILL.md) 驱动真实页面并留存 `out/verify-starflow/evidence/` 证据。
- **聚焦单测与 TDD**：需要底层回归时仅选 1–3 个类跑 `:app:testFocused -PtestClasses=完整类名`（`:app:testAllUnit` 仅在用户明确要求时运行）。新增/修改单测按「确定公共 seam → 一条失败测试 → 最小实现变绿」垂直切片推进；禁止批量先写全套测试、重言式常量/data class 断言、私有反射、内部调用顺序断言与 mock drift。
- **严禁擅动用户手机**：未经当次明确授权，不得在连接设备上启动应用、点击、滑动、按键、截屏、录屏、运行仪器化测试、卸载或清数据。
- **安全安装授权**：首次安装须由用户明确要求并走 `python guard/install_safe.py <apk> --confirm`；同会话首次校验通过后，设备在线时可直接安全覆盖安装，遇断开、签名/数据校验失败或报错立即停下询问。
- **提交与推送分离**：计划完成并验证后自动创建本地 Git 提交（仅含本次任务文件，用户明确要求不提交时除外）；仅在用户明确要求时推送远端。

## 规则与自动强制器对照表

下列规则已由代码、构建或发布门禁强制拦截，无需靠人工记忆；临时豁免须写在违例同行并注明原因、到期日与人工批准（`// starflow-allow: <reason> (expires YYYY-MM-DD, approved: <name>)`）。

| 规则 | 强制器 |
|---|---|
| 禁用与 `Theme.MT` 冲突的 `MaterialAlertDialogBuilder` | `:app:checkStarFlowInvariants`（`gradle/invariants.gradle`） |
| 禁用陈旧 `values-en/` 且 `values/` 与 `values-zh/` 译文键对齐 | `:app:checkStarFlowInvariants` + `MissingTranslation` fatal lint |
| 清单禁用 `READ/WRITE/MANAGE_EXTERNAL_STORAGE`（统一走 SAF） | `:app:checkStarFlowInvariants` |
| 漫画/小说阅读器禁用直调 `Toast.makeText`（走 `AppNotice`） | `:app:checkStarFlowInvariants` |
| `library/` 禁用 `fallbackToDestructiveMigration` | `:app:checkStarFlowInvariants` |
| 默认单测禁用 `src/main/` 源码文本守卫与静默 `assumeTrue` | `:app:checkStarFlowInvariants` |
| 规范文档统一 UTF-8 + LF 且无本机路径 | `:app:checkStarFlowInvariants` |
| 禁止卸载、`connected*` 及 `managedDevice` 任务抹用户数据 | `guard/gradle-init/device-guard.gradle` + `guard/install_safe.py` |
| 发布包必须匹配历史签名证书指纹 | `:app:verifyReleaseCertificate`（`app/build.gradle`） |
| README 版本行、图片归位与分组布局 | `python gradle/check_readme.py`（release-replace 发布前必跑；`gradle/test_check_readme.py` 覆盖规则） |

## 模块指南

| 模块 | 指南 |
|---|---|
| 漫画引擎与渲染 | [manga/CLAUDE.md](app/src/main/java/com/moe/starflow/manga/CLAUDE.md) |
| 漫画书架与阅读器 | [mangaimport/CLAUDE.md](app/src/main/java/com/moe/starflow/mangaimport/CLAUDE.md) |
| 小说导入、阅读与翻译 | [novel/CLAUDE.md](app/src/main/java/com/moe/starflow/novel/CLAUDE.md) |
| 翻译服务与截图 | [translate/CLAUDE.md](app/src/main/java/com/moe/starflow/translate/CLAUDE.md) |
| 书库身份与存储 | [library/CLAUDE.md](app/src/main/java/com/moe/starflow/library/CLAUDE.md) |
| 数据、缓存与数据库 | [data/CLAUDE.md](app/src/main/java/com/moe/starflow/data/CLAUDE.md) |
| 模型下载与管理 | [download/CLAUDE.md](app/src/main/java/com/moe/starflow/download/CLAUDE.md) |
| 图片超分 | [sr/CLAUDE.md](app/src/main/java/com/moe/starflow/sr/CLAUDE.md) |
