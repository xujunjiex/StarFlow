# 漫画翻译模块

> 范围：`manga/` 当前实现约束。仓库规则见根 `AGENTS.md`/`CLAUDE.md`；共享执行模式、`OcrLock`、窗口约定见 [翻译模块](../translate/CLAUDE.md)。源码与测试为准

## 结构与核心实现

### 原始 OCR 几何（运行期）

`types/OriginalTextGeometry.kt` 存源页四边形、全页成员 ID、每次 OCR 的帧身份。PP 完整/分批 REC 均从 DET 捕获：`PPOcrDebugDetResult.sourceMembers` 只含通过概率与 unclip 的检测成员；尺寸过滤、空识别、内容过滤成员仍保留；未过门槛的调试候选仅供展示。分批合并沿用原几何，增强擦除单读真实四边形。`TextBlockInfo → BubbleRegion → TranslatedBubble` 透传运行期引用，不写 Room/JSON。缺失/退化几何不授权增强擦除

启用擦除时输出 `MangaErase`：跳过原因、几何数、计划通过数、实际提交数、事务拒绝原因；不记原文/译文/路径；关闭擦除不新增分析或统计。验证擦除须透明背景查原字像素，普通背景覆盖块不算成功

**核心文件：** `MangaFloatingService`、`MangaOverlayWindowController`（service-scoped 结果浮层/复制模式：窗口登记、原地换图、`AlignedResultGuard`、`overlayRenderEpoch`、原文/译文切换与源图，`release()` 统一回收）、`MangaCapturePipeline`（service-scoped 截图编排：图片直传分流、缓存语向快照/`findCacheExt`/落库、增量批次宿主与结果渲染）、`DetectionBridge`、`ComicBubbleDetector`、`PPOcrV5Engine`/`PPOcrV6Engine`（共用 `PPOcrPipelineCore`）、`MangaOcrRecognizer`、`TextRegionMerger`、`OverlayRenderer`。**`manga/debug/`：** `MangaDebugOverlays`、`MangaDebugPanelController`（窗口骨架+折叠）、`MangaDebugSliders`（PP 滑块面板，无服务引用）、`MangaFloatingDebugController`（service-scoped 调试委托：PP/ML Kit/RT-DETR 视图、边界 session 与滑块提示条，服务 `onDestroy` 调 `release()`）

**滑块：** 控件构造只在 8 个私有 helper；入口只留「刻度+prefs key」，每参数一条 `SliderSpec`。v5 `merge_gap` 竖排、v6 横排内联，`large_box_ratio` 均横排。刻度统一 `LinearScale(lo, step, max)`（位置 k ↔ `lo+k*step`），保证默认落格点、映射单射；新参数登记 `SCALE_REGISTRY`。⚠️ `SeekBar.setProgress(k, true)` 第二参是 `animate` 不是 `fromUser`，UI 层勿模拟拖动。守卫 `MangaDebugSlidersTest`

### 引擎、合并与整页检测

**DetEngine：** `MLKIT(0)`、`RT_DETR_V2(3)`、`PP_OCR_V5(4)`/`PP_OCR_V6(5)`（默认）。**OcrEngine：** `MLKit(0)`、`MangaOcr(1)`、`PPOcrV5(4)`、`PPOcrV6(5)`（默认）

**选择层：** 共用 `Ocr_Engine_Group`。`OcrEngineManager` 首次升级漫画 legacy 键优先、游戏兜底，新装 `PP_OCR_V6`。`OcrEngineGroup` 四项 `MLKIT`/`PP_OCR_V6`/`PP_OCR_V5`/`RT_MANGA`：漫画取 `mangaDet`+`mangaOcr`；游戏/视频按 `gameEngine` 映射，`RT_MANGA` 固定纯 ML Kit；无 ML Kit 检测再交 MangaOCR 的混合路径。读取：漫画 `MangaFloatingService.loadConfig()`，游戏 `GameOcrEngine`/`FloatingBallService`；悬浮窗切换回写共享选择

- 目标语言：预制 Hy-MT2 仅 38 种（`LlamaCppLanguages.hyMt2SupportedCodes`），导入 GGUF（`hyProfile=false`）与 NLLB/API 全支持。判定用 `LlamaCppModelStore.isHyMt2ActiveFromPrefs`（读镜像 `LlamaCpp_Active_Is_Builtin`，切模型须同步写；判据是模型 `hyProfile`）
- `getLanguagesList`（TextApi=AI）：Hy-MT2 用 `hy_mt2_text_support_languages.xml`（38 种含 zh-TW），NLLB 用 `nllb_text_support_languages.xml`（68 种），不可复用；文本源语言 `type=1, ocrGroup=null` 全量 30 种

**引擎切换：** 单一声源。游戏 `engineCycle=[V5,V6,MLKIT]`，`engineLabel()` 统一值→标签，旧编号 2 迁移 ML Kit。漫画 `engineCombos` 五元组 `key`/`detEngine`/`ocrEngine`/`labelRes`/`needsDownloadCheck`，只经 `currentCombo()`/`comboLabel()`/`isComboAvailable()`/`applyCombo()`。新增引擎：枚举加值、两数组加项、`applyCombo`/`initEngineAsync` 加分支。⚠️ 默认值唯一真值在 `OcrEngineGroup`；`loadConfig()` 不读 `Manga_Det_Model`/`Manga_Rec_Model`（仅一次性迁移输入）。守卫 `OcrEngineGroupTest`

