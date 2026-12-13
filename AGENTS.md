# 仓库协作规则

本文约定 StarFlow 的任务边界、源码与文档维护、验证及设备操作方式。

## 任务范围与交付

- 开工先核对当前改动和相关调用链，简述目标行为、预计影响范围及可复用实现；按任务复杂度控制说明长度。
- 一次完成一个可独立验收的改动。功能修复、结构重构和无关清理分别安排；扩大到其他职责或子系统时说明必要的因果关系，不顺手扩展任务。
- 新增或提取组件时明确状态、任务和资源的所有权：谁创建、谁更新、谁取消或释放。新增状态优先从已有事实派生；必须独立保存时明确同步入口和终结路径。
- 复用现有入口和共享实现。新增抽象应解决具体的职责或依赖问题；文件变短、文件数增加或代码行数减少本身不作为优化成果。
- 修复故障优先在现有状态与调用链中原位最小修正，先删冗余或失效分支再加新逻辑，不为单点问题引入新的进程级协调器或平行 Holder。
- 同一缺陷同时存在于两个以上对称实现（如双悬浮窗服务、多代 OCR 引擎、本地模型共享持有器）时，优先提取最小共用辅助单元，禁止复制粘贴同一补丁。
- 单次修复预计新增超过 150 行生产代码或改动超过 2,000 行的大文件结构时，先给出最小方案与拆解评估。
- 完成时说明实际行为与结构变化、验证结果及未验证部分；重命名、删除或迁移符号后同步核对相关指南。既有用户改动保留，不纳入无关整理。

## 项目与文档

- StarFlow 是 Android 翻译应用。仓库源码和测试是当前实现的事实来源；引用规则前先核对代码。
- 根目录 [CLAUDE.md](CLAUDE.md) 记录跨模块架构与构建约定。修改功能前，先阅读对应模块指南；指南中的技术约束适用于所有开发工具。
- 项目自有 Markdown 使用 UTF-8：一个描述清楚的一级标题、一段简短的用途或范围说明，以及清晰的标题层级（`##` 主章节，`###` 细节）。代码块标注语言；文档间导航使用相对链接；代码路径写成明确的仓库相对路径；列表和表格保持简洁。
- 文档内容应精简、现行且能对应到实现。删除过时规则和对话记录；解释不明显的不变式时，只保留必要的因果说明。避免本机路径、代理地址、设备标识、凭据和私有 keystore 信息。
- `README.md` 面向应用用户和贡献者；根目录 `AGENTS.md`、`CLAUDE.md` 提供共享开发规则；模块 `CLAUDE.md` 说明模块实现。`docs/` 中的本地记录不代表当前实现。
- 用户可见的产品说明写入 `README.md`。`docs/` 保存仅本地维护的设计笔记和计划，不提交到 Git。

## 本地文件与远端源码

- APK、设备截图、日志、临时测试样本和原始模型集合只保存在本地；不要提交 APK 或 QA 截图。
- 已适配模型的本地备份放在 `tools/models/app-adapted/`；待用户确认删除的文件集中在 `tools/待删除/`。这两个目录仅本地维护。
- 根目录 `models/` 保存下载的源权重，仅本地维护。只有应用运行时确实需要的文件才放入 `app/src/main/assets/`；这些资产不是个人模型备份。
- `tools/`、`.reference/` 和 `docs/` 仅本地维护。不要编辑第三方参考检出。
- `sr/`、`guard/` 和 `patches/` 是项目源码或维护中的构建支持文件，应纳入远端仓库。应用实际使用的教程插图保存在 `app/src/main/res/`，属于产品资源，不是 QA 截图。
- `llamacpp/src/main/cpp/llama.cpp/` 由上游维护。遵循其中的 `AGENTS.md` 和 `CONTRIBUTING.md`，不要把 StarFlow 规则写入上游文档。

## 构建、测试与设备

