# StarFlow v0.13.0 架构与核心流程图

> 面向开源贡献者的技术参考，所有节点、锁边界与依赖边均基于 `v0.13.0` 实际源码核实（532 个 Kotlin + 11 个 Java 文件）。
> 4 张图均为深浅色自适应 SVG（`images/*.svg`），并在每张图下方附 `path:line` 核对依据。

## 1. 工程与模块总览

![工程与模块总览](images/project-architecture.svg)

| 边界 / 断言 | 源码依据 |
|---|---|
| 仅 3 个 Gradle 模块：`:app`、`:llamacpp`、`:sr` | `settings.gradle:16-20` |
| SentencePiece 由 `:app` CMake 编译，排除训练库 | `app/build.gradle:156-165` |
| `:llamacpp` 编译 `llama.cpp` / `llama-common` / `ggml` 与 C++ JNI 桥；Kotlin `external fun` 声明在 `:app` | `llamacpp/src/main/cpp/CMakeLists.txt:67-80`、`app/src/main/java/translationapi/llamacpp/LlamaCppNative.kt:13-16` |
| `:sr` 编译 `ncnn` + Vulkan 与 C++ JNI 桥；Kotlin 封装 `NcnnSrEngine` 在 `:app` | `sr/src/main/cpp/CMakeLists.txt:102-106`、`app/src/main/java/com/moe/starflow/sr/NcnnSrEngine.kt:11` |
| ONNX Runtime `1.19.0` / extensions `0.12.4`、ML Kit OCR `16.0.1`、Room `2.6.1` | `app/build.gradle:254-266`、`app/build.gradle:283-286` |
| 双 Room 库：`TranslationHistoryDatabase` v25（全局）与 `LibraryDatabase` v1（按书库位置） | `app/src/main/java/com/moe/starflow/data/TranslationHistoryDatabase.kt:11-24`、`app/src/main/java/com/moe/starflow/library/LibraryDatabase.kt:60-63` |
| Manifest 导出入口与 FGS 类型（`mediaProjection` / `specialUse` / `dataSync`） | `app/src/main/AndroidManifest.xml:60-163` |
| 偏好隔离：`default` / `manga_reader` / `manga_import` / `novel_shelf` / `library_locations` | `CustomPreference.kt:121`、`MangaReaderActivity.kt:135`、`NovelPanelStyle.kt:26`、`ImportedMangaStore.kt:11`、`NovelStore.kt:12`、`LibraryScanner.kt:59` |
| 构建护栏与设备安全脚本（非 Gradle 模块） | `gradle/invariants.gradle:21-181`、`guard/install_safe.py:3-11` |

## 2. 漫画翻译、缓存、BubblePop 擦除与渲染管线

![漫画翻译、缓存、BubblePop 擦除与渲染管线](images/arch-manga-pipeline.svg)

| 节点 / 边界 | 源码依据 |
|---|---|
| 截屏 L1：`findCacheExt` + `canReuseCoordinates`（JPEG-90 容差，仅截屏路径） | `TranslationCacheManager.kt:423-476`、`MangaCapturePipeline.kt:962-975`、`ScreenshotGeometry.kt:45-51` |
| 阅读器主路径：不调 `findCacheExt`，直接读写 `LibraryDatabase` v1 | `ReaderTranslationController.kt:156-205,2201-2376`、`ReaderBatchPhases.kt:534-652` |
| `OcrLock`：进程级不可重入协作锁，解码在锁外，图片直传跳过 | `OcrLock.kt:9-60,126-137`、`MangaCapturePipeline.kt:657-680,1057-1095`、`ReaderBatchPhases.kt:623-637` |
| `PPOcrPipelineCore`（v5/v6）+ `LongStripSlicer` + per-engine lock | `PPOcrPipelineCore.kt:68,842-884`、`LongStripSlicer.kt:13-39,65-128` |
| `BubblePopMaskDetector`（768×1024，3 通道，弱引用缓存）：合并辅助在 `OcrLock` 内，预擦除在锁外 | `BubblePopMaskDetector.kt:48-104`、`PPOcrPostProcessing.kt:22-51`、`PersistedEraseSnapshot.kt:142-196,315` |
| `SourceMergeBarrier`：视觉走廊否决器（非并发屏障） | `SourceMergeBarrier.kt:11-32`、`TextRegionMerger.kt:1502-1513` |
| L2 缓存：`RegionCacheManager`（50 条，TTL 5 分钟）与 `ReaderTextCacheSupport` | `RegionCacheManager.kt:43-155`、`ReaderTextCacheSupport.kt:19-169` |
| `IncrementalBatchPipeline`、批级 `TranslationCircuitBreaker`、`STATE_PARTIAL=5` | `IncrementalBatchPipeline.kt:45-55`、`TranslationCircuitBreaker.kt:4-92`、`ImportedPageTranslation.kt:40-48` |
| 擦除预计算与双持久化载体（`history/erase_<id>.bin` vs `.erase`，≤16 MiB） | `PersistedEraseSnapshot.kt:91-196,424-451`、`TranslationCacheManager.kt:99-120`、`ReaderEraseSession.kt:35-68` |
| `OverlayRenderer` + `OverlayAntiOverlapSolver` + `renderLru`(100 MiB) / `webtoonLru`(64 MiB) | `OverlayRenderer.kt:531-655,923-1041`、`ReaderRenderPipeline.kt:80-140` |

## 3. 阅读器、章节任务调度、小说与图片超分

![阅读器、章节任务调度、小说与图片超分](images/arch-reader-scheduling.svg)