**合并：** RT-DETR 无前后合并；MLKit 后合并（行块→BubbleDetector）；PP-OCRv5/v6 在 `detectWithPPOcrV5/V6` 内部由 `TextRegionMerger` 后合并（增量同路径）。`textBlocksToBubbleRegions` 过滤单字符纯标点（OTHER/DASH/START/END_PUNCTUATION、MATH_SYMBOL、OTHER_SYMBOL）。`Manga_Text_Merge`（默认 true）关闭时每 region 独立成组，`TextRegionMergerTest.mergeDisabled` 覆盖

`SourceMergeBarrier` 仅否决几何连边：在原 OCR 框外走廊采样，≥3 条探针遇强分隔线才拒绝，被其他成员遮挡的探针不参与；连通分量拆分同样否决。它不推断气泡、不授权擦除、不增加推理。对象/缓存只活到本次合并，源图归请求持有

**尺寸过滤 `Manga_PP_Size_Filter`：** 默认关，小/大容差存十分位整数，默认小 35（3.5）/大 50（5.0）。`PpRegionSizeFilter` 取四边形短边对数算中位数与 MAD，尺度 `max(1.4826×MAD, ln(2)/3.5)`，上下容差各乘；<5 个有效框跳过。三个 DET 入口共用，裁剪/分批前应用；传本页快照，引擎参数默认 null。保留原始下标维持分数与读序，调试追加被过滤框及范围；不按批次重算，不用合并后大框补做

**条漫切片：** 常规页（`h/w < 2.2`，或缩放后宽度不低于 `min(w×0.75, 512)`）单次整页检测。超长条漫（如 `720×4666+`）时 v5/v6 全部 DET 入口经 `LongStripSlicer`：在分通道极差 `<= 16` 的连续纯色空白带零重叠切分并跳过纯色切片，无留白则低梯度对称重叠安全带；逐片跳过切片级大框过滤并立即回收临时位图；`LongStripBoxMerger` 映射回原页做跨缝纵向拼接、有向包含去重（防短残框反杀完整框）、丢弃框去重与身份保留，再统一全页大框过滤、排序、`PpRegionSizeFilter`（严禁按切片重算阈值）。调试用请求局部 `onDetection` 取同次候选，本帧持有，不缓存全局、不二次检测。边长滑块 64–2048 默认 1200，`max` 仅缩小超限原页。`LongStripSlicerTest`/`PpWholePageDetectionTest` 覆盖切片/拼接/去重与调试等价

### 识别后合并（`TextRegionMerger`）

- 成对检查原始字号、方向、距离与共同文字轴对齐：横排左/中/右，竖排顶/中；误差 ≤ `max(merge_char_gap2, 0.55×最小字号)`，行列间隙 < 最小字号×0.6。紧邻（间隙 ≤ `0.35×最小字号`）且主轴嵌套或强双向重叠（`containment >= 0.88`，或 `IoU >= 0.65` 且 `containment >= 0.78`）的手写行，在连贯与居中约束内放宽；`hasInterveningBox` 禁止跨过中间错位行连接。倾斜仍查角度与字号差
- 开 `BubblePop` 且有干净源图时，合并入口（`PPOcrPostProcessing`/`IncrementalBatchPipeline`/`DetectionBridge`）经 `resolveBubbleMaskForMerge` 复用 `BubblePopMaskDetector` 掩膜，传 `merge(..., bubbleMask=...)`；`bubbleAssisted` 平衡模式要求非同向阶梯错位（单瓣内居中短行 `overlap >= 0.80`，或偏移 `<= 0.90×字号` 且整段漂移不超限）。`BubbleMaskComponents` 填洞后每成员 9 点采样，≥`3/9` 票且严格领先次高才采信（不足/平票归 0），`isLineLobeSplit`/`isCollinearLobeSplit` 连续 ≥2 个独立切片命中缩颈：重叠只认双侧凹腰，非重叠间隙在中心探针落空时于投影交集走廊补扫，且受 `SourceMergeBarrier` 否决
- 连通分量按阅读顺序查相邻成员；整段共享一致约束，最大/最小字号比 ≤2。小注音可依附正文列，不参与起点/中心投票。无墨线分隔的连通气泡可含多段文本；气泡连通不等于跨线/跨边框拼接。源图分隔线只否决，不授权合并或擦除。关闭合并时逐成员输出
- `BubblePopMaskDetector` 默认 `OptLevel.ALL_OPT`+Arena+MemoryPattern+4 线程建 ORT（异常回退 `NO_OPT`）；所有 ONNX 引擎经 `OnnxUtils.createSessionOptions` 关闭 `session.intra_op.allow_spinning`、限单会话线程数，且接 `ModelLifecycleManager`（OCR/检测 `OcrLock.tryRunExclusive`，BubblePop `tryReleaseIfIdle` + 非阻塞 `sessionLock.tryLock()`）。开 `Manga_Bubble_Boundary_Debug` 时走 `runDetForDebug`+`detOnlyOcrResult`，`BubbleBoundaryDebugOverlay.render` 用零分配位运算混色

### 原文擦除与边界排版

