# 翻译服务模块

> 范围：`translate/` 当前实现约束。跨模块规则见根 `AGENTS.md`/`CLAUDE.md`。

## 翻译执行模式

`TranslationExecutionMode`（pref `translation_execution_mode`）：

| 值 | 模式 | 行为 |
|---|---|---|
| `TRANSLATE(0)` | 文本翻译 | 本地 OCR → 文本翻译 |
| `OCR_ONLY(1)` | 仅 OCR | 只识别上屏/落库原文 |
| `IMAGE(2)` | 图片直传 | 整图交云端图片接口，**不取 `OcrLock`、不加载本地 OCR/检测模型** |

- 旧键 `Translate_Mode` 仅镜像：`set()` 同写（图片=1，其余=0）；新键缺失且旧键=1 才迁移。业务只读 `isImage`/`isOcrOnly`。
- `ImageTranslatorFactory` 按 `Pic_API` 建实例、每宿主自持；不回收调用方位图，只回收 `ImageUpload` 缩略副本与临时文件。
- 百度/腾讯坐标为**上传位图空间**，`scaledToOriginal` 映射回原图；自定义仅 JSON 文本，`blocks` 恒空。
- 自定义 JSON 路径支持**对象属性+数组下标**（`data.list[0].text`、`a[0][1].b`），见 `translationapi/customtranslation/JsonPathParser.kt`，文本/图片共用；不得退化为按 `.` 切分只认 `JSONObject`（数组译文报 Invalid JSON path），守卫 `JsonPathParserTest`。
- ⚠️ **同宿主图片请求必须串行**：`cancelTranslation()` 取消实例上**全部在飞请求**（无单请求句柄）；四路径现串行，若并发 N 须每请求独立实例，否则误杀/永久挂起。
- 结果：游戏/视频走 `TranslationResultView`；漫画有坐标用 `TranslatedBubble`/`OverlayRenderer`，无坐标用文本结果；小说插图有坐标写 `NovelImageTextBlock`，否则 `plainText`+弹窗。
- 语言表用 `getLanguagesList(..., forImage = true)`；文本翻译页/小说正文**必须 `forImage = false`**。
- 异步请求经 `TranslationBusyRegistry`（`begin()` 幂等 `Token`）登记；`OcrLock`/章节/图片请求中拒绝切模式；切换后重建并释放旧实例。

### 图片直传的日志与排障

失败几乎都在一次 HTTP 往返内，用户只能导出 `starflow.log`（`LogCollector.MAX_ENTRIES` 滚动）。百度/腾讯/自定义**不用 `android.util.Log`**，统一 `ImageTranslationLog`，tag `ImageTranslate`。

**每条请求恰好两行**（`Session` 收尾，`ok/fail/cancelled` 只生效一次）：

```text
✗ provider=custom#1 ctx=novel image=pic.jpg stage=provider code=54001 http=200 1870ms msg="..."
⏹ provider=tencent ctx=game 1200ms
```

| 字段 | 含义 |
|---|---|
| `provider` | `baidu`/`tencent`/`custom#<序号>`，**不随界面语言变** |
| `ctx` | `reader page=N`/`novel image=<文件名>`/`manga-overlay`/`game`/`factory` |
| `stage` | `config` 未配置 / `encode` 编码失败 / `request` 构造失败 / `timeout` / `network` / `http` 非 2xx / `empty` 空 body/结果 / `parse` 结构不符 / `provider` 服务商拒绝 |
| `code`/`http` | 服务商错误码（百度 `error_code`、腾讯 `Error.Code`）与 HTTP 状态；无则 `-` |
| `bytes`/`ms` | 上传 JPEG 字节（`ImageUpload.encodeJpeg`，质量 95）与耗时 |
| `lang`/`src`/`upload`/`scale` | 请求行字段：语向、原图尺寸、上传尺寸、缩放比 |
| `blocks`/`textOnly`/`chars` | 坐标块数、是否仅文本、译文长度 —— 判断「有坐标没画出来」 |

- **凭证/图片永不入日志**：消息与响应预览统一过 `TranslationResponseDiagnostics`（`api_key`/token/password 打码，截 240 字）。
- **未发请求也留痕**：`configMissing(...)`、`prepareFailed(...)`；`configMissing` 按**宿主+原因** 30s 节流，否则未配置时每页一条、一章刷满 300 行。
- **取消记 `⏹` 不记失败**；`CancellationException` 继续上抛（渲染/落库据此判断“别写库”）。
- **看日志**：`ImageTranslate` 过滤 → `ctx` 定位 → `stage=provider code=...` 查服务商码；`timeout`/`network` 查网络；`parse` 才是格式变化，用 `msg` 预览对照文档。
- ⚠️ **字段名是排障契约**：改名同步 `ImageTranslationLogTest`（两行结构+脱敏）与本表；**不按像素/文字块打日志**，300 行窗口易被冲掉。

