# 漫画翻译模块

> 范围：本文记录 `manga/` 的当前实现约束。跨模块规则见仓库根目录 `AGENTS.md` 和 `CLAUDE.md`。源码与测试为准；实现变化后同步更新本文。

## 结构与核心实现

### 原始 OCR 几何（运行期）

`types/OriginalTextGeometry.kt` 保存独立的源页四边形、全页成员 ID 和每次 OCR 的唯一帧身份。PP 完整与分批 REC 路线都从 DET 输出捕获：`DebugDetResult.sourceMembers` 只包含通过概率与 unclip 检查的检测成员，后续尺寸过滤、空识别和内容过滤成员仍保留；未达到检测门槛的调试候选只供展示，不能加入待翻译成员名册。分批合并继续使用原有几何，增强擦除单独读取真实四边形。`TextBlockInfo → BubbleRegion → TranslatedBubble` 透传运行期引用，不写入 Room/JSON；两个调试入口也复用该名册与成员 ID。缺失或退化几何不能授权增强擦除。

正式渲染在启用擦除时输出 `MangaErase` 统计：跳过原因、几何数、计划通过数、实际提交数和事务拒绝原因。不记录原文、译文或文件路径；关闭擦除时不新增分析或该统计。验证擦除必须使用透明背景检查原字像素，不能把普通背景覆盖块当成成功。

**核心文件：** `MangaFloatingService.kt`（主服务）、`DetectionBridge.kt`（检测桥接，engine/）、`ComicBubbleDetector.kt`（RT-DETR-V2 检测，engine/）、`PPOcrV5Engine.kt`（PP-OCRv5 det+rec，engine/）、`MangaOcrRecognizer.kt`（manga-ocr 识别，engine/）、`TextRegionMerger.kt`（识别后合并，merge/）、`OverlayRenderer.kt`（渲染，render/）
**工具类：** `engine/GeometryUtils.kt`（凸包、点在多边形等几何算法）、`engine/OnnxUtils.kt`（ONNX 张量提取、资源拷贝）
**调试渲染子包 `manga/debug/`：** `MangaDebugOverlays.kt`（object：4 个 render*DebugOverlay 纯渲染函数 + applyCropDimming/createInfoPanelView/createToggleButton/MaxHeightScrollView 辅助）、`MangaDebugPanelController.kt`（全屏 debug overlay 窗口骨架 + 折叠状态机，4 个引擎共用的窗口管理）、`MangaDebugSliders.kt`（object：PP-OCRv5/v6 参数滑块面板构建器，注入 `CustomPreference` + `context`，无服务引用）。
**滑块面板的控件构造全部收在 8 个私有 helper 里**（`panelContainer`/`sliderRow`/`sectionTitle`/`addSlider`(竖排 标签在上)/`addInlineSlider`(横排 标签在左)/`addSwitch`/`addLimitTypeToggle`/`addResetButton`）——两个公开入口只保留「刻度 + prefs key」，每个参数一条 `SliderSpec`。改滑块样式/尺寸只动 helper，不要在入口里重写控件。⚠️ 两个面板的**布局形态不同**：v5 的 `merge_gap` 是竖排、v6 的是横排内联；`large_box_ratio` 两边都是横排。
⚠️ **滑块刻度一律用 `LinearScale(lo, step, max)`（位置 k ↔ 取值 `lo + k*step`），不要再写一对互逆函数。** 散写的公式出过一串问题：`min_height` 默认 30 落在位置 11、而位置 11 代表 31（加载显示 30、一碰变 31）；`max_candidates` 1000→1006；`rec_batch_num` 显示 5 而实际是 6；`box_thresh` 0.3→0.2991；`limit_side_len` 的 snap 写法**不是单射**（100 个位置里有两个代表同一个值，拖了没反应）。改成三元组后两条性质是构造性保证的：**默认值精确落在格点上** + **单射**。新增参数必须登记进 `SCALE_REGISTRY`。
⚠️ **UI 层无法用 `SeekBar.setProgress(k, true)` 模拟用户拖动**（第二个参数是 `animate` 不是 `fromUser`）—— 真实拖动通过触摸事件验证。
回归守卫 `MangaDebugSlidersTest`（15 例：控件结构、标签序列、刻度逐位置全量检查、恢复默认、开关/limit_type 接线、真实触摸拖动）。
这些函数从 `MangaFloatingService` 提取，无状态、依赖全部参数化；`show*DebugView` 等编排函数仍在主服务里，窗口骨架由 `MangaDebugPanelController` 承载。

**检测引擎（DetEngine）：**
- `MLKIT(0)` — ML Kit 检测+识别一体化
- `RT_DETR_V2(3)` — RT-DETR-V2 气泡/文字检测
- `PP_OCR_V5(4)` — PP-OCRv5 独立流水线
- `PP_OCR_V6(5)` — PP-OCRv6 独立流水线（**默认**）

**OCR 引擎（OcrEngine）：**
- `MLKit(0)`、`MangaOcr(1)`、`PPOcrV5(4)`、`PPOcrV6(5)`（**默认**）

**OCR 统一引擎选择层（OCR 统一计划的源头，重要）：**

游戏/漫画引擎不再是两套独立 prefs，统一到单一共享源 **`Ocr_Engine_Group`**：

- `OcrEngineManager`（utils/）— `getOcrEngineGroup()`/`setOcrEngineGroup()`：首次升级迁移（漫画 legacy 键优先、游戏兜底），新装默认 `PP_OCR_V6`
- `OcrEngineGroup`（manga/）— 4 个共享选择项：`MLKIT`/`PP_OCR_V6`/`PP_OCR_V5`/`RT_MANGA`。漫画按组使用 `mangaDet` + `mangaOcr`；游戏/视频按 `gameEngine` 映射，选 `RT_MANGA` 时固定走纯 ML Kit。这里没有 ML Kit 检测后再交给 MangaOCR 的混合路径。
- 引擎读取统一：漫画由 `MangaFloatingService.loadConfig()` / `TranslationEngineInit` 读取漫画组合；游戏/视频由 `GameOcrEngine` / `FloatingBallService` 读取游戏引擎映射。悬浮窗切换会写回共享选择
- **模型管理页选择**：点 4 组标题选 OCR 引擎（当前组高亮「当前使用」；未下载模型组置灰，点击弹提示需要哪些模型）；与悬浮窗同步
- **首页 top_bar 双行状态栏**：🔔通知 与 ❓帮助 之间两行——`OCR模型：xxx` + `翻译模型：xxx`（`refreshEngineStatusBar()`，OCR 组/翻译引擎变化实时刷新）
- **源语言动态（首页/悬浮窗）**：30 种语言池按当前模式实际 OCR 组排序（支持在前），不支持的下移置灰，点击弹「该语言当前 OCR 模型不支持，请使用 X」；游戏/视频选 RT-MANGA 时按 ML Kit 能力过滤，漫画仍按 RT-MANGA 的日文能力过滤；悬浮窗只循环常用语言交集
- **目标语言过滤（白名单）**：**预制 Hy-MT2** 仅 38 种目标语言（`LlamaCppLanguages.hyMt2SupportedCodes`），游戏页/文本页按这 38 种置灰（旧 9 种黑名单已废）；**导入的任意 GGUF**（`hyProfile=false`）与 NLLB/API 全支持。判定走 `LlamaCppModelStore.isHyMt2ActiveFromPrefs`（读 prefs 镜像 `LlamaCpp_Active_Is_Builtin`，所以切换模型时必须同步写镜像，且判据是模型自身 `hyProfile` 而不是某个写死的 id）
- **目标语言列表资源按引擎区分**：`getLanguagesList` 在 TextApi=AI 时，预制 Hy-MT2 用 `res/raw/hy_mt2_text_support_languages.xml`（38 种，含 zh-TW 中文台湾），NLLB 用 `nllb_text_support_languages.xml`（68 种）。勿让 Hy-MT2 复用 NLLB 资源——否则选不到 zh-TW
- **文本翻译源语言不受 OCR 影响**：`getLanguagesList(type=1, ocrGroup=null)` 全量 30 种

**引擎切换架构（重要）：**

游戏模式和漫画模式均使用"单一声源"模式避免分支遗漏：

- **游戏/视频模式**（`FloatingBallService`）：`engineCycle` 数组定义切换顺序 `[V5, V6, MLKIT]`，`engineLabel()` 统一值→标签映射。旧引擎编号 `2` 迁移为 ML Kit；RT-MANGA 组在游戏/视频解析为 ML Kit
- **漫画模式**（`MangaFloatingService`）：`engineCombos` 列表定义 det+ocr 固定搭配，包含 `key`/`detEngine`/`ocrEngine`/`labelRes`/`needsDownloadCheck` 五元组。四个方法覆盖所有需求：
  - `currentCombo()` — config → 组合
  - `comboLabel()` — 组合 → 标签字符串
  - `isComboAvailable()` — 检查是否可用（自动处理 manga-ocr 下载检测）
  - `applyCombo()` — 应用组合（更新 config + 持久化 prefs + 启动引擎）

**添加新引擎只需：** 1) 枚举加值 2) `engineCombos`/`engineCycle` 加一项 3) `applyCombo`/`initEngineAsync` 加 `when` 分支。不需要同步多个分散的 `when` 表达式。

**⚠️ 引擎默认值只有一个真值：`OcrEngineGroup`。** `loadConfig()` 不再读 `Manga_Det_Model`/`Manga_Rec_Model`，而是取 `group.mangaDet`；那两个旧键现在只是 `OcrEngineManager.getOcrEngineGroup()` 里的一次性迁移输入，全新安装走 `OcrEngineGroup.PP_OCR_V6`。**改默认引擎 = 改 `OcrEngineGroup`**，别再去找 prefs 默认值。

**合并机制：**

| 检测器 + 识别器 | 前合并 (MangaSpatialGrouping) | 后合并 (BubbleDetector) | 说明 |
|---|---|---|---|
| RT-DETR-V2 + 任意 | ❌ | ❌ | 检测器直接输出气泡级结果 |
| MLKit 独立 | ❌ | ✅ | 行级文字块 → BubbleDetector 合并成气泡 |
| PP-OCRv5/v6 独立 | ❌ | ❌ | 检测框 → `detectWithPPOcrV5/V6` 内部 `TextRegionMerger` 识别后合并（增量路径同样走它） |

**单字符噪声过滤：** `textBlocksToBubbleRegions` 过滤单字符纯标点（OTHER_PUNCTUATION、DASH_PUNCTUATION、START/END_PUNCTUATION、MATH_SYMBOL、OTHER_SYMBOL），避免标点符号被当作独立气泡翻译。