- 设置：`Manga_Erase_Enabled`（默认 false）、`Manga_Erase_Mode`（1 快速/2 精细，默认 2）、`Manga_Bubble_Mask_Model`（false 纯算法/true BubblePop）。旧键迁移：`0`→关+精细；`1`/`2`→开+保留填充；未迁移时 `EraserFactory.isEraseEnabled` 兼容旧 `1`/`2`。正式擦除只由总开关与填充方式控制；`useOriginalText` 或总开关关时不建 Mask、不做边界分析、不加载/推理 BubblePop；OCR 合并的原图分隔检查与擦除无关
- **擦除与译文解耦、禁止静默回退：** 擦除只影响背景/原文像素，不决定译文是否绘制；OCR 成功且译文非空时，无论擦除成功/拒绝/模型或填充失败都绘制译文。模型/纯算法、快速/精细均显式选择，禁止自动互换；回退只回默认 overlay（`eraser = null`），写 `LogCollector` 并每页最多一次 Toast（`manga_bubble_model_unavailable`/`_failed`/`_empty`），不自动关开关。单气泡 `textCoverage < 0.30` 只拒绝该气泡
- **BubblePop：** `BubblePopMaskDetector`（`externalFilesDir/bubblepop/model.onnx`，`1×1024×768×1` FP16 letterbox + `Bitmap` 弱引用缓存）通道 0 阈值 `0.30`、通道 1 阈值 `0.50` 出边界（`BubbleMaskPage.boundary`），经 `BubblePopBoundaryAdapter.build(...)` 连通后按字号闭运算（半径 `0.75×fontSize` 夹 `8..28`）补凹陷并填实空洞，生成 `BoundaryPage`（`interior`、`protection`、`textCoverage >= 0.30`）进入 `ErasePagePlanner.planFromBoundary(...)`
- 首次翻译完成时一次算完落盘（`EraseSnapshotPlanner.compute`→`EraseSnapshotCodec.write`）：阅读器存 `<pageIndex>.erase`，悬浮窗/历史存 `filesDir/history/erase_<historyId>.bin`。Deflate+SHA-256，保存 `eraseMode`、`bubbleModel`、通过气泡 ROI、`interior`、当前档位掩膜（`textMask`）、`layoutCandidates`、`filledTextColors`
- **日常查看/渲染不再实时跑边界检测、模型推理或扩散填充，不受后续开关变更影响：** `OverlayRenderer` 经 `EraseRenderContext.precomputedPlan` 交 `EraseTargetMapping.commitPrecomputed` 按行流式写回（不按 ROI 膨胀整块 `IntArray`）；`EraseSnapshotCodec.read` 复用单 `Inflater` 与 16 KB 缓冲。仅“重新翻译”按当前配置重跑。`TranslationCacheManager.overlayRenderFingerprint` 只含排版样式，不因擦除开关作废缓存
- `ErasePagePlanner` 在干净源图上规划内部、描边保护与写入 Mask，用真实 OCR 成员及完整 DET 名册；空识别、低分、尺寸过滤成员仍用于边界字迹证明，已认证同泡孔洞不因 REC 过滤漏擦。仅同次调用的原生框对象绑定身份。冷缓存缺几何或半成品不授权增强擦除，已有译文仍经显示覆盖回退，不重新 OCR
- `boundary-v3.5-enclosed-text` 保持源分辨率分析与 600k ROI/6m 预算，硬拒绝不被评分抵消。`erase-v14-no-cross-wall-leak` 保护带只留真实高对比边框（`STRONG_EDGE`）：`strongBorder` 排除 `own` 内 `interior==0` 侧同色背景的切字像素，仅从 `own==0` 外框种子沿连续强边扩散；`rimWall` 取 `rimRadius=min(base, max(2, minSide/6))` 并提高孤立贴边碎点门槛；同色洪泛与漏角墨迹吸纳覆盖 `dilateBox(own, 2)`，`inkAllowed` 放宽至 `2..3px`，吸纳落于 `own` 内的贴边笔画与 1px 抗锯齿，仍守黑框与泡外零涂改。布局候选用原始 `interior`/`protection`；低等级父组候选不授权生产；`allowUnframed` 默认关
- **Quick/Fine：** `MODE_SOLID` 将安全内区 `solidMask`（避开同页显式未译段）平涂气泡主色；`MODE_MASK` 将字号自适应外扩（`0.28×fontSize`，夹 `6..18px`）的 `fineMask`（含孔洞、越界连通墨迹、泡内 `5×fontSize` 内遗漏粗体字词）无条件清空；`safeBackground` 剔除 `isInk` 后多源 BFS，再做 Gauss-Seidel 调和与 1px 羽化。`writeMask` 按档位返回；`GlyphMasker.extrema` 用于渐变泡局部墨迹。旧 `BubbleEraser` 仅兼容类型，正式路径不调用旧形状回退
- **擦除与 Overlay 二选一：** 成功提交的气泡一律 `ERASED_NO_BG` 透明，不再按对比度触发 `ERASED_NEEDS_BG` 叠半透明 `bgColor`；仅 `NOT_ERASED` 由 `TranslationCover` 取原成员框与旋转后 `plannedRects` 组成同向 WINDING Path，按 `Manga_BG_Color` 完整 ARGB 一次填充。背景全先画、译文全最后画。显示覆盖不计擦除成功；`MangaErase.covered` 与 `committed` 分计
- 自动排版对单个、不倾斜、未合并的认证内选取最多 8 个安全内接矩形，复用 `LayoutEngine`；按原段落框测基准字号，仅 ≥85% 且 ≥8px 的候选参与。候选不侵入其他源组，冲突回退完整原段落框，禁止事后取交集挤窄。布局碰撞/对比度只影响排版与背景，不否决已验证字迹擦除。`TranslationCover` 只取原文显示覆盖范围；极端手动大字或 OCR 重叠仍提交并报 `coverCollisions`。分配数据仅本次渲染持有。`ConnectedBubbleReaderTest` 查 density=1/3.25 与 1x/2x
- `EraseTargetMapping` 按实际目标尺寸映射像素中心，供 1x/2x、SR、导出、Webtoon 共用；导出不预缩放 `TranslatedBubble`。目标补丁 >6m 像素拒绝。`ErasePlanCache` 有界不持 Bitmap，键含 OCR 帧/组/成员/策略。`ReaderEraseSession` 按区域载荷与源像素 SHA256 绑定几何，`ReaderEraseGeometryStore` 单存完整名册与同代次组关系，重开后仍可擦除，不改 Room/JSON；epoch 拒绝迟到提交，无私有几何的旧缓存显示译文但不授权增强擦除