## 简繁转换（离线替换表，`translate/cc/`）

**简体 ⇄ 繁体不走翻译模型**：用 OpenCC（Apache-2.0）词典替换。表**不打进 APK**，由「设置 → 翻译模型配置 → 简繁转换表（离线）」按需下载（1.2 MB / 8 个 txt）。

### 数据与下载

| 项 | 值 |
|---|---|
| 文件 | `STCharacters`/`STPhrases`/`TSCharacters`/`TSPhrases`/`TWPhrases`/`TWPhrasesRev`/`TWVariants`/`HKVariants`（.txt） |
| 条目 | 59,731；原始 UTF-8 1,200,718 B（`STPhrases` 占 1.0 MB） |
| 落盘 | `getExternalFilesDir("cc")`（`CcPack.DIR`） |
| 清单 | `assets/models/downloadinfo.json` 的 `ZH_SCRIPT_CC_GROUP`；`ModelKey.ZH_SCRIPT_CC_GROUP(4001)` |
| 来源 | 固定 commit `CcPack.COMMIT` 的 `raw.githubusercontent.com/BYVoid/OpenCC/<sha>/data/dictionary/...`；**改表必须换 SHA 并同步 MD5/大小** |

- 文件**逐字保留上游内容**（含许可头）；`CcPackCatalogTest` 钉 8 个文件名、体积、MD5、`CcPack.TOTAL_BYTES`（不符即「判损坏→删除→重下」死循环）。
- 下载走 `download/` 既有管线，**不新写**；`baseDirFor`（Repository/Service **两份**）与 `displayName` 是穷尽 `when`，改 key 编译失败。

### 链路（等价 OpenCC config，**必须分层**）

| 语向 | 步骤 |
|---|---|
| 简 → 台 | `STPhrases+STCharacters` → `TWPhrases`（用词，可关）→ `TWVariants`（字形） |
| 简 → 港 | `STPhrases+STCharacters` → `HKVariants` |
| 简 → 通用繁 | `STPhrases+STCharacters` |
| 台 → 简 | `TWPhrasesRev`（用词回退）→ `TSPhrases+TSCharacters` |
| 港/通用繁 → 简 | `TSPhrases+TSCharacters` |

- ⚠️ **用词表不能塞进第一遍**：`TWPhrases` 键是繁体（`軟件→軟體`），简体 `软件` 首遍只命中 `STPhrases`（`软件→軟件`）；用词层须首遍出繁体后再扫（OpenCC `s2twp` 多步 `conversion_chain`）。
- ⚠️ **香港只有字形**：无官方港式用词包，`HKVariantsRev` 为构建期产物；`zh-HK → zh` 不还原 `衞/綫/説`；语言表只有 `zh` 与 `zh-TW`。

### 判定与接线

- `ScriptVariant.kindOf/directionOf` 是**唯一判据**：简体 `zh/zh-CN/zh-SG/zh-Hans*`、台湾 `zh-TW/zh-Hant-TW`、香港 `zh-HK/zh-MO`、通用 `zh-Hant`；`auto` **不转换**（原文可能已是繁体，s2t 会改坏 `干→幹`）。
- `ChineseConversionTranslation` 是**逐请求**路由器（主页可切语言，阅读器按行传源语言）；**延迟创建委托**，简繁请求不实例化 NLLB/LlamaCpp/在线 API。
- 工厂：`TranslatorFactory.create` 开关打开时返回路由器。⚠️ **仅当前偏好语向即简繁**才延迟；其它语向仍在建对象时预建，否则「未配置/未下载/缺凭据」的报错时机与 `null` 返回会变；简繁时 `LlamaCppSharedHolder.releaseIfNotCurrent(null)`。
- 目标表：`getLanguagesList(type=2)` 在表**已下载**时补 `zh`/`zh-TW`，未下载不补（NLLB 会报不支持）。热生效键并入两悬浮服务重建分支与 `NovelEngineConfig.KEYS`；`engineLabel` 显示「简繁转换表」。

### 未下载 / 被删除的降级

工厂不接管 → 原引擎照常；首次「简繁+表缺失」用 `showSticky` 提示一次（`cc_need_download_hint_shown`），不打断；无引擎返回 `cc_engine_missing` Error。

### 本地重计算语义（`LocalHeavyAware`）