**合并开关 `Manga_Text_Merge`**（个性化页，默认 true）：关闭时 `TextRegionMerger.merge` 每个 region 独立成组（表格/多栏场景），单测 `TextRegionMergerTest.mergeDisabled` 覆盖。调试合并问题时先确认此开关未关。

PP 全量、REC 分批和调试合并借用当前干净源图。`SourceMergeBarrier` 仅否决几何连边：在原始 OCR 框外的横向、纵向或对角走廊采样，至少三条探针遇到强分隔线才拒绝；其他 OCR 成员遮挡的探针不参与。连通分量拆分也保留该否决，第三个成员不能跨线串组。它不推断气泡、不授权擦除、不增加推理；无源图的旧调用保留几何判定。对象与缓存只存活于本次合并，源图由请求持有，任务退出后由原所有者回收。

**PP 整页尺寸过滤**：个性化的漫画翻译结果设置底部为 `Manga_PP_Size_Filter` 开关（默认关）及阈值面板，小／大容差分别存为十分位整数，默认 35（3.5）。`engine/PpRegionSizeFilter` 根据真实四边形短边的对数计算整页中位数及 MAD，尺度为 `max(1.4826×MAD, ln(2)/3.5)`，上下容差分别乘该尺度；不足 5 个有效框时跳过相对尺寸过滤。普通 `runOCR`、分批 `runDetForBoxes`、调试 `runDetForDebug` 共用同一算法，在裁剪及批次切分前应用。`DetectionBridge` 与悬浮窗 PP 调试显式传入本页配置快照；引擎参数默认 null，游戏模式、其他引擎不受影响。保留原始下标维持检测分数与读序，调试结果追加被过滤框及实际范围；不能按 OCR 批次重算阈值，也不能用合并后的大框补做此过滤。已保存的 OCR／译文不会因开关变更被删除，需要重新识别才能应用新阈值。

**PP 整页检测与超长条漫纵向切片**：常规单页（`h/w < 2.2` 或按 `limit_side_len` / `limit_type` 缩放后宽度未低于 `min(w×0.75, 512)`）在正常、增量、截图调试及导入阅读器中均保持单次整页检测。仅当超长条漫（如 Webtoon `720×4666+`）整页缩放会严重压损横向分辨率时，`PPOcrV6Engine` 与 `PPOcrV5Engine` 的全部 DET 入口（`runOCR`、`runDetForBoxes`、`runDetForDebug`）统一经 `LongStripSlicer` 流式分块扫描并切片：优先在分通道极差 `<= 16` 的连续纯色空白带内就近零重叠切分并跳过整块纯色空白切片，无留白连续画面则回退到低梯度处对称重叠安全带；逐片 DET 跳过切片级大框过滤并立即回收临时切片位图，经 `LongStripBoxMerger` 映射回原页坐标执行跨缝长框纵向拼接、有向包含去重（防短残框反杀完整框）、丢弃框去重与身份引用保留，再统一执行全页大框过滤、排序与 `PpRegionSizeFilter`（严禁按切片重算页面尺寸阈值）。调试在 `runOCR` 中用请求局部 `onDetection` 回调取得同次推理的候选明细；回调数据由本帧持有，不缓存全局结果、不触发第二次检测。运行期成员名册在过滤前捕获。输入边长滑块范围为64–2048，默认1200；`max` 仅缩小超限原页，提高上限不放大低分辨率原图。`LongStripSlicerTest` 与 `PpWholePageDetectionTest` 覆盖条漫切片/拼接/去重与正常/调试后处理等价，桌面比较可选读取整页模型概率，不能代替设备推理性能验收。

**识别后合并（`TextRegionMerger`，PP 全量、分批和调试共用）：**
- 成对检查原始字号、方向、距离与真实四边形在共同文字轴上的对齐。横排允许左／中／右对齐，竖排允许顶／中对齐；误差不超过 `max(merge_char_gap2, 0.55×最小字号)`，列／行间隙小于最小字号的 0.6 倍。对于紧邻（行列间隙不超过 `0.35×最小字号`）且主轴高度嵌套或强双向重叠（`containment >= 0.88`，或 `IoU >= 0.65` 且 `containment >= 0.78`）的横/竖排手写气泡行，在相邻连贯与居中范围约束内放宽对齐容差；步骤一通过 `hasInterveningBox` 禁止跳过中间兼容或错位文本行直接跨行连接。倾斜仍检查角度和字号差，不能只因距离近直接合并。
- 当开启 `BubblePop` 模型分支且存在干净源图时，合并入口（`PPOcrPostProcessing`、`IncrementalBatchPipeline`、`DetectionBridge`）通过 `resolveBubbleMaskForMerge` 获取/复用 `BubblePopMaskDetector` 缓存的整页掩膜并传入 `TextRegionMerger.merge(..., bubbleMask = ...)`：`bubbleAssisted` 采用平衡模式，要求非同向阶梯错位（允许单瓣内居中短行 `overlap >= 0.80` 或适度对齐偏移 `<= 0.90×字号` 且整段漂移不超限）；`BubbleMaskComponents` 经网格内部填洞后，对每个成员执行 9 点采样并要求至少 `3/9` 票且严格领先次高标签才采信（不足或平票归 `0` 视为未知，避免边缘碎片误触发 `inDistinctBubbles`），`isLineLobeSplit` / `isCollinearLobeSplit` 按实际网格坐标去重并要求连续 `>= 2` 个独立网格切片命中缩颈：重叠/紧贴间隙只接受双侧凹腰（保证单侧边缘缺口单调不误拆），非重叠行/列间隙在中心探针落空时于两成员投影交集走廊内补扫偏移细腰与空走廊以防连体双瓣漏拆，并继续受 `SourceMergeBarrier` 墨线否决约束。
- 连通分量按阅读顺序检查相邻成员；整段必须始终共享一致的对齐/紧邻手写/同气泡约束，最大／最小字号比不超过 2，禁止中间成员把错位段落串联。贴近并覆盖正文列的小注音可依附该列，不参与正文起点／中心投票，仍保留原始成员、字号比与描边分隔约束。
- 无墨线分隔的连通气泡也可以包含多段文本；未开启气泡模型或气泡连通不等于跨线跳过/跨边框拼接。源图分隔线只用于否决，不授权合并或擦除。合并关闭时继续逐成员输出。
- `BubblePopMaskDetector` 默认使用 `OptLevel.ALL_OPT` + Arena + MemoryPattern + 4 线程建立 ORT 会话（异常时回退 `NO_OPT`），并记录分阶段耗时；所有 ONNX 引擎统一通过 `OnnxUtils.createSessionOptions` 关闭 `session.intra_op.allow_spinning` 并限制单会话线程数，且全部接入 `ModelLifecycleManager`（OCR/检测走 `OcrLock.tryRunExclusive`，BubblePop 走 `tryReleaseIfIdle` 非阻塞 `sessionLock.tryLock()`）。开启 `Manga_Bubble_Boundary_Debug` 时，`MangaPageDebugRunner` 与 `MangaFloatingService` 改走 `runDetForDebug` + `detOnlyOcrResult` 跳过逐行 REC 推理，`BubbleBoundaryDebugOverlay.render` 采用零分配位运算混合覆盖色。
- `TextRegionMerger.enableDebugLogging` 默认关闭；开启时用原始成员编号记录成对接受／拒绝、整组成员和输出。旧缓存保留原分组，修正分组需要用户主动重新识别，不自动追加 OCR。

**擦除与段落布局：**
- `erase-v11-enclosed-text` 复用边界分析已经验证的内部字迹孔洞，与真实四边形内字迹合并为文字 Mask，快速／精细共用；已认证同泡中的过滤小字、漏检句子和独立段落也清除，不再裁回本组保留的 REC 框。边界已接受后不再以双中置信、逐像素四向背景、粗体占比、连通块 95% 覆盖、未译框重叠、排版碰撞或对比度重复否决；这些停用规则及辅助实现保留在原位置的注释中，便于检查和按具体故障恢复。
- 已围合字迹与一像素抗锯齿扩展受认证内部和保护带限制。粘连字迹只在原边界全部通过后恢复：真实 DET 范围内、两端均有原始内部支撑、长度不超过字号的高对比短缺口可局部恢复，水平与竖直扫描均只读原始内部，不能链式扩张。优先去净原字，接受该局部区域少量描边或线条损伤；不要求逐像素墙线同色/连续性，停用方案保留注释。恢复字迹及两像素采样邻域释放几何保护带，不扩大到这些短缺口和抗锯齿邻域之外的画面。无关退化成员不影响本段，重叠无效几何仍拒绝；排版扩框不能授权擦除。
- `EraseEdgeConfig`（快速/精细模式共用，`Manga_Erase_Expand_Px` 范围 `-10..+16 px` 默认 `0`，`Manga_Erase_Feather_Px` 范围 `0..12 px` 默认 `2`）与上游 `Manga_Bubble_Mask_Threshold`（`0.10..0.85` 默认 `0.50`）已迁入调试模式参数调节面板（个性化设置不再展示边缘弹窗）：`writeProtection` 仅保护上游基础选区（默认 `expandPx = 0` 时保住黑框），下游扩缩与向外羽化为纯 PS 式所见即所得微调（不在下游设 `protection`/色差墙拦截），核心像素保持 100% 不透明覆盖，`featherPx > 0` 向核外平滑衰减，调试模式新增「擦除预览」图层并支持拖动实时刷新；`PersistedEraseSnapshot` 对带羽化的快速/精细模式统一持久化紧凑前景填充色。
- 连通内部的布局候选先按原段落位置分配搜索范围，包含所有正文成员中心后再保留最多 8 个，防止大瓣占满小瓣候选。避让其他文字时先切分认证矩形、重新测量，再选字号；不在测量后裁切。候选自动字号至少 8px 且不少于原框字号的 85%；手动字号保持原逻辑。
- 具有独立原始成员的同帧 OCR 段落在原文、关闭擦除及两档擦除中都不因外接框相交或物理内部连通而重新拼接。已拒绝组的过大绘制框不阻断安全组，候选生成与分配共用该规则，原文占用区域仍保留；增强路径所有自动布局以原段落框为基准，手动字号保持所需尺寸，禁止另找页面空位搬移译文。所有译文继续显示，颜色与透明度设置生效。每组事务拒绝编号写入 `MangaErase`；布局／对比度回滚和 `MangaEraseLayout` 旧分支仅保留注释，不再执行。
- `TextRegionMergerTest`、`BubbleCompositionTest`、`EnhancedEraseRenderTest` 覆盖错位、传递漂移、注音、独立布局与安全拒绝；`TextGroupingWholePageTest` 通过可选本地整页 OCR 语料验证实际合并、两档 Mask 外不改动、认证保护带不改动、局部线损统计、原图不变与提交原因。桌面回放不替代 Android 视觉与性能验收。