- 擦除回归：`ErasePagePlannerTest`、`GlyphMaskerTest`、`EnhancedEraseRenderTest`、`ReaderEraseSessionTest`

### 气泡边界调试（M1）

- `Manga_Bubble_Boundary_Debug` 默认关，须并开当前 PP-OCRv5/v6 调试。截图与导入阅读器共用分析，正式擦除独立由档位控制
- `BubbleBoundaryAnalyzer` 只读源截图 ROI，用 `TextRegionGroup.members` 四边形；`BubbleBoundaryGeometry` 记源页整数 ROI 与局部 Mask，比例恒 1:1，不用排版扩框、不二次旋转。内部与保护带独立；低置信只回原因与指标，不返回可用 Mask。泄漏、缺边缘支撑、多候选、成员覆盖不足、复杂底、超限硬拒绝；阈值集中 `BoundaryPolicy`
- 单 ROI 上限 60 万、单页 600 万像素。读像素前统一规划：8 倍字号外扩为上界，先取单块预算内最大整数外扩；整页超限则统一压低各组 ROI；最小外扩 16，仍超限按原组顺序硬拒绝，页预算耗尽后全拒绝，不跳块、不扩 ROI 重试
- `boundary-v3.5` 优先现代黑白闭合区：局部栅格化原始成员，按文字周围背景选种并排除字腔；候选先比文字核心背景支持，核心无有效背景才用外围种子。核心按短边 1/8 内缩；覆盖 <95% 时允许独立字迹证明（成员中心在内部、有已围合真实强字迹、外部非底色与描边前景连通且在保护半径内），孤立外字拒绝。覆盖记实际值，不把空白四角改算字迹或裁 Mask。只派生分析栅格，不改 OCR 坐标/`unclip`/合并输入/内部 Mask；保留白色通道，1px 断口只在文字支持外修补。触源页一/两侧的裁边气泡可按真实轮廓判定，触三侧及以上拒绝；人工 ROI 边缘判泄漏
- 区分整组安全 `results` 与调试候选 `regions()`：跨气泡/夹拟声词/成员越界时整组仍拒绝，但可显示逐成员闭合区；候选不代表擦除许可，生产只用通过整组验证的父结果。填洞须 OCR 支持，或文字附近、大小符合字号的稀疏漏字形；不支持插图/网点/渐变。紧致度过低或区域相对文字过大拒绝。无 OCR 成员的气泡仍勿由本入口发现
- 回归仅 `BubbleBoundaryAnalyzerTest`、`BubbleBoundaryGeometryTest`、`BubbleBoundaryDebugIntegrationTest`

### 竖排符号与 PP 识别内存

- `VerticalGlyphRules` 只决定竖排显示字形、旋转与位置，`VerticalTextRenderer` 在字符格内绘制；原文/译文共用，横排保持原字符，已有竖排字符不重复旋转，不改 OCR 输出/持久化文本。竖排符号优先当前字体竖排字形，缺字试 Android 默认字体竖排字形，无竖排形式才旋转原字符；字符格步距、气泡坐标与持久化文本不变
- OCR 返回检测几何而非真实字号。PP-OCRv5/v6 按单行框估算原文字号并随合并传递；RT-DETR+MangaOCR 不调 ML Kit 补框。自动模式由 `LayoutEngine` 按最终区域、显示文本与用户间距找能容纳全文的最大字号，不把 OCR/手动字号作上限，合并区最小成员字号不限制整段。自动全路径统一叠 `MangaFontSize.KEY_SCALE`（`0.7×..2.0×`），手动模式支持全泡固定字号；放大超原框时按原宽高比四周均衡外扩（最多 `1.85×`，避邻泡与画布边界，二分取刚好容纳目标字号的最小框），已擦除泡另用采样底色+`BlurMaskFilter` 柔边托底，未擦除泡同步扩 Overlay 背景框。`mergeOverlap` 开或显示原文时不扩框
- PPv5/v6 共用 `PpRecRecognizer`/`PpRecBatching`：按补齐宽度分组、按配置批量识别、结果按原索引恢复。内存保护勿增加自定预算、行尺寸阈值或主动拒绝门槛，只有真实分配失败才缩当前批量重试。整页尺寸过滤是独立识别设置，裁剪前执行，不参与内存保护/重试
- ORT 1.19 `getFloatBuffer()` 复制完整张量。识别用预分配输出让 ORT 直写可复用 direct 缓冲，`PpRecCtcDecoder` 按偏移读，不复制整个输出或逐张预测数组。每 session/宽度首次单行探测输出形状，释放探测后再分配；缓存不持已释放 session
- Java `OutOfMemoryError` 与 ORT 实际分配失败转 `OcrMemoryException`，记阶段、输入/输出形状、分配字节、堆状态与原始异常；重试成功也留失败日志。单行仍失败则结束本次翻译，不让异常逃出任务；增量管线重抛，勿返回 `NotApplicable` 后回退重跑。先结束并行 OCR 再回收裁剪图；`runOCR` 也在识别 `finally` 回收自有裁剪图