`LocalTranslationEngine.isLocalHeavyEngine()` **先问接口**：答「语向非简繁 && 引擎是本地」。简繁毫秒级，**不占 `LocalTranslationCoordinator`**（否则超分时误提示「等待其他翻译」）；真交本地模型才占锁 + stall 超时。

### 性能与日志

- 整文件解码 `CharArray` 手工扫描（**不得回退 `readLine()`+substring**，5 万行多花几百 ms）；紧凑 `CharArray+偏移索引`（~1.2 MB，`HashMap` ~6 MB）；实测 `STPhrases` 30 ms、`STCharacters` 13 ms。
- 预热：路由器创建与下载完成后各一次（`ChineseScriptConverter.warmUp`）；tag `ChineseConv`/`CcTranslate` 只记加载与失败各一行。

### 守卫

`ScriptVariantTest`、`CcTableTest`、`ChineseScriptConverterTest`（词优先/台港字形/用词开关/双向/fail open）、`ChineseConversionTranslationTest`（不建引擎/延迟委托/降级/取消）、`CcPackCatalogTest`、`TranslateToolsScriptTableTest`。

## 自动翻译

**翻译中单击悬浮球（游戏/漫画）**：手动时无部分结果 → 直接终止；有部分结果 → 弹「停止/继续」。自动开启且翻译中 → 只提示（终止=双击关自动）；空闲 → 强翻当前页。强制关自动时在途结果丢弃。标志 `partialRenderShown`/`partialResultShown`（上屏才置）；`translationCancelled` 贯穿保存，取消不写库。

### 游戏翻译（像素驱动）

核心：`AutoTranslateEngine.kt`、`FloatingBallService`、`GameOcrEngine.kt`、`PixelCompare.kt`、`GameDebugOverlay.kt`。

- **语言**：悬浮菜单内嵌「源语言 ⇄ 目标语言」条（`FloatingLanguageMenuController` + `FloatingLanguageCatalog`），与主页共用 `Source_Language`/`Target_Language`；自动翻译中禁切；互换一次原子写回两键，并清空 LRU/最近结果、刷新历史语向快照。语言变化时游戏侧清 `AutoTranslateEngine` LRU 并重置 `lastTranslatedSource`，漫画侧重载 `config` 与区域缓存。
- **状态机**：`IDLE`（跳过 OCR）→像素变化→`CHANGED`→稳定 1 帧→`STABLE_1`→稳定 2 帧→`STABLE_2`（OCR）→`IDLE`；`pixel_stability_check` 默认关（关=变化即触发）。
- **像素/缓存**：`PixelCompare` YIQ 差异、≤64k 采样、`diffThreshold` 1%；自动模式「像素静止跳过 OCR → 内存 `LruCache(20)` → Room `findGameCache`（跳过空译文 `OCR_ONLY` 行、按 `historyId` 刷自身 `page_cache.lastAccessedAt`）」，手动模式同享 `GameManualFrameCache`（同画面像素快检免 OCR）+ 内存 LRU + Room DB；切语言/API/OCR/框选/文本脚本统一失效缓存并重置 `IDLE` 像素基线。守卫 `GameCachePipelineTest`。
- **调度**：录屏 150ms、IDLE 3s 后 500ms；无障碍 400ms、失败退避 500→800→1200ms；`Game_Pixel_Similar_Threshold` 1%。
- **OCR**：ML Kit/PP-OCRv5/v6；RT-MANGA 在游戏/视频固定纯 ML Kit；切换 v5→v6→ML Kit，旧编号 `2` 迁移。
- **竖排**：`Game_Text_Direction` 每次现读，仅 PP-v5/v6 生效。⚠️ 游戏方向进不到 `verticalScanFlowIsLr`（只有漫画 `refreshParams` 写），最终由 `toReadOrderText` 覆盖 —— 最终序正确，但两设置相反时内部打架；修法为显式传 `runOCR`，未做。

**TranslationResultView**：`FrameLayout`+TextView+锁定/关闭；默认可拖、锁定不可拖；关闭后再点显缓存或重翻；自动翻译中临时关闭会恢复、且不能关。无 alpha 开关（半透明是 `Floating_Ball_Alpha`；漫画穿透是 `isCopyMode`）。

**上屏唯一入口 `showGameResult()`**：自动 LRU/自动 DB/手动 DB/`translateByText`/`translateByPic`（`source=null`）五路都走它；负责 `GameRecentResultQueue`（仅译文）、`renderResults`、`showResultView`。失败、`onPartial`、仅 OCR 原文不进最近列表。