**翻译流程：** 截图 → 检测 → OCR → 气泡合并（按需）→ 翻译（每气泡并行）→ 覆盖渲染

单区域编号响应保留全部段落与正文编号，仅移除请求自身的首个 `[1]` 前缀。多区域响应按编号映射；重复、缺失或越界编号会触发逐区域重试，沿用原提示词，不能直接取前 N 段。流式单区域按正文变化限频刷新。缓存文本与矩形的存储约束见[数据与缓存模块](../data/CLAUDE.md)。

**竖排方向（可配置，`Manga_Text_Direction`）：**
- 个性化页「漫画翻译结果设置」→ 竖排方向：`0`=VERTICAL_RL（列从右到左，默认，传统日漫）/ `1`=VERTICAL_LR（列从左到右）
- `MangaModeConfig.textDirection` 从 prefs 读；扩展属性 `verticalTextDirection` 统一竖排方向判断（`MangaModeConfig.kt`）
- ⚠️ **这个设置只适配 PP-OCRv5 / PP-OCRv6**，其余引擎不接（2026-09 用户明确）：
  | 引擎组 | 是否适配 | 理由 |
  |---|---|---|
  | **PP-OCRv5 / v6** | ✅ | det 候选序 + 合并拼接序都按设置 |
  | **ML Kit** | ❌ 固定右→左 | 本就不适合复杂漫画场景，不为它做左右适配 |
  | **RT-DETR-V2 + manga-ocr** | ❌ 固定右→左 | 该模型只识别**日文**，右→左是唯一正确列序 |
  ⚠️ **`BubbleDetector.doDetect` 现在确实带方向参数，但语义被严格限定**：它只决定**组标签/渲染方向**
  （`detectBubbles` 传 `config.verticalFlow.toTextDirection()`），**组内读序刻意固定右→左**。
  别因为"它接了参数"就去改组内读序。RT-DETR（`MangaSpatialGrouping.sortByMangaReadingOrder`）仍然不接受方向参数。
- ⚠️ **RT-DETR + manga-ocr 的横竖方向：不做判断，读设置**（2026-09 用户要求，`Manga_RT_Text_Direction`）
  - 位置：个性化页「漫画翻译结果设置」→ **识别自由文字**正下方「RT-DETR 渲染方向」，两态
    `0`=竖排（右到左，默认）/ `1`=横排渲染；解析/单一来源 `manga/config/RtTextDirection.kt`
    （`fromPref` 未知值一律回退竖排；`resolve(detEngine, rtDirection, mangaTextDirection)`）
  - **为什么**：RT-DETR 只回传**矩形气泡框**（没有文字行 quad），旧实现用
    `BubbleOrientation.textVerticalFromBubbleAabb`（`h > w`）猜 —— 而漫画里 2~4 列竖排的对话框
    天生「宽 > 高」→ **必被猜反**，译文按行渲染。该函数已删除，不要再加回来。
  - 生效链：`RtTextDirection.KEY` 在 `MangaFloatingService.watchedKeys` 里（改完实时重读 config）；
    `MangaModeConfig.rtTextDirection` / `BatchPipelineConfig.rtTextDirection` +
    扩展 `renderTextDirection`（RT 用本设置，PP/ML Kit 用 `textDirection`）→
    `DetectionBridge.detectWithRTDetrV2 / recognizeCroppedBubbles(+Streaming)`（参数 `rtDirection`）
    → `TextBlockInfo.isVertical` → `BubbleRegion.direction`
  - ⚠️ 两条路径必须一起改：分批管线（`BatchOcrOps.recognizeCroppedBubbles(crops, lang, rtDirection)`）
    与普通路径（`DetectionBridge.runOCR(..., rtDirection)`）；阅读器 `translatePlain` 两条分支都传
    `cfg.rtTextDirection`，否则「同一页有时竖排有时横排」
  - ⚠️ 它与 `Manga_Text_Direction`（竖排**列序**）是两件事：RT 路径**不看**列序设置（日文恒右→左），
    PP 路径**不看**本设置（PP 自动判横竖）。渲染覆盖点（悬浮窗 3 处 + 阅读器 `renderBubbles`）传的是
    `config.renderTextDirection` / `RtTextDirection.resolve(runDet, …)`，不是裸 `textDirection`
  - 回归守卫：`RtTextDirectionTest`（解析/默认值/resolve/XML 位置与 key）+ `IncrementalBatchPipelineTest`
    的「rt-detr 渲染方向来自 rtTextDirection 而非竖排方向」「选择横排时气泡方向为横排」「pp 路线不看 rtTextDirection」
  | 层（仅 PP 路径） | 位置 | 响应 |
  |---|---|---|
  | det 候选序 | `PPOcrDetGeometry.sortDetCandidates`（`runDet` 末尾，filterDetRes 之后） | 竖排按设置取列序；横排恒上→下、行内左→右 |
  | 合并/拼接序 | `TextRegionMerger.splitTextRegion` + `merge()` 的 `sortedNodes` | 竖排 `centroidX` 按 RL 降序 / LR 升序 |
  | 行裁剪后排序 | `MangaSpatialGrouping.sortByReadingOrder(items, getRect, dir)` ← `DetectionBridge.detectAndCropPPOcrV5/V6Lines` | 返回值**直接**进 `groupByProximity`，分批边界靠它 |
  ⚠️ **横排恒左→右**：该设置的语义是「**竖排**文字的列排列方向」，反转横排会把送进翻译的
  横排句子倒过来（数据被改坏，不只是显示问题）。
  ⚠️ 阅读顺序排序收敛到 `MangaSpatialGrouping.sortByReadingOrder`（泛型，按 `getRect`）——
  排查时曾一次揪出 **3 处各写一份、其中 2 处写死右→左**（`DetectionBridge` 的两个 detectAndCrop）。
  回归守卫：`PPOcrDetGeometrySortTest`（12）+ `MangaReadingOrderFlowTest`（9）
  + `MangaTextDirectionMappingTest`（5）+ `IncrementalBatchPipelineTest` 的「检测阶段收到配置的竖排方向 V5/V6」
  + `PPOcrDetGeometryRotationInvarianceTest`（5，帧朝向不变性）
  ⚠️ 报告里提过的 ML Kit 方向适配（`OCRTextRecognizer` 方向重载 / 漫画 Kit 组内列序）
  已按用户要求于 2026-09-18 **整体删除**：ML Kit 的 block 是它自己的版式分析产物
  （官方文档原话是 *"a contiguous set of text lines, such as a paragraph or a **column**"*），
  一个竖排整列常常就是**一个 block**，块内读序封在它手里 —— 重排只能重排**块之间**，
  表现为「设置时灵时不灵」，比不支持更难解释。**不要再加回来。**
- ⚠️ **排序权威只有 `sortDetCandidates` 一处**：`findContours` **刻意保持栅格扫描、不接设置**（`PPOcrDetGeometrySortTest.findContours_scanDirectionIsFlowIndependent` 钉死此契约）。曾经给扫描方向也接上设置 —— 那是第二套排序机制，而 `runDet` 末尾的重排会把它完全覆盖，**没有用户可见效果**却让「列序谁说了算」变成两个答案
- `boxes` 与 `scores` 是**平行数组**，任何重排必须同步（`sortDetCandidates` 内部用同一个 `perm` 索引两者；长度不一致时只重排 boxes 并记 W 日志）
- `verticalScanFlowIsLr` 是 `PPOcrDetGeometry` 的 object 级 `@Volatile` 状态，由两个引擎的 `refreshParams()` 从 prefs 刷新 —— **所有 det 入口（`runOCR`/`runDetForBoxes`/`runDetForDebug`）都在 `runDet` 前调它**，新增 det 入口时必须一并调用，否则设置不生效
- ⚠️ **渲染时实时覆盖**：`OverlayRenderer.renderOverlay(verticalDirection)` 把所有竖排气泡（RL/LR）方向统一为当前配置，横排保持 HORIZONTAL——**历史/缓存命中数据的气泡 direction 存的是旧设置值，渲染时仍按当前设置显示**。所有渲染入口都传方向（MangaFloatingService 直接渲染 3 处 + `TranslationCacheManager.renderOverlay` 2 处，经 `OverlayConfig.textDirection`）
- ⚠️ 渲染层的「组内顺序」与 OCR 层的「拼接顺序」是**两件事**：前者读 `TranslatedBubble.direction`（渲染时被设置覆盖），后者读 OCR 时的 `TextRegionGroup.texts`（存库、不重排）。所以**只改设置不改 OCR 层**时，译文渲染对了但送进翻译的句子仍是旧序 —— 这正是之前「设置看着不生效」的来源
- ⚠️ `TextRegionGroup.members`（= `nodes.map{}`，`nodes = nodeSet.toList()`）是 **Set 迭代序、不保证阅读顺序**；排好序的是 `texts` 与 `memberIndices`。读组内顺序必须用后两者（测试里踩过：读 `members` 得到错序）
- `Manga_Text_Direction` 加入 `watchedKeys`，设置实时生效
- ⚠️ **方向判定与帧朝向无关**：`sortDetCandidates` 用「高 > 宽 + 2」判竖排，是**纯形状**判据，
  与帧的绝对宽高无关 —— 竖屏 1080x2400 与横屏 2400x1080 的同内容平移副本给出**完全相同**的列序。
  回归守卫：`PPOcrDetGeometryRotationInvarianceTest`（5 例）。
  排「横屏才出问题」时先看**喂进 det 的帧与前处理本身**，不要怀疑排序逻辑（已用日志证伪过一次）。
- ⚠️ **判定有三套判据、互不相同**（同一本书换引擎/换路径可能给出不同结论）：

  | 层 | 判据 | 容差类型 |
  |---|---|---|
  | `PPOcrDetGeometry.sortDetCandidates` | `h > w + 2` | **绝对像素** |
  | `MangaSpatialGrouping.sortByReadingOrder` | `h > w + 2` | **绝对像素** |
  | `TextRegionMerger` | `quad.aspectRatio >= ASPECT_RATIO_TOL` | 比例 |
  | `BubbleOrientation`（ML Kit） | quad 长短边比 ≥1.5，退化才 AABB | 比例 |

  两处 2px 绝对容差在缩放后会漂，比例判据不会。

**排版内核（`LayoutEngine`）—— 排版一次算完，绘制只落笔：**
`OverlayRenderer` 在渲染前调一次 `LayoutEngine.plan`（`OverlayRenderer.kt:209`）算出**每行/每列的位置、字号、字距、基线**，
`VerticalTextRenderer.draw(canvas, layout, textColor, typeface)` 只按算好的坐标落笔，**不再自己决定布局**。
（旧的 `verticalLayout()` / `computeHorizontalFillLayout` / `HorizontalFillLayout` / `HORIZONTAL_FIT_RATIO` / `drawHorizontalText`
/ `drawVerticalTextRL·LR(centered, columnSpacingOverride)` 那一整套已在「排版内核 LayoutEngine」重构里删除，别再照旧名字找代码。）