### 增量渲染（分批 OCR+翻译）

>6 个气泡自动分批，首批译完立即渲染。触发 `Incremental_Render` 开 + 气泡数 >6。支持 RT-DETR-V2/MangaOcr、PP-OCRv5/v6 独立，其余 `NotApplicable`。流程：检测 → 分批（2/5+3/5）→ OCR 第一批 → 翻译第一批+OCR 第二批并行 → 渲染第一批 → 翻译第二批 → 最终渲染

- ⚠️ `IncrementalBatchPipeline.run` 对 `LlamaCppTranslation` 直接返回 `BatchOutcome.NotApplicable`：本地引擎不分批，走「一次翻译全部+流式逐个显示」，避免多次 prefill；不要破坏该早退（`IncrementalBatchPipelineTest`）
- 批次渲染异常须与 API 失败捕获隔离：`host.onBatchResult` 抛异常勿吞掉已成功的译文批次（见 `overlayRenderEpoch`）

### PP 参数、方向与倾斜

**PP 参数：** v5/v6 分用 `ppocr_`/`ppocrv6_` 镜像键，每次 OCR 前读：`ppocr_det_box_thresh` 0.3（0.01–0.5）/`ppocrv6_det_box_thresh` 0.45（0–1）、`*_det_unclip_ratio` 1.6（1.0–3.0）、`ppocr_text_score_thresh`/`ppocrv6_text_score` 0.45（0.1–0.9，格点 35）、`*_large_box_enabled` false、`*_large_box_ratio` 0.6（0.3–0.8）。`DET_THRESH`=0.1f，`DET_MAX_CANDIDATES`=500。⚠️ 默认值须落 `SCALE_REGISTRY` 格点，否则 `MangaDebugSlidersTest` 失败

**32 对齐：** `PPOcrDetGeometry.alignTo32`（v5/v6 共用）须 `int(round(x/32)*32)`。写成 `(x/32)*32`（截断）会两轴各丢最多 31px 且比例改变（94x258→64x256、148x253→128x224），症状竖排小字认不出、det 框暴涨；判别：框选放大即恢复。守卫 `PPOcrDetAlignTo32Test`（每轴偏差 ≤16px 且恒为 32 倍数）。与 `limit_side_len` 无关（`maxSide ≤ sideLen` 不缩放）

**倾斜：** ±3° 正交，合并限角差 ≤15°、字号比 ≤0.25；方向/字号取真实边长，渲染 `canvas.rotate`

**方向入口 `TextBlockInfo.inferredVertical()`：** 显式 `isVertical` → cornerPoints 顺序无关主轴（较长对边对，`|y|>|x|`）→ AABB 宽高比兜底。⚠️ ML Kit cornerPoints 顺序与文档不符，固定 TL/TR/BR/BL 会把竖排长边当宽误判，须顺序无关。所有 ML Kit 路径统一走它：`BubbleDetector.detectBubbles`、`DetectionBridge.ocrToBubbleRegions`、`MangaSpatialGrouping.textBlocksToBubbleRegions`、`MangaFloatingService` inline

**竖排方向 `Manga_Text_Direction`：** `0`=RL（默认）/`1`=LR；`MangaModeConfig.textDirection` 读 prefs，`verticalTextDirection` 统一判断。⚠️ 只适配 PP-OCRv5/v6（det 候选序+合并拼接序）；ML Kit、RT-DETR+manga-ocr 固定右→左（后者仅日文）。`BubbleDetector.doDetect` 的方向参数只决定组标签/渲染方向，组内读序固定右→左；`sortByMangaReadingOrder` 不接受方向。已在 `watchedKeys` 实时生效