**最近多条**：`game_recent_results_enabled` 默认 false，`count` 默认 3（1..5）；多条只画译文，分隔用 `LineBackgroundSpan` 按 `layout.width` 画满宽实线。「显示原文」仅单条，多条时由 `syncResultSettingsAvailability` 灰掉；单条用 `lastRenderedSource`，非 `lastTranslatedSource`。队列仅本会话、不落库。守卫 `GameRecentResultsTest`。

**游戏分屏**：`game_hide_result_overlay`（默认 false）=**永不显示**（`showResultView()` 首句返回），非「翻译中隐藏」；四调用点自动跟随。开着时不能复制/重翻，流式不上屏 ⇒ `partialResultShown` 不置位 ⇒ 单击直接终止；多条设置失效。⚠️ `translateByPic` 不写历史，隐藏时无处可见；刻意不补（`sourceText=null` 无法去重、导出原文为空、`saveToCache` 会挤掉别历史）。

**手势/前置**：`BallAction` 互斥、冲突互换；长按 300ms；自动翻译前必须框选（`mRectF != null`）。

## 用户自定义「翻译前 / 后处理」脚本

个性化页「文本预处理与后处理」，键与模板在 `translate/TextTransformScripts.kt`：

| 键 | 默认 | 语义 |
|---|---|---|
| `text_transform_enabled` | `false` | 总开关；关闭时完全不碰脚本 |
| `text_transform_pre` | `return s;` | 原文脚本：送进引擎的文本 |
| `text_transform_post` | `return s;` | 译文脚本：引擎译文 → 上屏/入库译文 |

执行器 `translate/TextTransformer.kt`（Rhino）。接线仅 `FloatingBallService.preprocessSource()`/`postprocessTranslation()`，关闭时原样透传。

**硬约束**
- ⚠️ **必须 `Dispatchers.Default`**：`translateByText` 由主线程截图 collector/点击回调进入、成功回调在 Main；故其为 `suspend`，前后处理各 `withContext(Dispatchers.Default)`，非协程回调用 `lifecycleScope.launch`。不得改回同步。
- ⚠️ **前处理只改喂给引擎的文本**：缓存查找、历史 `sourceText`、LRU、AI 上下文仍用**原始 OCR 原文**，否则与库中原文不符 → 同画面每轮「未命中」反复重翻。
- ⚠️ **只处理最终译文**：`onPartial` 不处理（逐段套用得半截结果），仅最终 Success 一次；结果随 `saveTranslationToCache`/LRU 落库，改脚本后旧画面仍走旧缓存。
- ⚠️ **脚本失败按原文返回**（`apply` catch + `LogCollector.w`）：前后处理结果为空且引擎译文非空时退回上一级；返回 `undefined`/`null` 也按原文，防字面量入引擎。
- ⚠️ **超时保护有边界**：全局 Context 工厂指令计数回调（`initGlobal` + **必须** `optimizationLevel=-1`）。拦得住纯 JS 死循环，**拦不住**单条指令内 Java 耗时（灾难性回溯、`'x'.repeat(1e9)`）；锁用 `tryLock`，卡死后等一个超时即按原文返回。
- ⚠️ 不用 `Context.compileFunction(...)`：它不把源码当函数体，`return s;` 报 `EvaluatorException: invalid return`；现包 `function __starflow_transform(s){...}` 再取函数。
- 作用域 `initSafeStandardObjects()` + `ClassShutter` 全拒；范围仅 `translateByText`（漫画批翻、小说章节、`translateByPic` 未接）。
- **release 实测**：Rhino keep 规则在 `minifyEnabled=true` 下出错只表现为「脚本静默不生效」，debug 正常不算验证。

## 全局状态浮层 `TranslationStatusOverlay`

显示入口复用芯片时必须确保窗口已附着；被系统移除或 `updateViewLayout` 失败后走既有重新附着，不能只信内存标志。`showSticky` 自动到期，`dismiss()` 保留 sticky；并行提示按句柄移除。

进程级单例 + `TYPE_APPLICATION_OVERLAY`，游戏/漫画/无障碍/阅读器/小说共用（竖直堆叠最多 3 条，超出排队）。位置/时长读 `Status_Position`（top/center/bottom）、`Status_Duration`（默认 2000ms），总开关 `status_overlay_enabled`。

