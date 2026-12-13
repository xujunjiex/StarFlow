# 翻译服务模块

> 范围：`translate/` 的运行时约束；跨模块规则见根 `AGENTS.md`/`CLAUDE.md`，漫画/小说侧调用约定见各模块指南。

## 执行模式与图片直传

- 图片直传不取 `OcrLock`、不加载本地 OCR；文本链路必须显式传 `forImage = false`。
- 同宿主图片请求必须串行：`cancelTranslation()` 取消实例上全部在飞请求，并发 N 会互相误杀或永久挂起。
- 自定义 JSON 路径支持对象属性与数组下标，不得退化为按 `.` 切分只认 `JSONObject`。
- 每张图恰好两行 `ImageTranslate` 日志，`ok/fail/cancelled` 只生效一次；凭证、图片与响应预览永不入日志。
- `configMissing` 按宿主 + 原因 30s 节流，否则未配置时一章能刷满 300 行。
- 字段名是排障契约，改名要同步日志解析与本文件；不按像素或文字块打日志。
- OCR、章节或图片请求在飞时拒绝切模式；切换后重建并释放旧实例，`TranslationBusyRegistry` 覆盖完整异步请求。

## 简繁与后处理脚本

- 用词表不能塞进第一遍：`TWPhrases` 键是繁体，简体首遍只命中 `STPhrases`，必须首遍出繁体后再扫。
- `auto` 不转换；简繁判据只有 `ScriptVariant.kindOf`/`directionOf`。
- 只有当前偏好语向就是简繁才延迟建委托，其它语向仍预建，否则报错时机与 `null` 返回会变。
- 简繁是毫秒级，不得占 `LocalTranslationCoordinator` 互斥，否则超分时会误提示「等待其他翻译」。
- 脚本前后处理必须在 `Dispatchers.Default`；前处理只改喂给引擎的文本，缓存、历史、LRU 与上下文仍用原始 OCR 原文。
- 只处理最终译文（`onPartial` 不套）；脚本失败按原文返回，空结果也退回上一级。
- 超时保护拦得住纯 JS 死循环，拦不住单条指令内的 Java 耗时；锁用 `tryLock`。
- 不得改用 `Context.compileFunction`：它不把源码当函数体，`return s;` 直接报错。

## 截图与状态浮层

- 无障碍截图自 API 30；低版本必须弹窗引导切录屏，不静默回落、不改偏好。
- 每帧核对旋转角、尺寸、密度与投影内容尺寸；180° 翻转重建缓冲，失败不得返回旧帧。
- `Shooter` 收到新帧必须置 `imageAvailable = true`（含 `convert()` 返回 null 的失败路径），否则 `shot()` 永久超时、自动翻译卡死。
- 浮层参数是屏幕坐标，不是 `LayoutParams.y`；内缩量只能实测，不能用 `statusBars` 推算。
- `showImmediate` 替换顶部、`show` 追加；`showError` 默认常驻，`sticky` 要挺过 `dismiss()`。
- `canDraw()` 必须调用方判；无权限时静默失败，调用点要退回 Toast。退出宿主必须 `dismiss()`。

## 章节任务与通知

- 通知通道只有 `TranslationNotifyChannel.ensure` 一个入口；Android 8+ 向不存在通道发通知静默丢弃。
- 阅读器队列通知不算前台服务，只用自动/增量的用户通道；不进 registry，离开阅读器即停。
- `preparedChannel` 容量必须为 0；写 8 会抽干整章、暂停拦不住，内存还会涨到整章。
- 取消与收尾必须结算每页在途；漏一条就 `done ≠ total`，卡片永远挂着。
- 取消标志不得共用：章节路径若读手动/队列的取消标志，会把每页判成已取消且静默零产出。
- 在途表 key 用自增 `Task.id`，不是页号；并发数变更必须等本轮排空，重建工人会丢项并永久「进行中」。

## 上下文预算与模型回收

- 上下文裁剪只有 `utils/ContextBudget` 一个实现，`applyTo` 是唯一写入入口。
- 本地 LlamaCpp 刻意忽略设置预算，按模型 ctx 计算；历史拼在 user 段原文之前，前缀 KV 缓存只覆盖固定指令。
- `clearContext()` 在新会话与服务停止各清一次；不在退出阅读器时清，章节后台批次可能仍在用。
- 引擎侧必须显式清：`LlamaCppTranslation` 是进程级共享实例，服务重建后仍是同一对象。
- NLLB 切引擎或删模型要异步关闭 4 个 ONNX Session 与 `SentencePieceProcessor`，不能只丢引用。
- 原生互斥必须持到实际返回；协程停止等待不能提前放行。
