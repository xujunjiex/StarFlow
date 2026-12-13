# StarFlow 架构与构建指南

协作规范、验证策略与设备授权见 [AGENTS.md](AGENTS.md)；各模块细节见 [模块指南](AGENTS.md#模块指南)。

@AGENTS.md

## 环境与非标准构建步骤

Gradle 模块为 `:app`、`:sr`、`:llamacpp`（仅 `arm64-v8a`，版本约束以 `app/build.gradle` 为准）。首次克隆后必须按序准备被忽略的原生源码：

1. 在 `local.properties` 配置 `sdk.dir`（正斜杠）。
2. 运行 `pwsh sr/setup-ncnn.ps1` 准备 ncnn。
3. 运行 `pwsh llamacpp/setup-submodule.ps1` 准备固定提交的 llama.cpp 稀疏检出（**不要**先跑 `git submodule update`）。
4. 打包用 `.\gradlew.bat :app:assembleDebug`；签名与安全安装见 [guard/README.md](guard/README.md)。
5. 验证入口见 [verify-starflow](.agents/skills/verify-starflow/SKILL.md) 与 [gradle/README.md](gradle/README.md)。

`patches/0001-ggml-stq1_0-1.25bit.patch` 为升级上游时的备用补丁，不参与常规构建。

## 跨模块运行时不变量

- **锁与取消**：`OcrLock` 保护原生 OCR 与超分，原生实际退出前不得提前释放（协程取消 ≠ 原生停止）；`LocalTranslationCoordinator` 仅串行化本地 NLLB/llama.cpp 文本翻译，远端 API 不持锁。所有退出路径必须释放持有资源。
- **任务与书库归属**：章节后台任务由 `translate/batch/ChapterJobRunner` 统一调度，UI 解绑后继续，删除书籍前须等待任务退出；书库身份由位置、作品类型与 UUID 共同决定（禁止用数字 ID 或标题），迟到回调须核对 `LibrarySession`、代次与删除态。
- **执行模式与状态**：图片直传模式（`TranslationExecutionMode.IMAGE`）不取 `OcrLock`、不加载本地 OCR；文本链路显式传 `forImage = false`；`TranslationBusyRegistry` 覆盖完整异步请求。OCR 完成与译文可用必须使用显式状态，不得用 `translatedText == null` 推断。
- **位图所有权**：执行方仅释放自己解码且未交付的位图；缓存或 View 仍可能引用的位图运行期淘汰时只移引用、不主动 `recycle()`。
- **截图几何与对齐**：`ScreenshotGeometry` 必须包含真实旋转角（180° 翻转亦须作废旧帧）；每帧绑定不可变 `ScreenshotMapping`，越界或过期直接拒绝，禁止偏移补偿或回退全屏。框选与结果共用 `OverlayWindow.fullDisplayParams` 且物理像素 1:1 显示；`AlignedResultGuard` 绘制前校验几何与原点。坐标缓存复用须同时满足源像素与裁剪边界一致。

## 界面、主题与国际化陷阱

- **偏好文件隔离**：SR/Anime4K 写默认偏好文件，阅读器模式写 `manga_reader`，不得混传；既有 PascalCase 键名不可改动。
- **语言与文案**：`LanguageManager` 仅覆盖 locale，禁止复制整份 `Configuration`（会冻结方向/尺寸/密度）；Activity 与 Service 均须接入。文案双份维护于 `values/strings.xml` 与 `values-zh/strings.xml`（`MissingTranslation` 已配置为 release fatal lint），不保留陈旧 `values-en/`。
- **主题与弹窗**：全局主题由 `ThemeManager` 管理，但 `mangaimport/reader/` 面板按 `darkPanel` 独立隔离，勿替换为全局语义色。当前主题不兼容 `MaterialAlertDialogBuilder`，弹窗统一使用 `android.app.AlertDialog` 或 `BottomSheetDialogFragment`。
- **控件与浮层**：常驻浮层走 `TYPE_APPLICATION_OVERLAY`，后台任务不向其他应用上方显示阅读器 UI；`ArrayAdapter.clear()` 传副本并用 `getItem()` 读取过滤项；`SeekBar.setProgress(v, true)` 仅控制动画、不触发用户拖动分支。

## 日志、崩溃与发布约定

- Kotlin/Java 日志统一走 `LogCollector`（滚动保留 `starflow.log` 并保护最近原生崩溃块）；`StarFlowApplication` 最先初始化日志与 Java/Native 崩溃处理器。原生信号处理器仅做信号安全操作并恢复原处理器重发信号，不用 `_exit`。
- JNI 按名称反查的回调接口（如 `LlamaCppStreamCallback`）必须配 R8 keep 规则；本地推理在 decode 前校验上下文容量，避免触发原生 abort。
- 读取设备崩溃日志用只读 `adb logcat -d -b crash`，**禁止先执行 `logcat -c`**，并用时间、PID 和 `.so` BuildId 对照当前构建。
- Release body 须包含中文网盘下载行（无链接写“暂无”）；公告 Gist 须为单文件 JSON，`content` 使用标准转义的 HTML（不用 Markdown 星号）。
- 多任务并发写入必须使用独立工作目录（git worktree），同目录切分支不提供隔离。