- ⚠️ RT-DETR 横竖只读 `Manga_RT_Text_Direction`（`RtTextDirection.kt`）：`0`=竖排默认/`1`=横排，`fromPref` 未知回退竖排。禁用 `BubbleOrientation.textVerticalFromBubbleAabb`（`h>w` 对 2~4 列竖排必猜反，已删除）。链路 `RtTextDirection.KEY`（`watchedKeys`）→ `MangaModeConfig.rtTextDirection`/`BatchPipelineConfig.rtTextDirection`+`renderTextDirection`（RT 用本设置，PP/ML Kit 用 `textDirection`）→ `DetectionBridge.detectWithRTDetrV2`/`recognizeCroppedBubbles(+Streaming)`（`rtDirection`）→ `TextBlockInfo.isVertical` → `BubbleRegion.direction`。分批 `BatchOcrOps.recognizeCroppedBubbles(...)` 与普通 `DetectionBridge.runOCR(...)` 同改；阅读器 `translatePlain` 两分支都传。渲染覆盖点传 `renderTextDirection`/`RtTextDirection.resolve(runDet,…)`。守卫 `RtTextDirectionTest`+`IncrementalBatchPipelineTest` 三例
- PP 三层：det 候选序 `PPOcrDetGeometry.sortDetCandidates`（`runDet` 末尾；竖排按设置，横排恒上→下/行内左→右）；合并 `TextRegionMerger.splitTextRegion`+`merge().sortedNodes`（竖排 `centroidX` RL 降序/LR 升序）；行裁剪 `MangaSpatialGrouping.sortByReadingOrder(items, getRect, dir)`（←`detectAndCropPPOcrV5/V6Lines`，直接进 `groupByProximity`）。⚠️ 横排恒左→右。ML Kit 方向适配已删且不要加回（block 内读序归 SDK）
- ⚠️ 排序权威只有 `sortDetCandidates`；`findContours` 保持栅格扫描（`PPOcrDetGeometrySortTest.findContours_scanDirectionIsFlowIndependent`）。`boxes`/`scores` 平行数组，重排须同一 `perm` 同步，长度不一致只排 boxes 并记 W。`verticalScanFlowIsLr` 为 object 级 `@Volatile`，两引擎 `refreshParams()` 刷新；所有 det 入口在 `runDet` 前调用
- ⚠️ 渲染实时覆盖：`OverlayRenderer.renderOverlay(verticalDirection)` 把竖排统一为当前配置，横排保持 HORIZONTAL；历史/缓存 direction 为旧值仍按当前显示。所有入口传方向（悬浮窗 3 处+`TranslationCacheManager.renderOverlay` 2 处）。渲染组内顺序（`TranslatedBubble.direction`）与 OCR 拼接顺序（`TextRegionGroup.texts`）是两件事。`TextRegionGroup.members`（`nodes.map{}`）是 Set 迭代序，不保证阅读顺序；用 `texts` 与 `memberIndices`
- ⚠️ `sortDetCandidates` 用「高 > 宽 + 2」纯形状判据，与帧朝向无关；竖/横屏同内容平移副本列序相同（`PPOcrDetGeometryRotationInvarianceTest` 5 例）。横屏问题先查帧与前处理
- ⚠️ 三套判据：`sortDetCandidates`/`sortByReadingOrder` 用 `h > w + 2`（绝对像素，缩放会漂）；`TextRegionMerger` 用 `aspectRatio >= ASPECT_RATIO_TOL`；`BubbleOrientation` 用长短边比 ≥1.5、退化 AABB。守卫 `PPOcrDetGeometrySortTest`(12)、`MangaReadingOrderFlowTest`(9)、`MangaTextDirectionMappingTest`(5)、`IncrementalBatchPipelineTest`「检测阶段收到竖排方向 V5/V6」、`PPOcrDetGeometryRotationInvarianceTest`(5)

### 排版内核（`LayoutEngine`）

`OverlayRenderer` 渲染前调一次 `LayoutEngine.plan` 算行/列位置、字号、字距、基线；`VerticalTextRenderer.draw` 只按坐标落笔。旧 `verticalLayout()`/`computeHorizontalFillLayout`/`HorizontalFillLayout`/`HORIZONTAL_FIT_RATIO`/`drawHorizontalText`/`drawVerticalTextRL·LR` 已删