三条硬约定（都在 `LayoutEngine` 里，改排版必读）：
- **用户字距/行距参与字号二分预算**：间距调大 → 字号自动变小，**任何组合下都不溢出、不截断**
- 横排总宽度取每行「字形宽度 + 本行字距」的最大值；窄标点行可能字符更多，不能把不同文本行的两个最大值相加，否则非零字距会制造假溢出并把字号压小。
- **拉丁按词断、CJK 按字断**：`wrapHorizontal` 对「拉丁字母为主且含空格」的段落按词换行（整词放不下才逐字符兜底），CJK 仍逐字符。**行高/基线只对拉丁使用真实 `FontMetrics`**（`ascent/descent`），CJK 继续用字号当行高 —— 否则中文页会整体缩水约 12%。`TextMeasurer.ascent/descent` 的默认值保持旧口径，纯 JVM 假字体测试不必实现字体度量。
- `config/MangaTextSpacing` 统一间距默认值及旧值迁移：字间距、行／列间距默认均为 20%。行／列及竖排字符步距为 `字号 × (1 + 设置比例)`，不叠加固定的 1.1／1.2 倍系数；横排字间距为字形自然 advance 之间的 `字号 × 设置比例`。旧版默认的 0% 只迁移一次，之后主动选择 0% 必须保留；设置页、悬浮窗与历史／阅读器渲染共用该入口。
- **字号线 `MIN_FONT_SIZE = 1f`**：宁可字小，**不可丢字**
- **保底**：极小气泡塞不下时，**放弃用户间距再排一次**（而不是缩到看不见或溢出）
- **CJK 避头尾（2026-11）**：`CjkLineBreak` 按 UAX #14 的 `CL/CP/OP` 子集，闭标点不落行首、开括号不落行尾。横排接入 `wrapByChar`（点串回退之后），竖排接入 `wrapVertical`；只按完整码点或整串省略号前移切点，单个单元占满预算时允许标点例外，不能拆开代理对或已受保护的点串。点串自身超出容量时仍按原规则硬切。回归：`LayoutEngineTest.horizontalCjk_*`、`verticalCjk_*`、`cjkBreakGuard_*`、`cjkPunctuationRetreat_*`。
- **拉丁末行平衡（2026-11）**：`wrapByWord` 在末行只有一个词、上一行至少两个词时，搬一个整词到末行；重新量宽装不下就回滚，不拆音节、不引连字符。回归：`latinLastLine_movesOneWordToAvoidOrphan`。
- **长译自动扩框（2026-11）**：自动模式、单气泡、`mergeOverlap` 关闭、译文非原文时，若译文非空白字符数 > 原文 × 1.15，**或按参考字号量出的自然宽度超过「框宽 × 可容纳行数」×1.05**，在普通覆盖路径中经 `OverlayAntiOverlapSolver` 在 `1.10×` 上限内按无碰撞空隙扩框；短译/装得下的译文原样，`mergeOverlap` 开时跳过（**合并块仍严格等于成员矩形并集**）。增强擦除自动布局统一从原段落框分配。`OverlayRenderer.expandedAutoRect` 与常量保留在 `OverlayRenderer.kt`，回归 `OverlayRendererTest.autoExpand_*`。
- **OBB 防重叠排版与双模式开关（`OverlayAntiOverlapSolver`，2026-12）**：普通覆盖与增强擦除渲染路径统一经 `OverlayAntiOverlapSolver.solve` 做 4 顶点旋转矩形（OBB）+ 2D SAT 防重叠求解，覆盖 100% 自动字号长译、倍率放大、固定大字号与倾斜框；擦除路径以已分配的 `plannedRects`（而非缩小前的 `reservations`）作为障碍基准。
  - Stage 1 对原始交集 `< 35%` 较小框的轻度叠角执行受限 MTV 弹开（≤ 短边 25% 且 ≤ 1.2× 基准字号）；`>= 35%` 或弹不开的十字交叉记为残余交叉对，不强推乱飞，擦除模式下由上层较小气泡在画字前补一层紧凑对比底托压住下层。
  - Stage 2 执行四边独立同步渐进生长（奇偶轮交替保证邻泡公平平分空隙，对残余交叉对仅锁死朝向对方中心之边），空间用尽后严格局部封顶字号（`<= targetFontSize` 且不截断）。
  - 偏好开关 `Manga_Overlap_Displace`（`TranslationCacheManager.KEY_OVERLAP_DISPLACE`，默认 `false`，位于个性化页「重叠合并」下方，同步接入 `OverlayConfig` / `overlayRenderFingerprint` / 阅读器 / 悬浮窗 / 小说插图）：开启后执行 Stage 3，在四边生长仍达不到目标字号时允许向周边空白受限微移（单轴及径向均 `<= 0.8×` 气泡尺寸），仍装不下再局部封顶。
  - 擦除模式超框柔边托底（`halo`）：若最终框仍完整落在成员已认证 `interior` 内则不画多余托底；确实外溢时收紧模糊半径与外扩边距，并在绘制前通过 `canvas.clipOutPath` 裁除邻泡最终文字区域。回归：`OverlayAntiOverlapSolverTest`、`OverlayRendererTest`。
- **横排对齐（`manga_horizontal_align`，`0/1/2` = 左/中/右）—— 语义是「段落内行对齐」，不是文本块在选区里的锚点**：
  - `LayoutEngine` 先按最宽行把**文本块**在区域内水平居中，再按 `align` 摆**块内**各行：
    左 = 块左缘 / 中 = 块内居中 / 右 = 块右缘。绘制端 `VerticalTextRenderer.draw` 只按 `line.x` 落笔。
  - **单行或短文本在三种对齐下完全一致**（块宽 = 行宽 ⇒ 三种都落在选区中心）。这是用户硬要求：
    不能出现「文字贴一边、另一侧空一大片」—— RT-DETR 选**横排渲染**时选区是宽矩形气泡框，最容易暴露。
  - 非自动字号模式同规则：`calculateCompactRect` 的白块恒以气泡中心对称收缩/扩展，**不按 align 贴边**；
    align 只影响白块内部各行的起点，不再移动白块本身。
  - ⚠️ 竖排不吃对齐（列块恒居中）—— 设置页文案「竖排不受影响」即此。
  - 回归守卫：`LayoutEngineTest.horizontalAlign_shortText_staysCentered`（单行三种对齐同一 `x` = 居中）、
    `LayoutEngineTest.horizontalAlign_multiLine_linesAlignInsideCenteredBlock`（块居中 + 块内相对位置）、
    `LayoutEngineTest.verticalDirection_ignoresHorizontalAlign`（竖排不受影响）、
    `OverlayRendererTest.nonAuto_align_noLongerMovesWhiteBlock`（白块中心恒等于气泡中心；
    ⚠️ Robolectric 的 Canvas 能栅格化矩形但**画不出字形**，文字像素级断言写不出来，只能用白块位置 + `line.x`）
- **墨迹（ink）只能用于标点，不能平移正文（2026-11 用户反馈）**：曾按行首笔画把每行相对块原点平移，
  同一段里「密」「的」会比「你」左偏几个像素，正文行缘不再齐平。参考实现（MTU）的 ink 只用于
  **标点自身的格内居中/贴边**；正文与文本块仍按 advance 排。**不要再把 ink 内边距接回
  `buildHorizontal` 的行起点或块原点。**
- **横排 `。，、` 半格（2026-11）**：参考 MTU 的 `TARGET_PUNCTS` + `punctAlign=half`，这三种标点在横排
  只占 **0.5 em**，字面留在槽位左半边；行宽、居中/右对齐、字号搜索都按压缩宽度，绘制逐字步进 0.5 em。
  - 原因：行尾 `，` 的右半格空白会被算进行宽，居中/右对齐时整行视觉重心偏左（用户反馈「畸形」）。
  - 断行仍按字体自然宽（保守）：半格只缩小最终行宽，绝不放宽断行预算；若两边算法不一致，
    会重演「2% 字距把字号压崩」(`smallTracking_fontSizeNeverCollapses`)。
  - 不含压缩标点的行仍整串 `drawText`（保留拉丁 kerning）；压缩行逐字绘制并临时关掉 `letterSpacing`，
    改为手动加 `layout.tracking`。`！？：；` 横排不压缩。
  - 回归：`HorizontalTypographyTest`、`LayoutEngineTest.horizontalPunctuation_*`、
    `VerticalTextRendererTest.horizontalPunctuation_drawsCompressedAdvance`。
- **竖排字格与 TCY 縦中横（2026-11）**：竖排不再假定「一个字符一格」。字符流先由
  `render/VerticalTypography.units` 切成格子：连续 `0-9` / `０-９` 按 4 位分组，长度 ≥2 的组为 TCY
  （横排占 1 格，整组压到 1.1 字宽以内），单个数字与普通字为 CHAR。
  - `LayoutEngine.buildVertical` 与 `VerticalTextRenderer` **共用**这份切分/步进；切列只允许落在
    unit 边界，`wrapVertical` 用格子真实步进贪心填列，点串/避头尾回退后按 unit 边界回退。
  - `TextLine.text` 仍为该列原文；`TextLayout.charStep` 只作为普通字基准步进（渲染不再用它步进）。
  - 回归：`VerticalTypographyTest`（切分/全角/4 位上限/列高）、`LayoutEngineTest.verticalTcy_*`
    （单格占位、不跨列、单数字普通、4+1 切分、不丢字）+
    `VerticalTextRendererTest.tcy_drawsDigitRunAsSingleHorizontalCall`（整组一次绘制）。
- **竖排标点半格（2026-11）**：`、。，．｡､` 在竖排里占 **0.5 em**（`VerticalTypography.Kind.COMPRESSED`），
  列高、换列与字号搜索都按半格计算；字距仍逐格叠加（半格 + 一个字距）。
  - 渲染：标点仍按**整格基线**落笔（竖排字形/右上角墨迹位置不变），只有纵向步进减半，
    因此不会出现「标点浮在字与字之间」的半格空洞。
  - 避头尾：`wrapVertical` 只允许切点前移并按 unit 边界回退；压缩后 `あいうえお、` 的切点会回退到
    「あいうえ」，标点仍不落列首。切空本列时退回未调整的切点（宁可标点列首，也不空列/死循环）。
  - 括号与引号**暂不压缩**（需要上下半格定位，单独评估）。
  - 回归：`VerticalTypographyTest.units_marksCompressiblePunctuation` / `unitAdvance_punctuationIsHalfEm` /
    `columnHeight_countsCompressedPunctuationAsHalf` / `bracketsAndQuotesStayFullWidth`；
    `LayoutEngineTest.verticalPunctuation_*`（半格高度、字距、列尾、避头尾、混合不丢字）。