- 使用 Gradle Wrapper，复用项目已启用的 daemon 和增量缓存；日常不要加 `clean`、`--rerun-tasks` 或 `--no-daemon`。
- 不把单元测试或 lint 作为每次任务的固定步骤。文档、文案及局部样式修改优先静态核对；需要 APK 时只执行必要打包。用户要求不测试时，不追加测试或 lint。
- 行为修复需要验证时，优先使用项目级验证技能 [verify-starflow](.agents/skills/verify-starflow/SKILL.md)（`python .agents/skills/verify-starflow/scripts/control_starflow.py`）驱动真实用户路径并留存 `out/verify-starflow/evidence/` 证据；需要底层回归时再选 1–3 个精确测试类跑 `:app:testFocused -PtestClasses=完整类名`，不要按包通配扩展到几百项。可先用 `:app:verificationPlan` 检查选集。
- **新增/修改单元测试遵循 TDD 垂直切片规范**：
  - 先确认公共边界（seam）与可观察行为，按「一条失败测试 → 最小实现变绿 → 下一个切片」推进，禁止先一口气批量堆完所有测试再写实现（horizontal slicing）。
  - 断言期望值必须来自独立事实源（明确字面量、规范或真实例子），测试只通过公共接口观察结果与持久化副作用，重构内部实现时不应误红。
  - **禁止的反模式**：读取生产源码/XML 做字符串或正则匹配的守卫、重言式断言（抄生产公式算期望、测 data class/枚举默认常量）、反射访问私有方法/字段、断言内部调用顺序或次数、以及脱离真实依赖语义的自研 mock（mock drift）；依赖本机私有样本的测试不得静默 `assumeTrue` 混入默认套件。
- 完整测试套件（`:app:testAllUnit`）仅在用户明确要求时运行。整个模块/包的回归和完整 lint 仅在用户要求或明确需要排查相应问题时执行。已通过的检查不重复跑；出现旧断言误报时先判定其是否属于实现耦合，不进入“改脆弱断言 → 扩大回归”的循环。
- **不在用户手机上自行验证**：不得自行启动应用、点击、滑动、按键、截屏、录屏、卸载或清数据。
- **安装授权规则**：首次安装须由用户明确要求并通过 `python guard/install_safe.py <apk> --confirm` 校验；同一会话内首次安装校验通过后，后续代码改动在设备在线时可直接自动执行安全覆盖安装，仅在遇到设备断开、签名/数据校验失败或安装报错时停下询问。其他设备操作仍按当次明确授权执行，不沿用。
- 未获授权不运行连接设备的 Android 测试。
- 无线 ADB 安装仅在已获得当前会话安装授权或用户明确要求时执行：`adb devices` 为空但 `adb mdns services` 能发现设备时，先检查广播端口连通性；`adb connect` 失败则重启本机 ADB 服务后重试，确认状态为 `device` 再用安全安装脚本。
- 每次计划执行完成后，完成与改动相称的验证并自动创建本地 Git 提交，无需再次询问；仅提交本次任务的源码、测试和应纳入版本管理的文档，保留无关改动。用户明确要求不提交时除外。
- 提交与推送分别处理：只有用户明确要求时才推送，本地提交不代表获得推送授权。

## 模块指南

| 模块 | 指南 |
|---|---|
| 漫画引擎、渲染与处理流程 | [manga/CLAUDE.md](app/src/main/java/com/moe/starflow/manga/CLAUDE.md) |
| 漫画书架与阅读器 | [mangaimport/CLAUDE.md](app/src/main/java/com/moe/starflow/mangaimport/CLAUDE.md) |
| 小说导入、阅读与翻译 | [novel/CLAUDE.md](app/src/main/java/com/moe/starflow/novel/CLAUDE.md) |
| 翻译服务与截图流程 | [translate/CLAUDE.md](app/src/main/java/com/moe/starflow/translate/CLAUDE.md) |
| 书库身份、存储、扫描与迁移 | [library/CLAUDE.md](app/src/main/java/com/moe/starflow/library/CLAUDE.md) |
| 数据、缓存、历史与数据库 | [data/CLAUDE.md](app/src/main/java/com/moe/starflow/data/CLAUDE.md) |
| 模型下载与管理 | [download/CLAUDE.md](app/src/main/java/com/moe/starflow/download/CLAUDE.md) |
| 图片超分 | [sr/CLAUDE.md](app/src/main/java/com/moe/starflow/sr/CLAUDE.md) |