- 预算：字距/行距参与二分，间距大则字号小，不溢出/不截断；横排总宽取每行「字形宽+字距」最大值，勿跨行相加
- 断行：`wrapHorizontal` 拉丁按词断、CJK 逐字；行高/基线只对拉丁用 `FontMetrics`，CJK 用字号当行高（否则缩水约 12%）；`TextMeasurer.ascent/descent` 保持旧口径
- 间距：`MangaTextSpacing` 字/行/列默认 20%，步距 `字号×(1+比例)`，不叠 1.1/1.2；横排字距为 advance 间 `字号×比例`；旧 0% 只迁移一次，之后 0% 须保留
- 下限：`MIN_FONT_SIZE=1f`，宁可字小不可丢字；极小泡放弃用户间距再排一次
- 避头尾：`CjkLineBreak` 按 UAX #14 `CL/CP/OP`，闭标点不落行首、开括号不落行尾；横排 `wrapByChar`、竖排 `wrapVertical`；只按完整码点/整串省略号前移，单单元占满可例外，不拆代理对。回归 `LayoutEngineTest.horizontalCjk_*`/`verticalCjk_*`/`cjkBreakGuard_*`
- 拉丁末行：`wrapByWord` 末行仅一词且上行≥2 词时搬一整词，装不下回滚，不拆音节（守 `latinLastLine_movesOneWordToAvoidOrphan`）
- 长译扩框：自动/单泡/`mergeOverlap` 关/非原文，且译文非空白>原文×1.15 或自然宽>「框宽×行数」×1.05，经 `OverlayAntiOverlapSolver` 在 1.10× 内扩框；短译原样，合并块=成员并集。回归 `OverlayRendererTest.autoExpand_*`
- OBB：`OverlayAntiOverlapSolver.solve`（4 顶点旋转矩形+2D SAT）覆盖普通/擦除、自动长译、放大、固定大字号、倾斜；障碍取 `plannedRects`。Stage1 <35% 交集 MTV 弹开（≤短边 25%、≤1.2×基准字号），≥35% 记残余对；Stage2 四边同步生长、封顶 `<= targetFontSize`；`Manga_Overlap_Displace`（`KEY_OVERLAP_DISPLACE`，默认 false）开 Stage3 ≤0.8× 微移；halo 外溢时 `canvas.clipOutPath` 裁邻泡。守 `OverlayAntiOverlapSolverTest`、`OverlayRendererTest`
- 对齐：`manga_horizontal_align`（0/1/2=左/中/右）是段落内行对齐：块先按最宽行居中，再摆块内行；单行三种一致，`calculateCompactRect` 白块恒以泡心对称；竖排不吃。守 `LayoutEngineTest.horizontalAlign_shortText_staysCentered`/`horizontalAlign_multiLine_linesAlignInsideCenteredBlock`/`verticalDirection_ignoresHorizontalAlign`、`OverlayRendererTest.nonAuto_align_noLongerMovesWhiteBlock`
- ink/半格：ink 只用于标点（`CHARS_UPRIGHT_CENTER`），不接正文/块原点。横排 `。，、` 占 0.5em，行宽/对齐/字号按压缩宽，断行仍按自然宽，`！？：；` 不压缩（守 `HorizontalTypographyTest`、`LayoutEngineTest.horizontalPunctuation_*`）
- 竖排：`VerticalTypography.units` 连续数字 4 位分组，≥2 位为 TCY（1 格、≤1.1 字宽）；切列只落 unit 边界。竖排 `、。，．｡､` 0.5em，标点按整格基线；`！？：；` 用 `getTextBounds` 墨迹居中（`VerticalTextRenderer.inkCenteredOrigin`）。守 `VerticalTypographyTest`、`LayoutEngineTest.verticalTcy_*`、`verticalInkCenteredOrigin_*`、`tcy_drawsDigitRunAsSingleHorizontalCall`
- 白块/重叠：白块 240/255；合组须原组框与 `neededRect` 并相交（union-find，`◇`/`──`），增强擦除另需认证内部相交；字号差只对非自动模式（`sameFontOk`）。合并框=原组并集，`Manga_Overlap_Merge` 默认关；⚠️ 绘制区恒=成员 `region.rect` 并集，勿按文本长度反推（`balancedVerticalSize`）或加启发式（守 `OverlayRendererTest`）

### 截图几何与结果对齐

`DisplaySize.geometry()` 提供默认显示屏宽高、真实旋转角度和密度；Android 11+ 勿用 Activity 兼容窗口或历史框选窗口尺寸。`DisplayGeometryMonitor` 检测完整几何变化，含宽高不变的 180° 翻转。

每帧携带不可变 `ScreenshotMapping` 和请求编号；旧请求、旧几何、越界裁剪直接作废。普通结果、缓存回显、原文/译文切换、复制气泡均以此定位，勿读翻译结束时的 `cropRect`。裁剪图与结果窗口用相同整数边界，复制只平移该帧坐标。

截图结果按物理像素 1:1 显示。`AlignedResultGuard` 绘制前核对完整显示几何、实际窗口尺寸和原点，不匹配则取消任务并撤下浮层。Layer 1 坐标缓存复用除要求裁剪边界一致外，经 `canReuseCoordinates` 对内容区做抗 JPEG(90) 误差的网格+4×4 局部块校验（全屏跳过状态栏/手势条），防位移/单泡内容变化错位；未通过时降级 Layer 2 重检并仍可命中文本译文缓存。结果切换的后台渲染持独立原图副本，关闭/转屏后勿回填。测试：`ScreenshotGeometryTest`、`AlignedResultGuardTest`、`ShooterGeometryTest`。

### 图片直传模式（悬浮窗）

`TranslationExecutionMode.isImage` 为真时，`MangaFloatingService` 在 `processMangaScreenshotCancellable` 开头、调试/缓存/检测前分流到 `processMangaImageScreenshot`：不初始化 OCR/检测、不拿 `OcrLock`，整张截图交 `ImageTranslatorFactory` 的当前图片接口

- 返回 `ImageTextBlock` 时映射 `TranslatedBubble`（矩形、竖排方向、估算字号），复用 `renderAndShowMergedOverlay` 上屏并存缓存；只返回文本时用 `TranslationResultView.showTextResult`，不伪造气泡

## 漫画翻译（自动翻页）

**状态机在 `manga/state/MangaAutoTranslateEngine.kt`，不在 `MangaFloatingService`：**

```text
IDLE（等变化）──sim<0.95──→ MOTION（等稳定）──连续2次sim≥0.95──→ STABLE（翻译）→ IDLE
```