- **竖排 `！？：；` 墨迹居中（2026-11）**：`︕︖︓︔` 是按竖排原点设计的字形，直接以横排基线 + advance 居中绘制
  会整体右偏约 0.22em（Noto Sans SC / Yu Gothic / 微软雅黑实测 0.22–0.35em）。渲染器对这四个字取
  `getTextBounds`，把**墨迹中心**放到格心（`VerticalTextRenderer.inkCenteredOrigin`）；`、。，` 仍保持右上角，
  正文与文本块不参与墨迹平移。
  - 这是参考实现里 ink 的唯一正确落点（`CHARS_UPRIGHT_CENTER`）；不要再把它扩到正文行/块。
  - 回归：`VerticalTextRendererTest.verticalInkCenteredOrigin_putsInkCenterAtCellCenter`。

- **绘制函数参数**：`VerticalTextRenderer.drawVerticalTextRL/LR` 支持 `centered`（列组水平居中 + 单列短文字垂直居中）和 `columnSpacingOverride`（填满列距）
- **白块不透明度默认 240/255（2026-11）**：原 200 会让黑色原文透出，和译文叠成「标点夹在字间」的假象
  （实机反馈：斗大的译文后面还能看到原文的「」、）。240 只透 6% 底图纹理，既盖住原文又不完全抹平网点；
  测试显式传 `Color.WHITE` 不受影响。改回 200 前先确认真机上黑底原文不会与译文叠字。
- **重叠合并**：原组框与 `neededRect` 必须同时相交（`OverlayRenderer` Phase 2，union-find，组间用竖排 `◇` / 横排 `──` 分隔），单纯字号扩框不能把两个源组并为一段。增强擦除时还须两组均通过且认证内部相交；增强路径会独立检查布局冲突，不能依赖合并开关消除叠字。顺序按阅读流（RL 右列先、LR 左列先）；异方向或倾斜仍独立绘制 —— ⚠️ **「字号不一致」这一条只对非自动字号模式成立**（自动模式下字号本来就要被重算，`sameFontOk = autoFit || 组内字号差 < 2f`），别按它去改合并判据。合并框恒为原组矩形并集，开关 `Manga_Overlap_Merge` 默认关闭。
- ⚠️ **合并块的绘制区恒等于「成员气泡矩形（`region.rect`）的并集」，与合并后文字有多长无关** —— 硬约束。曾按**文本长度**反推块尺寸（`balancedVerticalSize(合并文本长度…)` 定宽 + `maxOf(高度, 文字块高)` 定高），而块内字号又由 `LayoutEngine.plan` 按**块尺寸**二分选号（区域越大字号上限越高）→「文本越长→块越大→字号越大」正反馈 → 真机上并出**盖住大半页、字同样巨大**的白块。断言「并块 = 成员气泡并集」是唯一可靠判据，**不要**给它加字号封顶/相交占比等启发式（试过，全无效且会误伤正常合并）

### 原文擦除与边界排版

- 设置拆分为三项：`Manga_Erase_Enabled`（总开关，默认 `false`）、`Manga_Erase_Mode`（填充方式：`1`=快速、`2`=精细，默认 `2`，已移除“无”选项）、`Manga_Bubble_Mask_Model`（气泡掩膜来源：`false`=纯算法、`true`=BubblePop 模型）。旧版 `Manga_Erase_Mode` 在设置页首次打开时迁移：`0` → 总开关关 + 填充 `2`；`1`/`2` → 总开关开 + 保留原填充方式。未迁移时 `EraserFactory.isEraseEnabled` 仍兼容旧 `1`/`2` 数据。
- 正式擦除由总开关与填充方式控制，开发者开关只控制调试。`useOriginalText` 和总开关关闭均不创建擦除 Mask、不调用边界分析、不加载或推理 BubblePop 模型；OCR 合并的原图分隔检查与擦除设置无关，只在本次 OCR 合并中运行。
- **擦除与译文显示解耦、禁止静默跨方法回退**：
  - 擦除只影响背景/原文像素，不得决定译文是否绘制；OCR 成功且译文非空时，无论擦除成功、拒绝、模型失败或填充失败，都必须绘制译文。
  - 模型与纯算法、快速与精细填充均为用户显式选择，禁止静默自动互换（模型失败不切纯算法、纯算法失败不切模型、快速与精细不互切）。
  - 需要回退时只回退到默认原始 overlay（`eraser = null`，不擦除、显示译文），并写入 `LogCollector` 及每页最多一次 Toast 提示（`manga_bubble_model_unavailable` / `manga_bubble_model_failed` / `manga_bubble_model_empty`），不自动关闭模型开关。
  - 单个气泡 mask 覆盖不足（`textCoverage < 0.30`）仅拒绝该气泡擦除，译文照常显示，不换方法。
- **BubblePop 模型分支与翻译期预计算持久化（`PersistedEraseSnapshot`）**：
  - `BubblePopMaskDetector`（`externalFilesDir/bubblepop/model.onnx`，`1×1024×768×1` FP16 letterbox 推理 + 按 `Bitmap` 弱引用缓存）按通道 0 阈值 `0.30` 输出气泡掩膜、通道 1 阈值 `0.50` 输出边界掩膜（`BubbleMaskPage.boundary`），经 `BubblePopBoundaryAdapter.build(...)` 连通后以字号自适应闭运算（半径 `0.75×fontSize` 夹在 `8..28`）并集补平边缘凹陷，再填实内部封闭空洞生成 `BoundaryPage`（`interior`、边缘/模型边界 `protection`、`textCoverage >= 0.30` 判据）进入 `ErasePagePlanner.planFromBoundary(...)`；写入掩膜与快速/精细填充由 `ErasePagePlanner` / `EraseTargetMapping` 执行。
  - **识别与擦除填充均在首次翻译流水线完成时一次性计算并落盘**（`EraseSnapshotPlanner.compute(...)` → `EraseSnapshotCodec.write(...)`）：阅读器持久化为作品私有目录下的 `<pageIndex>.erase`，悬浮窗/历史缓存持久化为 `filesDir/history/erase_<historyId>.bin`。快照以 Deflate 压缩 + SHA-256 完整性校验保存当时锁定的 `eraseMode`、`bubbleModel`、每个通过气泡的 ROI、`interior`、当前档位生效掩膜（写入 `textMask`）、`layoutCandidates` 以及预计算好的填充像素 `filledTextColors`。
  - **日常查看与渲染不再实时跑边界检测、模型推理或扩散填充，且不受后续擦除开关/填充方式变更影响**：`OverlayRenderer` 通过 `EraseRenderContext.precomputedPlan` 将预计算条目的紧凑前景切片与背景色交给 `EraseTargetMapping.commitPrecomputed` 按源/目标行流式写回（不按每个 ROI 膨胀分配整块 `IntArray`），同时消费旧版本快照并遵守去 overlay 叠加规则；`EraseSnapshotCodec.read` 复用单 `Inflater` 与 16 KB 缓冲流式解压；只有用户点击“重新翻译”时才按当前擦除配置重新运行检测与填充并覆盖快照。`TranslationCacheManager.overlayRenderFingerprint` 仅包含排版样式（字号、颜色、字距、对齐等），不再因擦除开关切换而作废已译缓存。

- `ErasePagePlanner` 在干净源图上规划内部、描边保护和精细/快速写入 Mask，使用真实原始 OCR 成员及完整 DET 名册；空识别、低分、尺寸过滤成员仍用于边界字迹证明，已认证同泡孔洞不再因 REC 过滤而漏擦。仅同次调用的原生框对象绑定成员身份，不按文本或矩形猜测。冷缓存缺几何或半成品结果不授权增强擦除，但已有译文仍通过显示覆盖回退呈现，不重新 OCR、不用旧形状假造增强擦除许可。关闭擦除仍使用普通覆盖显示。
- `boundary-v3.5-enclosed-text` 保持源分辨率分析与 600k ROI / 6m 页面预算，硬拒绝不被评分抵消。`ErasePagePlanner`（`erase-v14-no-cross-wall-leak`）放宽闭合/模型气泡的渐变与纹理准入（`TEXTURE_OR_GRADIENT` 不再拒绝非 `unframed` 渐变泡），对实际写入保护带仅保留真实高对比气泡边框线（`STRONG_EDGE`）：纯色气泡下 `strongBorder` 排除 `own` 内在 `interior == 0` 侧紧邻同色背景的掩膜切字像素，并仅从 `own == 0` 真实外框种子沿连续强边扩散以防误冻孤立字母笔画；BubblePop 外沿护边 `rimWall` 按 `origInterior` 短边自适应收窄 `rimRadius = min(base, max(2, minSide / 6))` 并提高孤立贴边碎点门槛，防止矮窄旁白/地名框被护边环吃空；纯色方框同色安全洪泛与漏角墨迹吸纳同时覆盖 `dilateBox(own, 2)` 紧邻缺口并将 `inkAllowed` 放宽至 `2..3px`，将单侧轻触黑框保护墙（`writeProtection` / `extFrameWall`）且落于 `own` 内的贴边字笔画与 1px 抗锯齿粘连安全吸纳清除，同时严守黑框本体与泡外画稿零涂改；排版候选仍使用原始 `interior` 与 `protection`。低等级父组的调试候选不能授权生产。M3 四边背景证明已实现，但正式 `allowUnframed` 默认关闭，等待整页 M2 安全验收。
- **Quick/Fine 分工与零残笔清除**：`MODE_SOLID`（快速）直接将整个气泡安全内区 `solidMask`（避开同页显式未译段落）整块平涂为气泡主色；`MODE_MASK`（精细）将字号自适应激进外扩（`0.28×fontSize`，夹在 `6..18px`）后的文字选区 `fineMask`（含孔洞、越界连通墨迹、BubblePop 泡内 `5×fontSize` 范围内的遗漏粗体字/词）在安全内区无条件清空，安全背景种子 `safeBackground` 显式剔除 `isInk` 像素后由多源 BFS 初始化，再做多轮 Gauss-Seidel 调和插值与背景过渡像素 1px 羽化，在保证选区零残笔的同时保留气泡渐变与底纹。`ErasePagePlanner.writeMask` 统一按档位返回写入掩膜。`GlyphMasker.extrema` 线性滑动窗口同时用于渐变气泡的局部墨迹判定。旧 `BubbleEraser` 实现保留兼容类型，正式增强路径不调用旧形状回退。
- `EraseTransactions` 只连接共享同帧 OCR 成员、实际精细文字写入 Mask 相交或渲染已合并的成员；物理内部、保护带或排版框相交不再绑定独立段落。事务内任一缺失、未译、失败则该事务不擦；独立段落单独提交。`OverlayRenderer` 在私有底图上先计划排版与准备补丁，再完成擦除、背景、译文三阶段；异常或取消释放未交付结果，不重铺原图覆盖已擦区。
- **擦除与 Overlay 严格二选一（不叠加）**：擦除成功并提交的气泡一律为 `ERASED_NO_BG` 强制透明显示译文，不再按像素对比度触发 `ERASED_NEEDS_BG` 叠画半透明 `bgColor` 矩形（不做描边或反色干预）；仅擦除失败/拒绝的 `NOT_ERASED` 气泡由 `TranslationCover` 提供原始成员框并与旋转后的 `plannedRects` 组成同向 WINDING Path，按 `Manga_BG_Color` 的完整 ARGB 一次填充覆盖。全部背景先画，全部译文最后画。显示覆盖不能计为擦除成功；`MangaErase.covered` 与 `committed` 分别统计。
- 自动排版对单个、不倾斜、未合并的认证内部选择最多八个安全内接矩形，复用 `LayoutEngine`。按原段落框测量基准字号，只有不少于基准的 85% 且至少 8px 的候选可参与分配；候选不能侵入其他源组。`BubbleLayoutAllocation` 同时分配全部绘制项，候选冲突时回退完整原段落框，禁止事后取交集把文字挤成窄条。同气泡多个组不能都占最大内部；原文框和无译文成员另作占位。布局碰撞和对比度仅影响排版／背景，不再否决已验证字迹的擦除。`TranslationCover` 仅提取原文字的显示覆盖范围，不移动译文。极端手动大字或 OCR 本身重叠时仍提交译文并报告 `coverCollisions`。分配数据只由本次渲染持有，不保存 Bitmap 或会话状态。`ConnectedBubbleReaderTest` 可选回放完整页、原始载荷与几何，在 density=1/3.25 和 1x/2x 下检查两档实际提交，不能代替真机 Canvas 验收。
- `EraseTargetMapping` 从源坐标按实际目标尺寸映射像素中心，供 1x/2x、SR、导出和 Webtoon 采样底图共用；导出不预缩放 `TranslatedBubble`。目标补丁超过 6m 像素时安全拒绝。`ErasePlanCache` 有界且不持有 Bitmap，键含 OCR 帧、组、成员与策略；渲染指纹包含擦除档位和策略。
- 阅读器 `ReaderEraseSession` 按精确区域载荷和源像素 SHA256 绑定几何，`ReaderEraseGeometryStore` 单独保存完整原始名册与同代次组关系，使重开/重启后的已保存页仍可擦除，不修改 Room/JSON schema。epoch 阻止取消/重识别后的迟到提交；关闭仅清内存，新 OCR、失败、取消及删除记录使相关持久证据失效。没有私有几何的旧缓存继续显示译文但不授权增强擦除，也不重新 OCR。完整最终结果才擦除，半成品只显示进度。
- 聚焦行为验证见 `ErasePagePlannerTest`、`GlyphMaskerTest`、`EnhancedEraseRenderTest`、`ReaderEraseSessionTest`。可选 `EraseWholePageCorpusTest` 消费本地单次整页模型输出，检查生产 Mask/保护不变式；数量不代表召回，Robolectric 不代表 Android 视觉和性能通过。