| API | 语义 |
|---|---|
| `show(text)` | 追加一条（autoDismiss） |
| `showImmediate(text, autoDismiss)` | **替换**最顶部一条（进度/状态；`autoDismiss=false` 常驻到被替换） |
| `showError(text, autoDismissMs = null, sticky = false)` | 红底可点击复制。**默认常驻**；`autoDismissMs` 到点消失（阅读器本地文件丢失等）；`sticky` 登记 `stickyChips`，`dismiss()` 清屏时**保留**（否则 `onDestroy` 清屏吃掉刚发的报错） |
| `showSticky(text)` | 普通提示，存活期内不被 `dismiss()` 清掉（转屏通知） |
| `showRunning(text, toastIfUnavailable = false)` / `removeRunning(id)` | 追加「进行中」芯片（不替换顶部、不自动消失），返回句柄供精确移除；用于「正在超分…」等必须并存的连续状态。`toastIfUnavailable` **仅用户主动点击那一路**传 true（一次一条，退化 Toast 不刷屏）；批量/自动保持 false |
| `setTopScreenY(screenY)` | 提示条**顶边对齐屏幕坐标**（像素）。阅读器用它紧贴章节胶囊下沿（不改 `Status_Position`，`getLocationOnScreen` 实测下沿+2dp），`onStop` 传 null 恢复；`READER_TOP_OFFSET_DP = 66` 是胶囊未布局时的兜底。 |
| `dismiss()` / `release()` | 清屏（保留 sticky）/ 释放容器 |

- ⚠️ **参数是屏幕坐标，不是 `LayoutParams.y`**：悬浮窗被 WMS 内缩（`parent` 顶边 138px），阅读器是整屏窗口（视图==屏幕）。宿主按 `pill.bottom` 推、浮层按窗口 y 用，差 138px（≈42dp）；此区**一律用 `getLocationOnScreen`**。
- ⚠️ **内缩量只能量不能算**：沉浸全屏时 `statusBars` 报 0 而 `parent` 仍 138，无公开 API。`calibrateTopOffset` 用 `getLocationOnScreen()[1] − 上次 LayoutParams.y` 测量后重下发，上限 3 轮。守卫 `ReaderTopPillInsetTest`。
- ⚠️ **`showRunning` 唯一理由是「并存」**：`showImmediate` 替换顶部、`show` 自动消失、`showSticky` 收尾清不掉。语义=追加+不自动消失+按句柄移除；不进 `stickyChips`（`dismiss()` 兜底）；槽位满先挤最旧同类芯片，不动普通/进度；芯片被 `showImmediate`/`showError` 改写时自动摘句柄。守卫 `TranslationStatusOverlayTest`。
- ⚠️ **`canDraw(context)` 必须调用方判**：无权限时静默失败，调用点须退回 Toast；阅读器唯一出口 `MangaReaderActivity.notifyUser`。
- ⚠️ **`showImmediate` 替换、`show` 追加**；退出宿主必须 `dismiss()`（系统窗口否则仍挂其他应用上方）。

## 双模式截图

`Screenshot_Method`（关于页）：**MediaProjection（默认）** 弹窗授权、每次启动需授权；**AccessibilityService** 手动开启无障碍、永久有效。

⚠️ **无障碍截图依赖 API 30**：`takeScreenshot()` 自 Android 11。Android 10（含 API 29 底层的 HarmonyOS 3.0 老机型）只能录屏：`checkScreenshotMethod()` 在低版本遇 `Screenshot_Method=1` 弹窗拦截并引导手动切换，**不静默回落**（不改偏好，服务仍按存储值建 provider）。

截图/框选/漫画结果共用默认显示屏同一物理像素空间。Android 14+ 请求整屏 MediaProjection，`Shooter` 每次取帧核对旋转角、尺寸、密度、投影内容尺寸；180° 翻转重建缓冲清旧帧，失败不得返回旧帧。`imageListener` 只在 `listenerThread` 持有最新 `Image`（`maxImages=3`，零分配/拷贝）；自动检测走 `captureLatestFrame`/`captureLatestCropped`（未变返回 `Unchanged`），手动/藏球重截走 `captureFreshFrame`。

截图结果带唯一请求编号与不可变裁剪映射，游戏/漫画独立流（含失败流 `failuresFor`）。无障碍截图在后台线程拷贝/裁剪，请求与回调间再次校验几何，旧请求不进新任务；越界或尺寸不符不回退到另一坐标空间。