- IDLE：`500ms` 兜底+事件唤醒（录屏 `Shooter` 帧回调、无障碍 `AccessibilityEventHandler` 触发 `onFrameActivity()`）；比 `currentHash vs lastTranslatedHash`，`frameSeq` 未变零拷贝跳过
- MOTION：录屏 `200ms`/无障碍 `350ms` 快检，自动检测不睡 `150ms` 也不闪关进度条；连续 2 次一致即稳定
- STABLE 重截：框选且悬浮球与状态条均不压裁剪区时复用当前帧；否则录屏藏浮层走 `captureFreshFrame` 等下一 VSYNC，无障碍按 `lastSuccessElapsedMs` 补剩余 350ms 冷却；256-bit 扩展哈希延后到确认翻译后
- 失败恢复：无障碍失败/限流经 `ScreenshotManager.failuresFor(MANGA)` 重置 `isProcessing` 并退避。`isManualTranslating` 时跳过 pHash 门控
- `translatedRegions` 已搬 `RegionCacheManager.kt`；⚠️ 判重不是 IoU（`REGION_IOU_THRESHOLD` 零引用），走 `findFuzzyMatch`，TTL 5 分钟

## 低分辨率页面的译文清晰度

根因：`OverlayRenderer` 的 `original.copy(ARGB_8888, true)` 使输出位图=原图，白块与译文按源分辨率栅格化；`ZoomableImageView` 用 `imageMatrix` 缩放整张位图，低分辨率页拉到屏幕宽时文字是被插值放大的像素。超分救不了：它在 OCR 之前跑

修法：`renderOverlay(..., renderScale: Float = 1f)` 输出 `w*s × h*s`，开头 `canvas.scale(s, s)`，坐标沿用原坐标系，底图 `drawBitmap(original, null, RectF(0,0,w*s,h*s), filter)`。`renderScale` 夹 `[1f, 2f]`（×2 为 4 倍像素，防 OOM）。倍率唯一来源 `readerRenderScale`：

```text
上屏倍率 = max(显示倍率, 超分底图倍率)       显示倍率 = 显示宽 / 页图宽
```

- ⚠️ 勿只按显示宽度：页图比屏幕宽时显示倍率夹 1，`outW = 坐标空间宽 × renderScale` 小于超分底图宽，`OverlayRenderer` 走「重采样铺满」压回源尺寸；勿写死 2f（×2 即 4 倍像素）。抬到 `baseScale` 后 `outW == 底图宽`，命中 `fillBase=false` 的 1:1 零重采样
- ⚠️ 调用点分类：阅读器上屏（`ReaderTranslationController`）传实际显示比例；导出 `renderForExport`/`MangaViewerActivity`/`HistoryFragment` 一律 1f（`BitmapLruCache` 按 `entryId` 缓存，放大白占内存）
- 回归 `OverlayRendererTest`、`LayoutEngineTest`（排版不变）、`OverlayRendererBaseScaleTest`（`srBase_mustRaiseTheRenderScale_otherwiseTheBaseIsResampledAway`）
- ⚠️ Robolectric Canvas 不兑现 `canvas.scale()` 与 `drawBitmap` 目标矩形，“文字变清晰”只能真机验证；“排版不变”由构造保证

## 原生 OCR 取消与占用

ONNX 推理统一走 `OcrExecution.run`，取消信号随协程上下文传入 PP-OCR、RT-DETR、MangaOCR；同步解码循环也查取消。`NativeOperation` 发终止信号后等原生返回，返回前不关输入/输出/运行选项。ML Kit 每次请求持独立输入与识别器，SDK 完成后回收；取消调用方勿提前回收 SDK 正在读的图片

`OcrLock.acquire` 须传实际执行任务及来源；心跳由持有者生命周期管理；取消中的原生任务勿被超时自愈抢占，真正完成后自动清残留。自动阅读器 OCR 完成即释放，文本推理用本地翻译协调器。通用锁语义见 [翻译模块](../translate/CLAUDE.md)

## 异步取消与位图所有权

- `TranslateUtils` 等异步回调时取消路径可能不再收到引擎回调，须由既有取消检查结束等待；看门狗与回调竞争同一 continuation 用原子单次取出
- `TranslationCancelledException` 与协程 `CancellationException` 继续上抛，不当作识别失败触发回退 OCR；取消标志贯穿渲染与保存，过期结果不写库/不上屏
- `OverlayRenderer.renderOverlay` 从源位图生成独立结果。派生位图与异步渲染在用期间保留源图；切换渲染前取消旧任务，源图在最后一个使用者退出后回收
- 复制模式与缓存结果仍用当前帧不可变映射。独立 WindowManager 窗口的触摸反馈由自身处理，不依赖 Activity 焦点
- **WindowManager 窗口登记（硬约束）**：`addView()` 会**同步**登记到 `WindowManagerGlobal.mViews`（二次 `addView` 抛 `IllegalStateException: has already been added`），但 `isAttachedToWindow` 要等下一次 Choreographer 遍历才变 `true`。严禁单靠 `isAttachedToWindow` 判断原地换图或 `removeView`（快速连续渲染会在首帧 attach 前污染状态）：须以显式状态（`isResultOverlayAdded`/`ballViewAdded`）配合 `isViewInWindow(view)`（`isAttachedToWindow || isViewAdded(view)`，`isViewAdded` 先判 `layoutParams is WindowManager.LayoutParams`）作准入/移除依据；原地换图在 `showCopyButton=true` 时须补出复制按钮；流式局部与批次渲染用单调 `overlayRenderEpoch` 防迟到回填，`IncrementalBatchPipeline.host.onBatchResult` 须与 API 失败捕获隔离，避免渲染异常吞掉成功批次。回归 `MangaFloatingOverlayLifecycleTest`