### 气泡边界调试（M1）

- 开发者页 `Manga_Bubble_Boundary_Debug` 默认关闭；必须同时开启当前 PP-OCRv5/v6 调试。截图与导入阅读器共用调试分析；正式擦除独立由擦除档位控制。
- `render/erase/BubbleBoundaryAnalyzer` 只读源截图 ROI，使用 `TextRegionGroup.members` 四边形；`BubbleBoundaryGeometry` 记录源页整数 ROI 和局部像素 Mask，比例恒为 1:1，不使用排版扩框、不二次旋转。
- 内部与保护带独立；低置信只有原因和指标，不返回可用 Mask。泄漏、缺边缘支撑、多候选、成员覆盖不足、复杂底和超限为硬拒绝，不做形状回退。阈值集中在 `BoundaryPolicy`，日志带策略版本。
- 单 ROI 上限 60 万、单页累计 600 万像素。读取像素前统一规划：以 8 倍字号外扩为上界，先取单块预算内的最大整数外扩；整页仍超限时统一压低各组 ROI 面积上限，小窗口保持不变。最小外扩为 16；最小窗口仍超限时按原组顺序硬拒绝，页预算耗尽后后续块均拒绝，不跳块或扩大 ROI 重试。
- `debug/BoundaryDebugSession` 由服务持有，复用同帧分析：图层菜单里的 OCR 框、合并框、气泡内部、描边保护、文字 Mask 可任意多选叠加；擦除预览是控制行上的独立按钮/独立视图，开启后不叠任何标记。后台复制、分析、合成及裁剪遮罩，主线程上屏。帧代次/图层版本拒绝迟到结果，取消后等待工作实际退出才释放私有源图；显示图由调试控制器先解除 View 引用再释放。
- 回归仅 `BubbleBoundaryAnalyzerTest`、`BubbleBoundaryGeometryTest`、`BubbleBoundaryDebugIntegrationTest`。真实页、Canvas 效果和 Android 性能需用户实测；M1 视觉已获用户暂时确认，增强擦除和性能仍待用户实测。
- `boundary-v3.5-enclosed-text` 优先验证现代黑白闭合区域。局部栅格化原始成员，按文字周围背景选种，排除字腔；候选优先比较文字核心中的背景支持，仅核心没有有效背景时使用外围种子，避免小气泡外侧白底造成歧义。核心按原始四边形短边的 1/8 内缩；覆盖不满 95% 时允许独立字迹证明：成员中心在内部且存在已围合真实强字迹，原始四边形外部非底色必须与实际描边前景连通并位于原保护半径内，孤立外字仍拒绝。覆盖指标记录实际值，不把空白四角改算字迹或裁剪 Mask。只派生分析栅格，不修改 OCR 坐标、`unclip`、合并输入或内部 Mask。保留白色像素通道，1px 断口只在文字支持之外修补；ROI 按上述单块及整页预算一次规划，分析比例保持 1:1，不能用搜索窗口边缘冒充气泡闭合边界。触真实源页一侧或两侧的裁边气泡可继续按真实轮廓证据判定，触三侧及以上的开放背景仍拒绝；人工 ROI 边缘仍判泄漏，不扩大 ROI 或重试。
- 区分整组安全结果 `results` 与独立调试候选 `regions()`：跨气泡、夹入拟声词或个别成员越界时整组继续拒绝，但可显示逐成员通过的闭合区域。候选不代表擦除许可；生产计划仅使用通过整组安全验证的父结果。同一边界在整页图层只着色一次。
- 填洞要求 OCR 支持，或位于文字附近、大小符合字号的稀疏遗漏字形；不支持大幅插图、网点或渐变。背景稳定性只采样生长出的背景，排除填入的字形及与外部洪泛相邻的描边抗锯齿；内部网点灰边仍参与稳定性校验。紧致度过低或区域相对文字过大直接拒绝，防止把人物与分镜围住的背景当气泡。无 OCR 成员的气泡仍不能由本入口发现。
- `BubbleBoundaryDebugControls` 是截图与导入阅读器共用的单行浮动控制条/单块选择器；导入阅读器让页图铺满，控制器覆盖显示而不保留底部整块面板。图层菜单 5 项可多选、点选不关闭菜单：OCR 框画成员真实四边形（绿=有独立边界、红=无），合并框画成员框并集（青色 3px + `[组号] V/H×N`）；勾选严格生效——成员框只在 OCR 框勾选时画，编号只在 OCR 框或合并框勾选时画，选中组只额外画黄色 ROI，不强制成员框。缺 ROI 的拒绝组（`INVALID_GEOMETRY` / `PAGE_BUDGET_EXCEEDED`）仍画合并框/成员框/编号，不能整组跳过；非有限坐标的成员跳过绘制。描边保护填充 alpha 200，外沿另画不透明蓝实线。擦除预览是控制行上的独立按钮，独占视图，开启时禁用标记菜单、不与其他标记叠加；控制行按钮只留短标签（勾选数量在 contentDescription），避免 360dp/英文下挤压组选择器。文字 Mask 来自同帧 `ErasePagePlanner.planFromBoundary`，只显示正式计划接受的像素，拒绝组不补造 Mask。模型明细记录实际加载的规格与来源、输入尺寸、DET/REC 次数和阶段丢弃；未标注漏检与正式渲染失败不冒充已测指标。选区使用限宽、限高的锚定滚动列表，控件移除时关闭列表，不触发重新分析。默认不画未通过项，选中后才显示分析 ROI；部分通过组编号为橙色，不能把 OCR 框或 ROI 当气泡边界。尚未计算的指标显示横线；明细编号与图上编号均从 1 起。

### 竖排符号与 PP 识别内存

- `render/VerticalGlyphRules` 只决定竖排显示字形、旋转与位置；`VerticalTextRenderer` 在字符格内绘制。原文、译文共用，横排保持原字符；已有竖排字符不重复旋转，不改 OCR 输出或持久化文本。
- 竖排符号优先使用当前字体的竖排字形；缺字时尝试 Android 默认字体的对应竖排字形，只有没有竖排形式时才旋转原字符。逗号、顿号和句点在格内定位；字符格步距、气泡坐标及持久化文本不变。
- OCR 返回检测几何，不是真实字号。PP-OCRv5/v6 根据单行检测框估算原文字号并随合并结果传递；RT-DETR + MangaOCR 不调用 ML Kit 补框。自动模式由 `LayoutEngine` 按最终绘制区域、显示文本及用户间距寻找能容纳全文的最大字号，不把 OCR 字号或手动字号作为上限；合并区域的最小成员字号不能限制整段排版。自动模式全路径（含已擦除、未擦除降级及关闭擦除）统一叠加 `MangaFontSize.KEY_SCALE`（`0.7×..2.0×`）整体倍率，手动模式支持全气泡固定字号；若字号放大后超出原气泡框，按原宽高比向四周均衡外扩（最多 `1.85×` 且避让邻泡与画布边界，二分取刚好容纳目标字号的最小框），其中已擦除气泡额外以采样底色配合 `BlurMaskFilter` 绘制柔边虚化托底，未擦除气泡同步扩展 Overlay 背景框（气泡内放得下时不画外扩托底）。`mergeOverlap` 开或显示原文时不扩框。
- PPv5/v6 识别共用 `engine/PpRecRecognizer` 与 `PpRecBatching`：按补齐后的宽度分组，按配置批量识别，结果按原索引恢复。内存保护不得增加应用自定的内存预算、文字行尺寸阈值或主动拒绝门槛；只有真实分配失败才缩小当前批量重试。用户主动启用的整页尺寸过滤属于独立识别设置，在裁剪前执行，不参与内存保护或失败重试。
- ORT 1.19 的 `getFloatBuffer()` 会复制完整张量。识别使用预分配输出让 ORT 直接写入可复用的 direct 缓冲区，`PpRecCtcDecoder` 按偏移读取，不复制整个输出或逐张预测数组。每个 session/宽度首次用单行探测输出形状，释放探测结果后再分配输出；缓存不持有已释放的 session。
- Java `OutOfMemoryError` 与 ORT 实际分配失败转换为 `OcrMemoryException`，记录阶段、输入/输出形状、分配字节数、堆状态及原始异常；重试成功也保留失败日志。单行仍发生真实分配失败时结束本次翻译，不让异常逃出任务；增量管线重抛，不能返回 `NotApplicable` 后回退重跑。先结束并行 OCR，再回收裁剪图；普通 `runOCR` 同样在识别的 `finally` 回收自有裁剪图。

