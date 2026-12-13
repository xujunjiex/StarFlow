# 漫画翻译模块

> 范围：`manga/` 的运行时约束；共享执行模式、`OcrLock` 与窗口约定见 [翻译模块](../translate/CLAUDE.md)。

## OCR、读序与原生取消

- `OcrLock` 只有在原生实际退出后才释放；协程取消不等于原生停止，心跳与超时不得抢占仍在执行的持有者。
- 图片直传在 `processMangaScreenshotCancellable` 开头分流：不初始化 OCR/检测、不取 `OcrLock`。
- 取消标志贯穿识别、渲染与落库；`TranslationCancelledException` 与 `CancellationException` 继续上抛，不当识别失败触发回退 OCR。
- `sortDetCandidates` 是 det 读序唯一权威；`boxes`/`scores` 平行数组重排必须同一 `perm`，`findContours` 保持栅格扫描。
- `TextRegionGroup.members` 是 Set 迭代序，不保证阅读顺序；读序取 `texts` 与 `memberIndices`。
- ML Kit `cornerPoints` 顺序与文档不符，方向必须走 `inferredVertical()` 的主轴判断，不能按固定 TL/TR/BR/BL 取。
- `alignTo32` 必须 `int(round(x/32)*32)`；写成截断会两轴各丢最多 31px 并改变比例，症状是竖排小字认不出、det 框暴涨。

## 擦除与渲染所有权

- 擦除与译文解耦：OCR 成功且译文非空时，无论擦除成功、拒绝还是模型失败都绘制译文，只回退默认 overlay 并记日志，不自动关开关。
- 模型与纯算法、快速与精细都是显式选择，禁止自动互换；`useOriginalText` 或总开关关闭时不建 Mask、不做边界分析、不推理 BubblePop。
- 首次翻译完成时一次算完擦除并落盘；日常查看/渲染不得再跑边界检测、模型或扩散填充，只有「重新翻译」才重算。
- 已提交擦除的气泡一律透明，不再按对比度叠半透明底色；背景先画、译文最后画，显示覆盖不计擦除成功。
- `renderOverlay` 从源位图生成独立结果；派生图与异步渲染在用期间保留源图，最后一个使用者退出后才回收。
- 缓存或 View 仍可能引用的位图淘汰时只移引用，不主动 `recycle()`。
- 源图分隔线只否决合并连边，不推断气泡、不授权擦除。

## 截图几何与结果对齐

- `ScreenshotMapping` 每帧不可变并含真实旋转角（含 180° 翻转）；旧请求、旧几何、越界裁剪直接作废，禁止偏移补偿或回退全屏。
- 截图结果按物理像素 1:1 显示；`AlignedResultGuard` 绘制前核对完整显示几何、窗口尺寸与原点，不匹配则取消任务并撤下浮层。
- 坐标缓存复用须同时满足裁剪边界一致与内容网格校验，否则降级重检，防止位移或单泡内容变化错位。

## 窗口与异步状态

- `addView()` 同步登记，但 `isAttachedToWindow` 要等下一次 Choreographer 才为 true；严禁单靠它判断原地换图或 `removeView`。
- 以显式状态（`isResultOverlayAdded`/`ballViewAdded`）配合 `isViewInWindow` 作准入与移除依据；流式与批次渲染用单调 `overlayRenderEpoch` 防迟到回填。
- 批次渲染异常必须与 API 失败捕获隔离，不能吞掉已成功的译文批次。
- 本地 LlamaCpp 在增量管线直接返回 `NotApplicable`（一次翻译全部 + 流式逐个显示），不要破坏该早退。

## 排版

- 绘制区恒等于成员 `region.rect` 并集，禁止按文本长度反推或加启发式。
- 自动字号不把 OCR 或手动字号当上限；扩框最多 `1.85×`，且避邻泡与画布边界。
- 断行、对齐与字号只由 `LayoutEngine` 决定，`VerticalTextRenderer` 只按坐标落笔。