`OverlayWindow.context` 复用独立显示屏窗口 Context，`DisplaySize` 取最大边界整屏尺寸。框选与漫画结果共用 `fullDisplayParams`；结果图清密度、1:1 像素。绘制前窗口校验与结果生命周期见[漫画模块指南](../manga/CLAUDE.md#截图几何与结果对齐)。

- **`WindowManager` 增删改约定（游戏/漫画共用）**：`addView` 后 `isAttachedToWindow` 在首帧布局前仍为 `false`。`FloatingBallService`/`MangaFloatingService` 对 `cropView`、`resultOverlayView`、`translationResultView`、`floatingBallView`、复制按钮/点击层做增删改/置顶前，必须用 `isViewInWindow(view)`（`isAttachedToWindow || isViewAdded(view)`，后者先判 `layoutParams as? WindowManager.LayoutParams`）与显式状态标志（如 `ballViewAdded=false`）校验；`onDestroy`/停服清理 `lateinit` 前查 `::xxx.isInitialized`。竞态见[漫画模块指南](../manga/CLAUDE.md#异步取消与位图所有权)。
- **触控与截图构造共用**：悬浮球单击/双击/长按与拖拽由 `utils/FloatingBallTouchHelper` 统一判定（服务创建并 attach，`onDestroy` 调 `cancelPending()` 清理 Handler 回调；拖拽按球尺寸夹进显示区域）；截图 provider 由 `translate/screenshot/ScreenshotProviderFactory` 按 `Screenshot_Method` 分派，实例所有权与 `release()` 仍归各 Service。

### 前台服务

MediaProjection 需前台服务与投影授权；`MangaFloatingService` 录屏先报 `MEDIA_PROJECTION`，无障碍无投影、10–13 无类型 2 参、34+ `SPECIAL_USE`；`FloatingBallService` 按自身授权启 `mediaProjection`；两者投影模式自动启前台；不得复制策略、未授权不得启投影。

## 章节翻译与超分共用的后台基础设施

章节翻译后台继续，经通知查看/操作；准备串行，翻译按设置并发。超分复用通知与保活设施，执行由独立串行队列负责。

| 文件 | 职责 |
|---|---|
| `ChapterJobRunner.kt` | **纯协程调度器**（无 Android，JVM 可测）：OCR 串行、翻译并发 N、按章 `pause/resume/cancel`、`jobs`/`waitingPages` flow；标识=页号/批号 |
| `TranslationJobs.kt` | `ChapterJobState`/`ActiveChapterJob`（通知快照）/`ChapterJobSource`/`TranslationJobRegistry`（**通知栏与前台服务唯一数据源**） |
| `ChapterTaskWakeLock.kt` | 共享前台服务 CPU 锁：运行、等待及在途清理时持有，仅暂停且无在途时释放；10 分钟租约、每 5 分钟续、每分钟检查，结束/销毁释放，不亮屏 |
| `TranslationJobService.kt` | `dataSync` 前台服务；单章复用服务通知，多章只增当前章通知；`ChapterNotificationQueue` 保留本轮已结束章，汇总按完成比例，出队后分母不缩小；无任务退出 |
| `TranslationNotifyChannel.kt` | **通知通道唯一创建入口**（`translation_progress` + **`IMPORTANCE_DEFAULT`**）。旧通道 `chapter_translation` 为 `LOW`，重要度**创建后改不了**，换 id 时删旧 id。⚠️ **两条通知路径都必须 `ensure`**：Android 8+ 向不存在通道发通知**静默丢弃**；阅读器队列不算前台服务，只用自动/增量的用户通道无人建 |
| `ReaderTranslationNotify.kt` | **阅读器前台队列**（手动一批/自动/增量）通知（固定 id 9997，共用通道）。⚠️ 不进 registry、不要前台服务：队列活在阅读器 `lifecycleScope`，离开即停；仅真在翻时挂。守卫 `ReaderTranslationNotifyTest` |

**约定**
- 章节/下载复用 `translation_progress`；新通道无声无震，缺权限才申请；普通进度不加常驻标志；恢复权限补发快照。
- `TranslationJobRegistry.notifyChanged` 串行聚合，防空快照晚写回误停服务/锁。
- `TranslationJobService` 镜像章节翻译与超分；`operation` 区分类型，通知 ID/PendingIntent data 含类型；超分仅取消，不误伤同章。
- `hasInFlight` 让取消后未退出请求仍计活动与唤醒；注册表跟随在途 flow；锁屏/退出只解绑 UI；后台不得建浮层/等超长弹窗；Android 15 超时回调取消任务并释放通知/锁/服务，不得 ANR。
- 预取=1 准备+N 翻译：`preparedChannel` 必须 **0**（8 会抽干整章、暂停拦不住）；0 也压内存到 N+1。
- 开翻前再确认 RUNNING：暂停 `addFirst` 退回（不计 done），取消丢弃（不计 done）。
- 在途表 key=自增 `Task.id`，非页号（多章同页号会覆盖）。
- 并发数变更延迟：`ensureStarted` 在途非空不重建工人（丢项 → 永不结算）。
- 暂停/取消：暂停停取项、队列留；取消丢未开始、留已完成；在途强制结束=标 `cancelled`+cancel 自身 `Deferred`（`taskJobs`），产物 `discard`（回未翻译、不写库），立即派发收尾（`finishedDispatched` 一次）；native/HTTP 不能打断，只不等不采用；等待态纯内存。
- 单项 `scope.async`+`await`（不能 `launch`，异常崩进程）；取消分单项（`Aborted`）与整条流水线（原样抛出）。
- 同书串行：当前 RUNNING、后续 QUEUED；取空仍等在途结算；暂停/取消先等在途退出再交接；每章一 job，`onJobFinished` 用监听器列表。
- 提交顺序=阅读顺序；FIFO，并发只决定在飞数。
- 取消/收尾必须结算在途（`onPageSettled`）：OCR 取消、`send` 取消、`shutdown()` 都回报或清表；漏一条 → done≠total → 卡片永远挂着（`ChapterJobRunnerTest`）；`maybeFinish` 安全网记 W。
- `discard` 归还 `product`（漫画全尺寸图）；在途清理只此一处。
- `inFlightPages()` 清残留时排除；`runningOwnedPages()` 含 RUNNING/QUEUED 队列+在途，不含暂停待翻。
- 阶段 `QUEUED`/`OCR`(≤1)/`TRANSLATE`(≤并发)，`ChapterTaskStage` 挂 `Task`，`publish()` 同发；泵取页不得标「识别中」。
- 取消标志不共用：`ReaderBatchHost.isCancelled` 由调用方注入（手动/自动/增量按页登记的 `{ cancel.get() }`，章节默认 `{ false }`）；曾共用致零产出且静默；catch 记 W。
- `publish()` 在 `synchronized(lock)` 内；两条通道 `send` catch 非取消异常。
- 关一次性通道置 `channelsClosed=true`；容量只从 `newOcrChannel()`/`newPreparedChannel()` 取，关闭后重建；`finishIfIdle()` cancel `workerJobs`。
- 宿主：应用级 scope、按书缓存、`ChapterJobSource` register；无 UI 无任务回收；任务开始 `TranslationJobService.start`。
- 启动竞态：空快照 `stopSelf()` 丢进度；开头同步 `notifyChanged()`+无任务等 `REGISTRY_SYNC_GRACE_MS` 复查；守卫 `TranslationJobRegistryTest`。
- 并发度：漫画 2-5 默认 3、文本 1-10 默认 3（`NOVEL_DEFAULT`）；本地引擎强制 1；漫画仅整章+增量（`runWindow`+`Semaphore(N)`）。
- 小说 `NovelBatchWarning` 512–16384 默认 2048 + `TokenEstimator`；后台无 UI 放行。
- 守卫：`ChapterJobRunnerTest`（串行/并发/等待/暂停交接/取消收尾/每页结算/阶段/通道重建）、`NovelTranslationConcurrencyTest`、`NovelBatchWarningTest`。

### 截图与识别故障诊断

无障碍服务经 `LogCollector` 记录连接、断开、截图、尺寸、失败码与异常；Android 11+ 能力声明在 `res/xml-v30/accessibility_service_config.xml`。截图遇 `OcrMemoryException` 时停止自动翻译、恢复状态并提示日志；不回退整套 OCR、不要求缩小框选。PPv5/v6 异常见[漫画模块指南](../manga/CLAUDE.md)。

### Shooter `convert()` 失败保护

`Shooter.kt` 的 `OnImageAvailableListener` 收到新帧时**必须置 `imageAvailable = true`**（含旧 `convert()` 返回 null 的失败路径），否则 `shot()` 永久超时并返回同一缓存图 → 状态机恒 `simToTranslated=1.0` → 自动翻译卡死。回归 `ShooterGeometryTest`（取帧几何/旧会话清理）；该标志无独立守卫，改 listener 需人工核对。

## AI 上下文 token 预算

> 原「保留最近 N 轮」与 token 不成比例，已整体替换。

**设置**：`ctx_token_budget`（ListPreference，`res/xml/personalization.xml`，**4K/8K/16K/32K/64K/128K** = 4096…131072，**默认 32768**，存 String；数组与中英文案在 `values/`、`values-zh/`）。**旧键 `game_context_count` 已废弃**：条目、监听、读取、数组、字符串全删，**新代码不得读它**。

**裁剪只有一个实现**：`utils/ContextBudget.kt`（纯逻辑，单测 `app/src/test/java/com/moe/starflow/utils/ContextBudgetTest.kt`）
- `parseBudget(raw)`/`budgetOf(prefs)`：解析档位（非法回默认，越界向 4K~128K 收敛）
- `trim(history, budget)`：**从最新往前**累加 `TokenEstimator.estimatePair src+tgt`，装不下的最旧轮**丢掉**（连续最新窗口，不跳轮）；硬上限——最新一轮超预算返回空表；另有 `MAX_TURNS=200` 兜底
- `trimInPlace(history, budget)`：服务侧 `LinkedList` 用（返回保留轮数）
- `applyTo(translator, history, enabled, prefs)`：**唯一上下文写入入口**（内部 `translator as? ContextAwareTranslation`）

**调用点**：`translateByText` 用 `applyTo(...)`，成功后 `addLast`+`trimInPlace(...)`；`translateBubblesBatch` 同样（漫画只在 `forceContext=true` 批次间用）；`prefChangeListener` 在 `KEY_TOKEN_BUDGET` 变化时重读，`TranslateUtils` 每次批量现读 `budgetOf(prefs)`；`MangaFloatingService` 无上下文状态，无需登记。

**引擎侧**：接口 `translate/ContextAwareTranslation.kt`（`updateContext(history, enabled, budgetTokens)`）
- **OpenAI 兼容**（`OpenAITranslation`）：按设置预算 `trim` 后存，`buildRequestBody` 照旧插 user/assistant 对；不加历史时系统提示词也不加「根据上下文剧情」前缀。
- **本地 LlamaCpp**（`LlamaCppTranslation`）：**刻意忽略设置预算**，用模型 ctx：`localHistoryBudget` = `ctx − maxTokens`（不可用则 `ctx/4`）再减本轮原文与标记开销。历史经 `localContextBlock` 拼成 `[Context/前文]…[Current/当前]`，放在 **user 段原文之前**（native 只有 system/user 两串）；历史落在 `{source_text}` 位置，**前缀 KV 缓存仍只覆盖固定指令**。
- **NLLB / 用户自建 API**：不实现（无提示词通道），`applyTo` 跳过。

**重置（`clearContext()`）**：**新会话开始**（`onCreate` 建好翻译器后）与**服务停止**（`onDestroy`）各清一次（内存+引擎侧）。⚠️ **不在退出漫画阅读器时清**：可能仍有章节后台批次在用上下文；阅读器历史随 Activity 消失。⚠️ **引擎侧必须显式清**：`LlamaCppTranslation` 是 `LlamaCppSharedHolder` 的进程级共享实例，服务重建后仍是同一对象。

## 请求取消与本地模型互斥

`TranslationTextAPI.startTranslation` 返回单次请求句柄；共享本地模型的调用方必须取消自己的句柄。`TranslationAwaiter` 统一处理成功/异常/取消/超时并丢弃迟到回调；LlamaCpp/NLLB 工作线程持原生互斥到实际返回，协程停止等待不能提前放行。截图请求按代次过滤阶段/流式/终端回调；本地批次锁用幂等请求租约（旧回调不得释放新租约），结束/取消/异常均解除 screenshot busy；游戏/视频 OCR 登记全局 OCR 锁，停止信号经 `OcrExecution` 进原生推理。

## 进程级模型生命周期与统一回收（`model/ModelLifecycleManager`）

- **NLLB 进程级共享与原生释放**：`NLLBSharedHolder` 复用进程级 `NLLBTranslation`（`keepAlive=true`），切引擎或删模型时异步完整关闭 4 个 ONNX Session 与 C++ `SentencePieceProcessor`（`DestroyNative`）。
- **LlamaCpp 线程池休眠**：`llamacpp_bridge.cpp` 以 `poll=0, paused=true` 创建线程池，经 RAII `ThreadpoolActiveGuard` 只在解码作用域内 resume、离开即 pause；推理与预热线程用 `Thread.NORM_PRIORITY`。
- **统一回收**：`StarFlowApplication` 注册 9 个槽位（`ModelSlotRegistry`）、`ActivityLifecycleCallbacks`、`onTrimMemory` 与 `hasActiveJobs` 监听；双悬浮窗 `registerHost`/`unregisterHost`。空闲 TTL：视觉/OCR/擦除/超分 3 分钟、本地翻译 5 分钟；无悬浮球且无后台章任务时退后台 30 秒宽限回收；`TRIM_MEMORY_RUNNING_LOW` 及以上在 `"Model-Reclaim"` 线程非阻塞回收，正忙跳过重试。
- **日志异步落盘**：`LogCollector` 经单线程低优先级守护队列异步写盘；`E` 级与未捕获异常调用 `LogCollector.flush()`。