### 增量渲染（分批 OCR+翻译）

超过 6 个气泡时自动分批处理，首批翻译完立即渲染，减少用户等待时间。
- 触发条件：`Incremental_Render` 开启 + 气泡数 > 6
- 支持组合：RT-DETR-V2/MangaOcr、PP-OCRv5 独立模式、**PP-OCRv6 独立模式**（三者之外才 NotApplicable）
- 流程：检测 → 分批(2/5+3/5) → OCR第一批 → 翻译第一批+OCR第二批并行 → 渲染第一批 → 翻译第二批 → 最终渲染
- 上下文仅批次间使用：`forceContext=true` 强制开启，第二批能看到第一批译文；两批翻译完后回滚 contextHistory，不污染后续页面
- 正常漫画翻译不使用上下文（`forceContext=false` 时直接关闭）
- MangaOcr encoder 是批处理瓶颈（~3s），分批可提前显示部分结果
- ⚠️ **LlamaCpp 例外**：`IncrementalBatchPipeline.run` 对 `LlamaCppTranslation` 直接返回 `BatchOutcome.NotApplicable`——本地引擎不分批，走「一次翻译全部气泡 + 流式逐个显示」（避免多次 prefill 拖慢）。改增量渲染逻辑时不要破坏这个早退分支

**Debug 系统：** 关于页面可开启 4 个独立 debug 开关（RT-DETR-V2 / MLKit / PP-OCRv5 / PP-OCRv6），按当前 `config.detEngine` 决定走哪条 debug 路径。调试菜单为二级结构（一级标题带图标，二级开关无图标）。调试开启时，悬浮窗自动翻译入口直接提示先关闭调试；自动运行中打开调试会停止自动并提示。手动截图翻译仍进入调试视图。阅读器的自动/增量/长按模式菜单/双击自动/整章翻译入口同样只提示、不执行。

**PP-OCRv5 参数调节：**
用户可通过调试面板滑块实时调整 5 个参数（存 SharedPreferences，`PPOcrV5Engine.refreshParams()` 每次 OCR 前读取）：

| 参数 | 键名 | 默认值 | 范围 | 作用 |
|------|------|--------|------|------|
| 检测置信度 | `ppocr_det_box_thresh` | 0.3 | 0.01-0.5 | box_thresh，低于此值的检测框被丢弃 |
| 扩展比例 | `ppocr_det_unclip_ratio` | 1.6 | 1.0-3.0 | unclip 扩展，越大检测框越宽松 |
| 识别置信度 | `ppocr_text_score_thresh` | 0.5 | 0.1-0.9 | text_score_thresh，低于此值的识别结果被丢弃 |
| 大框过滤 | `ppocr_large_box_enabled` | false | 开/关 | 过滤占图片比例过大的检测框 |
| 丢弃比例 | `ppocr_large_box_ratio` | 0.6 | 0.3-0.8 | 大框过滤阈值（宽/高/面积占图片比例） |

- `DET_THRESH`（二值化阈值）= 0.1f，硬编码不可调，影响所有检测路径
- `DET_MAX_CANDIDATES` = 500（连通域上限）
- 调试面板默认折叠，含图例说明（绿=检测框、青=合并区、红虚线=检测丢弃、橙虚线=识别丢弃）
- ⚠️ **改这些默认值时必须确认它仍落在滑块刻度的格点上**（`MangaDebugSliders.SCALE_REGISTRY` 会影响 `MangaDebugSlidersTest` 报错）。滑块位置与取值走 `LinearScale(lo, step, max)`，规则见「调试渲染子包」一节

**⚠️ det 输入边长 32 对齐必须四舍五入（`PPOcrDetGeometry.alignTo32`，v5/v6 共用）：**
- 官方 RapidOCR 是 `int(round(x / 32) * 32)`（`.reference/RapidOCR-main/python/rapidocr/ch_ppocr_det/utils.py:100`）
- 曾写成 `(x / 32) * 32`（整数除法 = **向下截断**）→ **两轴各自最多白扔 31px**，且两轴独立、比例改变 → **图片被压扁**：

  | 框选 | 官方(round) | 截断（旧） | 后果 |
  |---|---|---|---|
  | 94x258 | 96x256 | **64**x256 | 横 −32% → `det=10` 碎框、乱码 |
  | 148x253 | 160x256 | **128**x224 | 各缩一成 → 「武部沙織」丢字 |

- **判别特征：框选范围放大就恢复正常** —— 尺寸越大，被截掉的固定份额占比越小。
  这既是定位手法，也是别把它误判成「坐标系偏移」的依据（实测日志里 框选 116x268 → 位图 116x268，逐像素吻合）
- 症状：竖排小字认不出、det 框数暴涨、每框只认出零散一两个字（「武部沙織」→「武框織」）
- 回归守卫：`PPOcrDetAlignTo32Test`（7 例，含日志实测的 4 组尺寸 + 全量扫描断言每轴偏差 ≤16px 且恒为 32 倍数）
- ⚠️ 这与 `limit_side_len` 无关：`maxSide ≤ sideLen` **不缩放**，畸变纯粹来自对齐那一步

**倾斜文字处理：**
PP-OCRv5 检测框可能倾斜（QuadBox 4 顶点非正交），全链路处理：
- **角度检测**：`atan2(topDy, topDx)` 计算顶部边与水平线夹角，±3° 内视为正交（angle=0）
- **方向判断**：用 QuadBox 真实边长（左高 vs 顶宽×1.5），不用 AABB（倾斜时 AABB 会误判）
- **fontSize**：用真实边长（横排=leftLen，竖排=topLen），不用 AABB 短边（倾斜时 AABB 会放大）
- **合并**：正交与倾斜成员都在共同文字轴上检查行列对齐、相邻间隙和整段一致性；倾斜成员另外限制角度差不超过 15°、字号差比不超过 0.25，不能仅凭距离合并错位段落。
- **渲染**：`canvas.rotate(angle, centerX, centerY)` 旋转背景+文字，正常 overlay 和调试 overlay 均支持
- **增量路径**：`recResultsToTextLines` 只有 AABB（裁剪后），无角度信息，沿用 AABB 启发式

**方向判定统一入口（`TextBlockInfo.inferredVertical()`）：** 优先级 `isVertical` 显式值 → cornerPoints **顺序无关**主轴判定（找较长对边对，按主轴 |y|>|x| 判竖/横）→ 近方形/退化交 AABB 宽高比兜底。
- ⚠️ **ML Kit 的 cornerPoints 顺序与文档不符**：按 TL,TR,BR,BL 固定下标取边，竖排方块（高197宽28）的 pt0→pt1 恰是长边 → 被当"宽"误判横排（排查时日志 `detectBubbles: block='...' bbox=...h71 w24 → vertical=false` 里的全是要判竖排的列）。必须用顺序无关算法。
- 所有 ML Kit 路径统一走它（勿再各写一份 AABB 宽高比）：`BubbleDetector.detectBubbles`(两个重载) / `DetectionBridge.ocrToBubbleRegions` / `MangaSpatialGrouping.textBlocksToBubbleRegions` / `MangaFloatingService` inline block→BubbleRegion。

### 截图几何与结果对齐

`DisplaySize.geometry()` 提供默认显示屏的宽高、真实旋转角度和密度；Android 11+ 不使用 Activity 兼容窗口或历史框选窗口的尺寸。`DisplayGeometryMonitor` 检测完整几何变化，包括宽高不变的 180° 翻转。

每帧携带不可变 `ScreenshotMapping` 和请求编号；旧请求、旧几何及越界裁剪直接作废。普通结果、缓存回显、原文／译文切换和复制气泡均以这份映射定位，不读取翻译结束时的 `cropRect`。裁剪图与结果窗口必须使用相同整数边界，复制只平移该帧坐标，不再缩放。

截图结果按物理像素 1:1 显示。`AlignedResultGuard` 在绘制前核对完整显示几何、实际窗口尺寸和原点，不匹配则取消任务并撤下浮层。缓存中的旧 OCR 位置还要求源像素和裁剪边界完全一致，否则重新检测；文本译文缓存仍可命中。

结果切换后台渲染持有独立原图副本，关闭或转屏后不再回填。测试：`ScreenshotGeometryTest`、`AlignedResultGuardTest`、`ShooterGeometryTest`。

**受限区域截图：**
- 系统 `takeScreenshot()` API 对受限区域（DRM/安全应用、相册/银行/支付）返回 `onSuccess` + 全黑 bitmap 或无文字图片
- 此检测已移除（之前用的 `isRestrictedScreenshot()` 因大面积白底/黑底误判严重已删除）
- 提示信息在 FAQ Q10 说明

**统一框选确认按钮：**
- 游戏翻译和漫画翻译共用 `CropView` 内置确认按钮
- 按钮绘制在框选框底部，跟随框选区域实时移动
- 框选初始位置：`CropView.setRectCentered()` 延迟到布局完成后用 view 自身尺寸计算居中（游戏 90%×35%，漫画 80%×60%）
- 框选触点响应区域：50px 半径（`POINT_RADIUS = 2500`）

### 图片直传模式（悬浮窗）

`TranslationExecutionMode.isImage` 为真时，`MangaFloatingService` 的截图流程在
`processMangaScreenshotCancellable` 开头、调试/缓存/检测之前分流到
`processMangaImageScreenshot`：不初始化 OCR/检测引擎、不拿 `OcrLock`，整张截图交给
`ImageTranslatorFactory` 创建的当前图片接口。

- 自动翻译仍用 `MangaAutoTranslateEngine` 的 pHash 门控，稳定后才上传；成功后更新
  `lastTranslatedHash/lastTranslatedTime` 并重新排下一次检测。