| 节点 / 边界 | 源码依据 |
|---|---|
| `ReaderTranslationHub` 持有任务本体；`ChapterJobRunner` 使用 `preparedChannel` 容量 0 与自增 `Task.id` | `ReaderTranslationHub.kt:41-66,144-198`、`ChapterJobRunner.kt:107-194,252-257,331-550` |
| `TranslationJobService` 仅镜像 `TranslationJobRegistry.activeJobs`；统一通道 `translation_progress` | `TranslationJobService.kt:22-35,141-209,371-382`、`TranslationNotifyChannel.kt:25-56` |
| 独立前台队列通知 `ReaderTranslationNotify`（ID `9997`，当前仅 `NovelReaderActivity` 使用） | `ReaderTranslationNotify.kt:13-34`、`NovelReaderActivity.kt:2974` |
| `NovelChapterLoadCoordinator`（`loadToken`）与 `NovelTranslationController` / `NovelPanel*` | `NovelChapterLoadCoordinator.kt:21-29,179-185`、`NovelTranslationController.kt:77-204`、`NovelPanelHostState.kt:12-77` |
| 小说解析（EPUB/ZIP_HTML/HTML/TXT/FOLDER）与插图翻译（`NovelChapterJobHost.imageGate` + `NovelImagePipeline.OcrLock`） | `NovelParser.kt:71-165,204-304`、`NovelChapterJobHost.kt:561-605`、`NovelImagePipeline.kt:175-220,345-388` |
| `NcnnSrEngine` / `SrChapterQueue` / `SrProcessor`（持 `OcrLock` + 复用 `translation_progress`） | `SrChapterQueue.kt:14-124`、`SrProcessor.kt:35-120`、`NcnnSrEngine.kt:35-130` |
| `Anime4kEngine`：独立 GLES3 单线程增强（不写入 `SrStore`） | `Anime4kEngine.kt:34-69,180-203`、`ReaderSuperResolution.kt:142-215` |
| 未接入生产：`SuperResolutionEngines.resolveSteps`（仅 `SrRouteTest` 调用） | `SuperResolutionEngine.kt:28-30`、`SrRouteTest.kt:27` |

## 4. 模型生命周期回收、网络链路与诊断追踪

![模型生命周期回收、网络链路与诊断追踪](images/arch-models-diagnostics.svg)

| 节点 / 边界 | 源码依据 |
|---|---|
| `ModelLifecycleManager` + 9 槽位 `ModelSlotRegistry`（槽位 TTL 180s/300s，moderate trim 临时 TTL 60s，后台宽限 30s / 宿主 15s） | `StarFlowApplication.kt:76-115`、`ModelLifecycleManager.kt:11-30,90-95,215-218`、`ModelSlotRegistry.kt:21-106` |
| 三套独立协作机制：`OcrLock`、`LocalTranslationCoordinator` Mutex/`nativeGate`、`TranslationBusyRegistry` | `LocalTranslationCoordinator.kt:11-40`、`TranslationBusyRegistry.kt:6-33` |
| `SharedLocalEngineCache`、`NLLBSharedHolder`（4 ONNX Session + SP）、`LlamaCppSharedHolder`（守护线程释放） | `SharedLocalEngineCache.kt:31-108`、`NLLBSharedHolder.kt:17-57`、`LlamaCppSharedHolder.kt:19-90` |
| ONNX 统一禁用 `intra_op.allow_spinning`（最多 4 线程）；LlamaCpp 解码后 pause 线程池 | `OnnxUtils.kt:25-50`、`llamacpp_bridge.cpp:298-326`、`LlamaCppTranslation.kt:57-72,399-414` |
| `SharedHttpClient`、OpenAI SSE（仅 `onPartial` + 流式开关）、`TranslationOutputSanitizer`、OpenCC | `SharedHttpClient.kt:5-15`、`OpenAITranslation.kt:137,185-200,611-708`、`TranslationOutputSanitizer.kt:3-109`、`ChineseScriptConverter.kt:10-107` |
| `PipelineTraceRecorder`（4 模块 × 8 泳道，≤120 span）→ `PipelineTraceStore`（≤3000 条） | `PipelineTraceRecorder.kt:9-33,267-316`、`PipelineTraceModels.kt:3-72`、`PipelineTraceStore.kt:20-49` |
| `ui/telemetry/`（`PipelineGanttView` / `Explorer` / `LogBlockGrouper`）+ `PipelineDiagnosticExporter` + `LogCollector` | `PipelineGanttView.kt:34-157`、`LogBlockGrouper.kt:15-35`、`PipelineDiagnosticExporter.kt:18-152`、`LogCollector.kt:16-42,542-694` |

## 常见误画陷阱备忘

1. `OcrLock` **不**包裹图像解码，也不覆盖图片直传模式。
2. 阅读器活动页使用按书库隔离的 **`LibraryDatabase` v1**；截图历史与 `pipeline_trace` 才使用全局 **`TranslationHistoryDatabase` v25**。
3. **`findCacheExt`（256-bit pHash L1）**只在 `MangaCapturePipeline`，阅读器不走它。
4. **`TranslationJobService`** 不拥有任务本体，只镜像 `TranslationJobRegistry`；**`ReaderTranslationNotify`（ID `9997`）**当前仅 `NovelReaderActivity` 使用。
5. **`SourceMergeBarrier`** 是图像视觉否决器，**`TranslationCircuitBreaker`** 是每批新建对象，**`Anime4kEngine`** 不是 ncnn 超分。
6. **`SuperResolutionEngines.resolveSteps`**（以及截图侧 `CropSpace`）目前仅在单测中被引用，不属于生产主路径。