- 接口返回 `ImageTextBlock` 时映射为 `TranslatedBubble`（矩形、竖排方向、估算字号），复用
  `renderAndShowMergedOverlay` 上屏并保存缓存；只返回文本（腾讯无坐标/自定义）时用
  `TranslationResultView` 文本结果窗口（`showTextResult`），不伪造气泡。
- 图片请求用 `TranslationBusyRegistry.Token` 登记，取消/迟到回调都能幂等释放；模式/图片接口
  pref 变化时 `rebuildTranslatorForMode()` 停自动、重建接口，切回文本模式再补初始化 OCR。
- 写历史/缓存时的翻译器名走 `translatorDisplayName()`：图片模式落「图片翻译：<接口名>」，
  不能套 `TranslateUtils.buildTranslatorDisplayName`（图片模式没有 `translatorText`、det/ocr 也没参与，
  会写成「Unknown · PP-OCRv6+PP-OCRv6」）。
- 每次上传在 `starflow.log` 留两条 `ImageTranslate` 日志（`ctx=manga-overlay`）：开始与结束
  （`✓/✗/⏹`），失败带 `stage`/服务商 `code`/`http`/耗时/上传尺寸与字节数。别在服务里再补一条同义日志。
- 悬浮窗语言切换在图片模式只循环图片接口语言表 ∩ 常用语言，不经过 `OcrEngineManager`。

## 漫画翻译（自动翻页）

**状态机（`manga/state/MangaAutoTranslateEngine.kt`，不是 `MangaFloatingService`）：**
```text
IDLE（等变化）──sim<0.95──→ MOTION（等稳定）──连续2次sim≥0.95──→ STABLE（翻译）→ IDLE
```
- IDLE：`500ms` 兜底 + 事件即时唤醒（录屏由 `Shooter` 帧到达回调、无障碍由 `AccessibilityEventHandler` 滚动/内容变化事件触发 `onFrameActivity()`）；比较 `currentHash vs lastTranslatedHash`，录屏 `frameSeq` 未变时零拷贝跳过
- MOTION：录屏 `200ms` / 无障碍 `350ms` 快检，自动检测路径不睡 `150ms` 也不闪烁关闭进度条；连续 2 次一致即稳定
- STABLE 重截策略：框选模式且悬浮球与状态提示条均不与裁剪区重叠时直接复用当前帧；全屏或有重叠时，录屏隐藏浮层后走 `captureFreshFrame` 等下一 VSYNC 帧，无障碍按 `ScreenShotAccessibilityService.lastSuccessElapsedMs` 仅补齐剩余 350ms 冷却；256-bit 扩展哈希延后至确认翻译后在后台线程计算
- 失败恢复：无障碍截图失败/限流经 `ScreenshotManager.failuresFor(MANGA)` 重置 `isProcessing` 并退避重试
- 手动翻译标志 `isManualTranslating`：自动翻译中点击悬浮球 → 跳过 pHash 门控，强制翻译

**关键变量：**
- `lastTranslatedHash` / `previousScreenshotHash` / `isManualTranslating` — 都在 `MangaAutoTranslateEngine`
- `translatedRegions` — 区域级翻译缓存，已搬到 `manga/state/RegionCacheManager.kt`；⚠️ 判重**不是** IoU（`REGION_IOU_THRESHOLD` 早已零引用），实际走文本相似度 `findFuzzyMatch`；TTL 仍是 5 分钟

## 低分辨率页面的译文清晰度

用户口径：「导入分辨率较低的漫画时，翻译后渲染回漫画的**文字**也会变模糊」。
完整分析见 `sr/CLAUDE.md` 同名一节；**这里放一份是因为改的是 `render/OverlayRenderer.kt`，
而 `sr/CLAUDE.md` 只在动 `sr/` 时才会被读到。**

**根因（两条代码事实）**：
1. `OverlayRenderer.kt:98` —— `val result = original.copy(ARGB_8888, true)`：输出位图**尺寸 == 原图**，
   气泡白块与译文按**源分辨率**栅格化。800px 宽的页，字形就按 800px 的尺度烧进像素。
2. `ui/viewer/ZoomableImageView` 用 `imageMatrix`（`postScale`/`fitCenter`）缩放**整张位图**
   → 低分辨率页拉到屏幕宽（800→1080 即 ×1.35）时，文字是被插值放大的像素。

⇒ **超分救不了这条**：超分跑在 OCR 之前，文字是超分**之后**才画的。底图清晰了，文字该糊还是糊。

**修法（已实现；关键事实：Canvas 绘制时字形按当前 CTM 的有效缩放栅格化）**：
让文字在"已被放大的坐标系"里落笔即天然清晰，**不需要**放大位图或超分。

- `OverlayRenderer.renderOverlay(..., renderScale: Float = 1f)`：
  输出位图改为 `w*s × h*s`；开头 `canvas.scale(s, s)`；所有绘制坐标沿用原坐标系
  （字号/字距自动跟着放大）；底图用 `drawBitmap(original, null, RectF(0,0,w*s,h*s), filter)` 画
- `renderScale` = 显示宽 / 页图宽，**夹到 `[1f, 2f]`**（×2 是 4 倍像素，防 OOM）
- ⚠️ **调用点必须分类**：阅读器上屏（`ReaderTranslationController` 的渲染）传实际显示比例；
  **导出（`renderForExport`）/ `MangaViewerActivity` / `HistoryFragment` 一律传 1f**
  —— 它们不吃屏幕分辨率，而且 `BitmapLruCache` 按 `entryId` 缓存、放大尺寸会白占内存
- 回归：`OverlayRendererTest`、`LayoutEngineTest`（**排版不能变**，只是栅格化分辨率变）

**不要选**「在 `ZoomableImageView` 上另叠一层 overlay View」：要把气泡 + `LayoutEngine` 计划搬到
View 层并与 `imageMatrix` 逐帧同步，改动横跨 `ReaderAdapters`/`ZoomableImageView`/新 View/控制器**四处**，
收益与上面这个单参数改动**完全相同**。

**实施结果（2026-10，两次修订后定稿）**：`OverlayRenderer.renderOverlay` 末尾参数 `renderScale: Float = 1f`
（**带默认值 → 调用点零改动编译通过**），夹取 `[1f, MAX_RENDER_SCALE=2f]`。

倍率取值规则（**唯一来源 `manga/render/OverlayRenderer.kt` 的 `readerRenderScale`**）：

```text
上屏倍率 = max(显示倍率, 超分底图倍率)      显示倍率 = 显示宽 / 页图宽
```

- ⚠️ **不能只按显示宽度算**（曾经的写法）：页图比屏幕宽时显示倍率夹到 1，而
  `outW = 坐标空间宽 × renderScale` → `outW` **小于超分底图宽** → `OverlayRenderer` 走
  「重采样铺满」分支，把 2x 底图压回源尺寸 —— **超分的像素一个都进不了画面**
  （2026-10 真机：「超分有记录、产物 2160×2808 明明更大，两态切换毫无变化」）。
  抬到 `baseScale` 后 `outW == 底图宽`，命中 `fillBase = false` 的 **1:1 零重采样**分支。
- ⚠️ **也不能写死 2f**（更早的写法）：输出是 `页宽 × renderScale`，×2 就是 4 倍像素，
  而多数漫画页本来就比屏幕宽 → 白占内存。
- 无超分底图时 `baseScale = 1f` → 与原行为**完全一致**。
- 守卫：`OverlayRendererBaseScaleTest`（尺寸契约 + `srBase_mustRaiseTheRenderScale_otherwiseTheBaseIsResampledAway`
  的算式）+ `SrReaderWiringTest.onScreenRenderScaleAccountsForTheUpscaledBase`（接线）。

⚠️ **环境限制（别再试）**：Robolectric 的 Canvas **既不兑现 `canvas.scale()`，也不兑现
`drawBitmap(src, srcRect, dstRect, paint)` 的目标矩形**（实测 2 倍输出右下角全透明、白块位置不放大）。
所以「文字变清晰」**只能真机验证**，单元测试锁不到它；「排版不变」由构造保证（该分支没动任何绘制坐标）。

## 原生 OCR 取消与占用

ONNX 推理统一走 `OcrExecution.run`，取消信号随协程上下文传入 PP-OCR、RT-DETR 与 MangaOCR；同步解码循环也要检查取消。`NativeOperation` 发送终止信号后等待原生返回，返回前不关闭输入、输出或运行选项。ML Kit 每次请求持有独立输入和识别器，SDK 完成后回收，取消调用方不能提前回收 SDK 正在读取的图片。

`OcrLock.acquire` 必须传实际执行任务及来源。心跳由锁持有者生命周期管理；取消中的原生任务不能被超时自愈抢占，任务真正完成后自动清理残留。自动阅读器在 OCR 完成后释放锁，文本推理使用本地翻译协调器。

## 异步取消与位图所有权

- `TranslateUtils` 等待异步回调时，取消路径可能不再收到引擎回调，必须由既有取消检查结束等待。看门狗与回调竞争同一 continuation 时用原子单次取出，避免重复恢复。
- `TranslationCancelledException` 和协程 `CancellationException` 继续向上传递，不当作识别失败触发回退 OCR；取消标志贯穿渲染与保存，过期结果不能写库或上屏。
- `OverlayRenderer.renderOverlay` 从源位图生成独立渲染结果。派生位图与异步渲染尚在使用时保留源图；切换渲染前取消旧任务，源图在其最后一个使用者退出后回收。
- 复制模式和缓存结果仍使用当前帧的不可变映射。独立 WindowManager 窗口的触摸反馈由自身处理，不依赖 Activity 窗口焦点。
- **WindowManager 窗口登记生命周期（硬约束）**：`windowManager.addView()` 会**同步**将视图登记到 `WindowManagerGlobal.mViews`（二次 `addView` 直接抛 `IllegalStateException: has already been added`），但 `View.isAttachedToWindow` 要等到下一次 Choreographer 遍历才变 `true`。严禁单靠 `isAttachedToWindow` 判断原地换图或决定是否 `removeView`（关闭原文擦除等快速连续渲染会在首帧 attach 前命中并污染状态）：必须以显式登记状态（如 `isResultOverlayAdded` / `ballViewAdded`）配合 `isViewInWindow(view)`（`view.isAttachedToWindow || isViewAdded(view)`，且 `isViewAdded` 须先判 `layoutParams is WindowManager.LayoutParams`）作为准入与移除依据；原地换图路径在 `showCopyButton = true` 时必须同步补出复制按钮；流式局部渲染与批次渲染通过单调 `overlayRenderEpoch` 防迟到回填，且 `IncrementalBatchPipeline` 的 `host.onBatchResult` 必须与 API 失败捕获隔离，避免渲染异常吞掉已成功的译文批次。回归：`MangaFloatingOverlayLifecycleTest`。
