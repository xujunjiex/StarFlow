# 小说导入与阅读模块

> 范围：`novel/` 的现行实现约束。跨模块规则见仓库根 `AGENTS.md` 与 `CLAUDE.md`；源码与测试是事实来源。本文只保留契约。

## 导入、书架与阅读器

书目/进度/段落/插图记录存按书库隔离的内部 DB；书目录只放原文件、索引、图片产物，无记录副本。作品数据页可单本导出。缺失来源卡片有记录导出按钮，点击开共享恢复弹窗；「更多」面板与缺失弹窗都可进 `library/BookDataActivity`（按书库+UUID，不解析缺失原书）。排版页数只报当前章，未知值标注。恢复/导出/删除互斥见 [书库存储指南](../library/CLAUDE.md)。

**格式先看内容再信扩展名**（`NovelFormatDetector`）：`.txt` 内嵌 HTML、无扩展名都要识别；编码（UTF-8/GBK/Big5）按字节判。

- **扫描**：进入/恢复页签、切书库、下拉都触发 `LibraryScanner`，可手动。只枚举 `novel_import/`；逐本隔离识别/保存失败，库级故障停扫，详情区分「未收录」与「已入库待保存」。错误不自动重建；重建仅存储窗口高级操作。已收录保留身份、不重复解析章节；文件夹按一本，章节保留相对路径。
- **简介元数据**：导入/扫描共用 `library/BookMetadataReader`；支持 ComicInfo.xml/CoMet/ComicBookInfo/通用 JSON/独立同名/单作品子目录元数据。已有书库目录授权可复制相邻元数据；单文件授权不推定兄弟可读。EPUB 读 OPF `dc:description`+作者，HTML 读 description/og:description，文件夹 EPUB 补作者/简介/封面。文件夹只枚举一次，按正文/插图/元数据分类复制；元数据有大小上限，坏数据不阻止正文；旧空简介按读取版本补齐，不覆盖非空修改。进度放状态栏，书架只显示实际书目。
- **手动放置**：TXT/EPUB/HTML/HTM/XHTML；ZIP 需含 HTML/HTM/XHTML/TXT 章节。作品目录内最多 6 层子目录的 TXT/HTML/EPUB/ZIP 卷按自然序作章节；HTML 插图按 HTML 所在目录相对路径读取。SAF 可能只给 MIME 不给扩展名，目录导入按扩展名+MIME 两路识别；本地扫描/解析还须嗅探无扩展名、非标准扩展名、TXT 内嵌 HTML。单 HTML 读不到兄弟目录图，须用文件夹放整本。
- **外部目录诊断**：`File.listFiles() == null` 时报告 `File.canRead()`、应用 UID、目录 UID/GID、权限模式。`getExternalFilesDir()` 无需存储权限；MTP/ADB 建的子目录归 `shell` 且应用无遍历权限时读不到子项，不能误报为 SAF 授权失败。
- **导入目标**：目录/单文件共用 `FileAccessDiagnostics.ensureDirectory()`，保留底层异常，区分可读/可写；不能用重建记录替代权限修复。普通失败用红色可复制详情+存储位置入口；批量失败汇总并保留未确认弹窗内容。
- **落盘**：封面缩略图写 `.starflow/books/<UUID>/cover/`；SAF 新文件先暂存内部持久目录，验证提交后释放副本。无内嵌封面用书名占位图（自适应字号、多行居中）。插图/封面放 `.starflow/books/<UUID>/`；删除由 `LibraryDeletion` 持久化意图后执行，失败留占位，不按数字 id 推断来源。内嵌/自选封面共用 `ImportCoverDecoder` 采样解码；成功/失败都释放输入位图，300 像素占位图也释放。文件夹复制进度约 80ms 节流，结束报完整文件数。
- **SAF 与合并**：目录按 document ID 查循环/重复；仅 UUID 名称按导入意图定向查询，不逐目录读全部元数据。`NovelStore.mergeScanned()` 在存储锁内合并，只新增 id 与规范路径均未收录的条目，保留并发导入及最新书架编辑。`DISPLAY_NAME`/`SIZE` 只作文件名/进度展示，不作可读性判据；查询失败由 `SafDocumentMetadata` 记 authority/URI/列/异常，合并投影不支持时分别查询；树 URI 目录名查询先转具体 document URI。内容流打开/读取/app 写入分别报阶段与根异常。

### 小说书架排序

- 标题（小写后）、添加时间（`addedAt` 倒序）、最近阅读三种。
- 最近阅读按 `lastReadAt` 倒序；同时间按添加时间倒序，再按标题。无阅读时间默认 0，排在有时刻之后。
- 保存进度同步 `lastReadAt`；返回书架刷新列表。
- 最近阅读偏好单独存 `novel_shelf`；标题/添加时间仍用共享显示选项。守卫：`NovelShelfSortTest`。

### 分页与绘制共用同一份 `StaticLayout` 几何

`NovelPaginator` 与 `NovelPageView` 读同一批数：`PageSegment` 存行区间 `lineStart..lineEnd`，高度一律 `getLineBottom(i) - getLineTop(i)`，段高 = 各行之和。只此一份几何：单字探针估行高、substring 重排、段间距折算整行都会裁掉底部文字。`NovelPageView.clipRect` 只是兜底，不是修复；被切时打 `NovelDbg: PAGE_OVERFLOW`（含越界像素数）。守卫：`NovelPaginatorTest`（逐行真实高度 / 段间距不量化）、`NovelPageGeometryTest`。

### Robolectric 排版测试边界

Robolectric 文本引擎是桩：`Paint.breakText` 不按宽换行、行高恒 `字号 × 行距倍率`。分页做成纯核心 + Android 外壳：`paginateByLines` 只收「行起点 + 每行高度」（测试自合成度量），`paginate` 才建 `StaticLayout`。「真机行高 ≈ 字号 × 1.15~1.5」只能在设备看日志确认，不能凭单测绿宣称排版正确。`NovelPaginationRealismTest` 要求样本每章能分出多页，并有语言占比守卫。

### 阅读器状态与面板

- **加载按序号丢弃**（`loadToken`）：`loadChapter` 被 onCreate/译文到达/改排版/尺寸变化调用，过期结果会拽回章节号与页码。守卫：`NovelChapterNavigationTest`。
- **等待态**：解析章节目录与 `loadChapter` 共用居中不确定进度；延迟 180ms 显示防闪屏，只有最新加载结束才隐藏。
- **模式迁移**（`novel_reader_mode_version`）：旧 `1`=滚动；新 `1`=上下翻页、滚动=`2`。
- **共用约定**：背景/翻页动画/旋转 prefs 与漫画共用 `manga_reader`；字号/排版用 `novel_*`。`CurlPageView`、四个 transformer、`ReaderProgressBar` 复用 `mangaimport/reader`。
- **顶部胶囊**：`ReaderPillLayout.applyPillWidthBudget()` 用 `maxPillWidthPx` + `titleBudgetPx` 给章名设 `maxWidth`，留住两侧圆钮与间隙，页码不受影响。截断各自维护：漫画单 TextView「章名 · 页」→ `TextUtils.ellipsize`；小说章名/页码两个 TextView → 章名 `maxWidth` 省略。改常量同时核对两份布局与 `ReaderPillLayoutTest`。
- **面板是打开瞬间的快照**（`NovelPanelState` 全 `val`），宿主改值必须显式回推，两个方向各一个出口：面板内派生 UI → `refreshDerivedUi`；排版 → `bindTypography`（初始填充与恢复默认共用）；宿主 → `NovelPanelSheet.notifyHostState(当前章 / 目录标签 / 章状态)`，挂在 `updateChapterTocLabel()`（换章、翻页、译文到达、重算统计都走）。新增宿主字段必须加进 `notifyHostState`；面板不留第二份数据（`updateSummary()` 曾读快照 `state.chapterStats`，推送改的是 adapter 那份）。守卫：`NovelPanelSyncTest`。

### 阅读外观与字体

- `NovelAppearance` 存状态色与自定义背景/文字色；快照与宿主推送必须含配色和字体名。四种状态优先级不变；透明色参与优先级，不回退其他状态。
- 前五项背景读写共享 `reader_background`；小说自定义选中态/色值用 `novel_*`；旧值 5 显示为默认项。浅/深预设及图标只在小说侧改色。
- 自定义状态色作用于文本底色、插图边框、选中填充；未配置保留原半透明文本底 + 不透明边框。调色复用 ColorPicker，弹窗主题统一 `ReaderDialogs` 并随阅读器深浅；草稿色只作预览。右侧样本用 `NovelColorSwatch` 20dp 固定尺寸，不能用会把长方形量成大圆的 ColorPanelView。
- 取色在 `utils/ReaderColorPicker`（漫画「页面分隔线」共用）：`NovelColorDialogs.picker` 只委托小说文案/色样；`NovelColorSwatch` 是 `utils/ReaderColorSwatch` 空子类（`sheet_novel_menu.xml` 按旧类名 inflate）。改行为改共享实现。守卫：`NovelColorDialogsTest`。
- 正文用全局 `Custom_Result_Font`，与界面字体开关无关。`NovelReaderFont` 按文件身份缓存；`NovelTextStyle` 携带同一 Typeface 与字体身份，段级/章级缓存都含字体变化；缺失/无效回退系统。字体设置返回后重建阅读器并保存段号与段内比例。
- 字号「自动」胶囊：读 EPUB XHTML 内联/样式表 `font-size`，按原文范围应用；无有效范围用滑块固定值。拖滑块切回固定，重置排版恢复自动。CSS 字号范围必须同时进分页 `StaticLayout`、两种绘制布局及缓存键；译文用固定字号，原文/双语原文保留 EPUB 字号。

### TXT 段落切分

`NovelParagraphSplitter.linesToParagraphs`（`TxtParser` / `FolderNovelParser` 调）：按 `\n` 切、逐行 trim、弃空行、再用空行重组 —— **一行一段**。不做的后果：网文/公版 txt「一行一段、行间无空行」被整章压成少数巨块 → 阅读器一堵墙、翻译整章一发（超上下文）、章行分母恒 1、长按只能选整章、锚点全落同段。

只对 TXT / 文件夹 txt 用：HTML/EPUB 单个换行是段内 `<br>`，`HtmlTextExtractor` 已按空行分段，再归一化会切碎整段。代价：硬换行 txt 会被切碎；中文小说极少这样排，明确取「一行一段」。守卫：`NovelParagraphSplitterTest`。

### 切分版本与旧数据清理

切分规则一变旧 `paraIndex` 整体错位。译文表主键 `(novelId, novelKey, chapterIndex, paraIndex)`，**不含 `splitVersion`** —— 旧行占住主键，新行 `insertIgnore` 静默写不进（补齐分母/标记翻译中全废且不报错）。

- 清理：`NovelChapterTranslator.resetStale`（阅读器进入时跑）→ `dao.deleteOtherVersions`。
- **当前值 = 3**（2→3 是图片标记前后各留空行，含内嵌图章段号后移）。改规则照旧 +1；别以为 3 就不能再动，也别删清理路径。
- `splitVersion` 并入主键需重建表迁移，未做。守卫：`NovelParagraphTranslationDaoTest`。

### 支持格式与插图能力

`NovelFormat` 只有 **5 种**：`TXT` / `EPUB` / `ZIP_HTML` / `HTML` / `FOLDER`。`NovelFormatDetector.detect`：先查 ZIP/EPUB 结构，再嗅探 HTML 与无扩展名文本，最后回退扩展名；TXT 内嵌 HTML 按 HTML 解析。

- `TXT`：文件；按章节标记切，无标记=整本一章；无图。
- `EPUB`：文件；按 spine 原序保留全部条目，封面/导航为辅助章，首次定位正文；包内图整包复制。
- `ZIP_HTML`：`.zip`；包内 html/htm/xhtml/txt 自然序；包内图 `ZipImages.read`。
- `HTML`：`.html/.htm/.xhtml` 或按内容；整篇一章；外部图须文件夹导入。
- `FOLDER`：文件夹；根+最多 6 层子目录的 TXT/HTML/EPUB/ZIP HTML（EPUB/ZIP 展开成卷）；HTML 按所在目录解析相对图，EPUB/ZIP 卷有图，TXT 无图。

MOBI/AZW、FB2、PDF、RAR/7z 无解析器，界面不得宣称为可读格式。ZIP 只有图片没有 HTML/TXT 章节 → 按漫画包处理。

- EPUB 可全书在一个 XHTML，用 EPUB3 `page-list` 标扫描页；按 spine 保留所有条目，辅助页不占默认正文起点。打开时章节数与旧记录不同要更新；只有保存位置无效或落辅助章才重置到第一条正文。
- 单个 XHTML 可含数万段（OCR 书）：逐段读 `StaticLayout` 度量，只留行起点/行高数组 + 有界布局缓存，不得整章持有每段 `StaticLayout`；新章节/重排取消过期加载，度量循环响应取消。
- **小说侧禁止复用漫画导入文案**：曾误用 `import_manga_option_files`（zip/cbz/cbr/7z 是漫画，走 libarchive），小说一条不认。小说 key：`import_novel_option_files` / `import_desc_files_novel` / `import_desc_dir_novel`；漫画：`import_manga_option_files` / `import_desc_files_manga`。
- **单 HTML 图片是 SAF 硬限制**：`ACTION_OPEN_DOCUMENT` 单文件授权只覆盖该文件，兄弟图片构造 URI 也 `SecurityException`。`import_desc_files_novel` 明说「有插图请改用导入文件夹」；支持只能再加 `ACTION_OPEN_DOCUMENT_TREE`，未做。
- **夹内 html 图靠导入时递归拷**（`NovelImporter.collectDirectoryDocs`）：`images/a.jpg` 是相对路径，`resolveLocal` 基准是书目录，不拷进书目录永远 null。1）只有夹内有 html 才拷图（txt/epub 不需要，纯 txt 夹不塞图）；2）相对路径由遍历层级累计经消毒的目录/文件显示名，保留 `images/`。`documentId` 不透明，只用于目录查询/内容打开，不能假设含父前缀；枚举用 `SafDocumentTreeReader` 一次读 documentId、displayName、mimeType，避免每个 child 再走 `DocumentFile.name/isDirectory`。
- **拷图两道守卫**（同 `safeSegment` / `resolveInside` 威胁模型）：`sanitizeRelPath`（拒 `..`、冒号/盘符、控制字符、超长、层级过深）+ `resolveInsideTree`（规范路径**严格**在书目录内）。放行 `../../x.jpg` 可覆盖别的书/封面/日志。
- 不设文件夹插图数量/总字节上限；必要文件复制失败 → 整本失败，清半成品、保留外部来源；单张必要图失败也必须抛具体原因，不能只记日志。
- 守卫：`NovelImporterDirectoryRulesTest`（扩展名分类 + 路径消毒 8 例）、`NovelImageExtractionTest`（夹内 html 取图 / 子目录 html 成章 / 缺图 null 等）、`FolderNovelParserTest`（12 例）、`NovelFormatDetectorTest`。

### EPUB 与 HTML 内嵌插图

链路「标记 ←→ 字节 ←→ 文件」三段，每段一一对应都是硬约束：

- 抽地址 `HtmlTextExtractor.extractWithImages`：标记 `📷 [图片]` **前后各留一空行**（单独成段）；地址表（`src`/`xlink:href`/`href`）**按文档顺序**，无地址标签也占位。
- 读字节 `NovelParser.loadChapterSource` + `ZipImages`：一次开包读整章；相对地址按条目所在目录解析（基准**必须带尾 `/`**，`ZipImages.baseDirOf`）；`../`、百分号转义、`data:`、SVG 包装往里找一层。
- 落盘+量尺寸 `NovelChapterRepository.imagesOf`：按**内容哈希**写 `.starflow/books/<UUID>/images/`（删书同清）；`inJustDecodeBounds` 量原始像素。
- 分页+绘制 `NovelPaginator`/`NovelPageView`/`NovelScrollAdapter`：尺寸只有 `NovelImageMetrics`（等比、封顶 3×、分页限一页高）；插图段无 `StaticLayout`，高度伪装「整段一行」。
- 第 i 个 IMAGE 段配第 i 张图。`head` / `script` 的图必须在抽地址前剥掉（`stripClosedBlock` 先跑），无地址标签也占位；少一项 = 「第 3 章配第 4 章的脸」且看不出错。
- 放大到列宽、封顶 3×（`MAX_UPSCALE`）：1×1 占位/间距图很多，无上限会成一整屏色块；完全不放则真图贴原始像素。
- 读不到的图写 `null` → 该段回落占位文本；少一张图不能丢正文。
- 单 HTML 图导不进（SAF 单文件）；夹内散章 txt 无图；夹内 html 图能显示（导入递归拷贝）。`HtmlParser.loadChapterSource` 一直按规矩解析，图在书目录就能用。
- 守卫：`NovelImageExtractionTest`（抽地址/配对/epub 相对路径/百分号转义/SVG 包装/`data:`/路径穿越）、`NovelImageMetricsTest`、`NovelImagePaginationTest`。

### 插图翻译

一张图片算一个文本段落；多张图依次 OCR 翻译；长按只进编辑模式，点「翻译」才开跑；「同时翻译图片」开关只管批量是否带图。

- OCR `NovelImagePipeline.ocrWithLock`：`OcrLock`（`beginOcrDemand`+5s 心跳）→ `TranslationEngineInit.ensureReady`（默认 PP-OCRv6）→ `DetectionBridge.runOCR` → `ocrToBubbleRegions`；**翻译前必须放锁**（OCR/超分锁，非翻译锁）。
- 翻译 `TranslateUtils.translateBubbles`：编号批量+prefill+空译文回退原文+取消看门狗；本地引擎（NLLB/LlamaCpp）在 `TranslateUtils` 取 `LocalTranslationCoordinator.mutex`（`isLocalHeavyEngine()`）。
- 载荷 `NovelImageTranslation`+`NovelImagePayloadCodec`：块=矩形+OCR 原文+译文+竖排+字号；存 `novel_paragraph_translation.imagePayload`（JSON）。同行 `translatedText` 存拼接译文（导出/进度/已翻判据复用），图片段=普通成功行。
- 渲染 `NovelImageOverlay`：三态=译文（`useOriginalText=false`）/识别原文（`true`）/纯图（**不调** `renderOverlay`）；缓存键 `(图片路径, 态, 载荷 hashCode, 目标宽, 渲染倍率)`；原文=把 OCR 文字画回原位。
- 交互 `NovelImageControls`+`NovelPageView`/`NovelScrollAdapter`：长按只进编辑模式（亮按钮、不开翻）→点右下「翻译」才 OCR+翻译；按钮画在图上右下内侧，画与命中共用 `controlsOf()` 几何。

**图片直传**：`translateOnIo` 在 OCR 语言检查前分流 `translateImageOnIo`，用 `ImageTranslatorFactory` 请求 `decodeForOcr` 插图；**不碰 `OcrLock`、不调 `TranslationEngineInit`**。`ImageTextBlock` 按 `originalWidth / base.width` 映射 `NovelImageTextBlock`；只返文本时 `blocks` 空、`plainText` 存整段译文，`NovelImageOverlay` 空块返 null（留原图），三态按钮开 `showImageTextDialog`。Codec 的 `"text"` 保证往返且被已翻判据识别。正文/语言面板 `forImage = false`。

每张图留两条 `ImageTranslate` 日志（`ctx=novel image=<文件名>`，开始/结束 `✓/✗/⏹`）；失败带 `stage`/`code`/`http`/耗时，解码失败另记 `NovelImage` W 行。见 [翻译模块指南](../translate/CLAUDE.md#图片直传的日志与排障)。

**批内拆请求（`NovelBatchPlanner.requestRuns`）**：`[文本,图片,文本]`→3（顺序=文档序，不重排）；`[文本,文本,图片]`→2；`[图,图,图]`→3；纯文本→1。

- **批 ≠ 请求**：批仍是进度/黄底/配额/每批段数单位，拆的只是批内请求数；插图不进文本引擎请求，由翻译器分流，不靠拆批。
- **批内请求串行**：OCR 单例，文本与插图不抢带宽；跨批并发仍由 N 管，在飞请求数不因拆请求变多（批内 ≤1）。
- **整批标「翻译中」**（`prepareChapterForBatch` 喂整批）：三张图同时黄。`textDeclined`（预警里取消）时**只准备插图且 `markEnsured=false`** —— 「取消 = 这批一字不写库」，喂整章 `paragraphs` 会建出整章分母。

**先完成先显示（`NovelChapterTranslator.onUnitSettled`）**：

- 每落库一个请求单位回调 `(chapterIndex, 段号)`，阅读器立刻上屏。手动/自动/增量/整章都在 `translateBatch` 汇合，一处接线四模式生效。整章是另一 translator 实例（`NovelChapterJobHost`），宿主用 `@Volatile var onUnitSettled`，阅读器 `onStart` 挂 / `onStop` 摘（同 `onImageStage`；应用级宿主挂着即泄漏）。
- 上报用 `keys.sorted()`：`result.translations` 按回文序建，直接上报会让日志/断言随模型变。
- 插图走轻量上屏（`applyUnitResult`）：只 `loadImageTranslations` + `refreshImageChrome` + `refreshTranslationChrome`，**不重排**；插图段高由图片定、与译文无关，走 `refreshTranslations → loadChapter` 会白重排整章还掀位置。文本相反：译文更长，必须重排回同一锚点。

**锁、串行与状态**：

- **含图批外面绝不能再持 `OcrLock`**：`OcrLock` **不可重入**；`NovelTranslationQueue` 自身不取 `OcrLock`，全包仅 `NovelImagePipeline` 持锁（等锁上限 20s）。
- **含图批串行两条路**：前台 `imageBusy`（判据=批内含图，不是首段是图）；整章 `NovelChapterJobHost.imageGate`（Mutex，只圈含图批）。两处 try/finally 成对；取消/异常漏放 = 插图永远排队。
- **同图不许两路同翻**：`imageInFlightElsewhere()`（整章 ∪ 队列 ∪ 手动）→ 翻译/重翻/删除先拦，提示 `novel_image_already_translating`。删除尤其要拦（那批落库会写回来）；手动那张要进队列 `excludedParas`（库里仍 IDLE，不去重会 OCR 两遍）。
- `resetToIdleRows` 必须同时 `imagePayload = NULL`：它是「图已翻」的另一凭据，留着则点删除译文屏幕无变化。
- **DB v21 → v22**（`MIGRATION_21_22` 加列：可空、无 DEFAULT）。`NovelParagraphTranslationDaoTest` 的「迁移表与 Entity 逐列一致」会拦下漏迁移（真值在 `TranslationHistoryDatabase` 的 `@Database(version=)`）。
- 分母：开关开时 `paragraphCountOf(includeImages = true)` 才算图片段，否则「已翻 6/5」。单段 ensure 必须 `markEnsured = false`（长按单图路径），否则章行「1/1」却还有几十段没翻。
- 三态与聚焦是会话级内存态（不落库）：落库会让下次打开停在随手切的「原图」，用户以为译文丢了。
- 通知栏：`ActiveChapterJob.stageText`（默认 null，漫画零影响）+ `TranslationJobService` 优先级 **`stopping` > `PAUSED` > `QUEUED(stageText)` > `UPSCALE` > `stageText` > 仅OCR > 进度**；停止与暂停必须压过插图状态，否则停在 OCR 中间仍显示「识别插图 2/3…」。宿主按章存 `imageStage`（多章不串），`forgetChapter` 清，否则下一轮重发上一轮「第 2/3 张」。
- `pauseToManual` 清两样：插图进度文案 + `NovelChapterTranslator.resetTranslating`。在途批 cancel 时写 SUCCESS/FAILED 的代码不执行，不复位会永远「翻译中」。
- 浮层已翻判据 `isUnitTranslated` 含插图载荷：图片行虽有 `translatedText`，载荷才是真翻过的凭据。
- 图片载荷走 `setImageState(visuals, focused, translations)` 单独灌，不读适配器 `ChapterContent`（`submit` 会掀阅读位置）。
- 守卫：`NovelImageConcurrencyGuardTest`（不持外锁 / 两条串行路 / 强退清进度与复位 / 通知栏优先插图进度 / 同图不两路）、`NovelTranslationQueueTest`（图文同批 / 三张连续图同批 / 含图批串行）。

**交互与绘制**：

- 长按只进编辑模式：亮按钮 + `novel_image_edit_hint`，点「翻译」才 OCR+翻译（守卫：`NovelImageEditWiringTest.长按插图不开翻`）。
- 按钮（`buttonsFor`）：无译文仅「翻译」；有译文 `[重翻][三态][删除]`；翻译/重翻合一（`ic_reader_translate`/`ic_refresh`），删除最右。
- 退出编辑三入口：点图上别处（点本图仍编辑）、`turnPage`、`loadChapter` 清 `focusedImagePara`；点空白必须吃掉点击。点别处/翻页**不** `imageJob?.cancel()`，`onStop` 才取消（守卫：`NovelImageEditWiringTest.退出编辑模式不取消在途翻译`）。
- 返回键先退编辑（`selecting` 与 `focusedImagePara != null` 同套），不 finish、不打断翻译。
- 选中=外扩 3dp（`selectionRect`）：填充在图下、描边在图后；均在 `drawImageSegment` 的 `clipRect` 内外分开画，描边在图外；任何尺寸可见，用蓝色。
- 按钮布局：图内右下（`stripW + 2*inset ≤ 图宽` 且 `按钮高 + 2*inset ≤ 图高`）→ 图正下方贴右 → 图正上方；夹进正文框；仅正文框比按钮条窄才整体缩。滚动 `boundsBottom` 用 `height`（含段距）。
- 几何用 `Box` 不用 `RectF`（JVM 下 `RectF` 空实现），画时 `toRectF()`（守卫：`NovelImageControlsTest.选中框外扩 3dp`）。
- 状态框按「选中蓝 > 失败红 > 翻译中琥珀 > 刚翻完绿」描边（`drawFrame`）；用不透明 `BORDER_*`，不用 `COLOR_*`。
- 放大封顶 3×（`MAX_UPSCALE = 3f`），受列宽/一页高限制。绝不裁图：绘制取「本段高」与「一页正文高」较小值再 `fit`。
- 覆盖层基准原图像素：OCR 采样 `OCR_MAX_SIDE = 1600`；`toBlocks(..., scaleToOriginal)` 乘回原图，`bubblesOf(..., scale = 底图宽/原图宽, …)` 缩回并夹进底图（越界会抛异常被吞 → 不显示）。守卫：`NovelPageViewImageTest.载荷坐标按底图倍率缩放且夹在底图内`。
- 首渲染在主线程（`onDraw` → `NovelImageOverlay.of`），48MB LRU 保证每图每态一次；按 `fit` 宽度预渲染未做。
- `renderScaleFor(drawnWidth, baseWidth) = clamp(drawnWidth/baseWidth, 1, 2)`；`<= baseWidth` 用 1f；仅小图放大超采样，封顶 2×。`targetWidth` = 实际绘制宽（分页/滚动 `size.width`，查看器 `fitCenter` 宽）；缓存键含 `renderScale`。守卫：`NovelImageOverlayTest`（不超采样/按比例/封顶/底宽 0）；清晰度只真机验（Robolectric Canvas 不兑现 scale/drawBitmap）。
- 「刚翻完」`COLOR_LAST_TRANSLATED` 淡绿：只留最后一次（`recentPara` 可替换）；按段号高亮三种显示模式；换章才清（`loadChapter` 判 `index != chapterIndex`）；清译文/删图译文摘段号；优先级 选中蓝>失败红>翻译中>刚翻完>背景；插图用绿框。守卫：`NovelImageEditWiringTest`（两种模式收到高亮 + 换章才清）。
- 点图 = `NovelImageViewer` + `dialog_novel_image.xml`：手势复用 `ui.viewer.ZoomableImageView`；未放大点一下关闭，放大后留给拖动（`dispatchTapWhenZoomed = false`）；右下三按钮 = `buttonsFor` 回调 Activity 同一实现（`translateImageNow`/`cycleImageVisual`/`deleteImageTranslation`）；显示 `NovelImageOverlay` 结果。
- `handleTap` 顺序：① 编辑按钮 → ② `chromeHidden` 先唤回 UI → ③ 菜单按钮真实矩形 + 6dp（GONE 不认，不用 0.22/0.72）→ ④ 整图 → ⑤ 九宫格（中格显隐/四向翻页）。④ 必须在 ⑤ 前（中格 1/9 会吃掉整图）；② 是点图开查看器的必要口子。守卫：`NovelImageEditWiringTest`（插图优先于九宫格中格/菜单角贴按钮/UI 隐藏先唤回）。
- 漫画侧仍是 `MangaReaderActivity.consumeChromeOrMenuTap` 0.22/0.72 + 中格老分区，未动；统一时两边同改；本开关只管批量带图；长按单图不受限。
- 守卫：`NovelImageEditWiringTest`（按钮路由/没聚焦不画不命中/点图看全图/查看器复用/onStop 收窗口/落库即上报/插图轻量上屏）、`NovelImagePayloadCodecTest`、`NovelBatchPlannerTest`、`NovelChapterTranslatorTest`。
- **已知缺口**：`仅 OCR` 对插图不生效；阅读器未接 `TranslationExecutionMode`；章任务图片行仍显示「第 x–y 段」。

### 章节批量任务与并发

阅读器前台队列：批=连续段落（默认 2、可设 1–10、不跨章）；手动从当前页首个未翻段跑一批，自动逐批翻当前页（页内完成等翻页），增量按「向后批数 × 每批段数」窗口推进、耗尽等翻页；单击等 300ms 双击窗口；运行时单击只提示，双击取消并回手动；长按翻译按钮选手动/自动/增量，长按正文仍选段，选择模式空闲点击翻选中段。页面范围变化或在途全结束后等页面稳定再领任务；增量只在流水线空闲补位，高亮只显示当前页实际在跑的段。取消手动同时取消协程与队列引擎请求，旧协程不能清新任务状态；不提前放 OCR 锁；退出/切后台停页面队列、终止在途、回手动，章节任务由应用级宿主继续。

共享设施在 `translate/batch/`（漫画共用，改前看 [翻译模块指南](../translate/CLAUDE.md)）：`ChapterJobRunner`（准备串行+翻译并发 N+按章暂停/取消/等待）、`TranslationJobRegistry`（通知唯一数据源）、`TranslationJobService`（前台服务；单章一条、多章总进度+当前章两条）。宿主 `NovelChapterJobHost`/`NovelTranslationHub` 用应用级 scope，按 `book.translationKey`（位置、类型、UUID）缓存，实现 `ChapterJobSource` 并注册；数字 ID 可复用，标题/`addedAt` 非身份。

- 生命周期：挂载过 UI 后，仅 UI 解绑+准备态+章节/在途全退才回收，并取消收集协程；UI 解绑清阅读器回调、留后台任务；删书 `shutdownBook` 等宿主真关。
- 排队：同书多章按提交序，仅一章 `RUNNING`、余 `QUEUED`；当前章在途批全完才启下章。暂停留队列、等在途批结束再跳过；继续不抢当前章；排队章显示「等待」。
- 后台：锁屏/退出阅读器继续，共享前台服务+CPU 唤醒锁；暂停/取消后的收尾仍计保活，全结束才释放。阅读器进后台不建章节浮层，新超长预警直接放行。
- 准备：异步读取/分批前同步发布准备态，未知总量用不确定进度，不依赖服务固定宽限；准备期可暂停/取消/去重提交，取消后等读取清理完再释放宿主，迟到结果不入队；正式入队继承暂停态；已显示的超长预警切后台/锁屏时放行并关闭。准备任务等待所有未退出的先前任务；状态聚合用宿主自有子作用域，关闭时取消并等其退出。

**面板 UI**：

- 字号：筛选 tab 15sp > 章卡片标题 14sp > 页/段行 13sp；按钮 12sp。
- 章行=卡片（`item_novel_chapter_card.xml`）：标题 14sp 加粗 + 主按钮 `翻译本章 ⇄ 暂停 ⇄ 继续`（实心药丸）+ 次按钮 `清空译文 ⇄ 取消`（淡红药丸）+ 第二行进度/失败/字数 + 展开箭头 + 失败明细；点卡片空白=切章（只从记录点）。
- 失败明细：段号/时间/译者/源目标语言/原因/截断原文；DAO 投影增字段同步 UI。
- 卡片走 `CardBackdrop`（`mangaimport/reader/CardBackdrop.kt`）：浅色=白底+1dp 细描边，深色=深灰+亮描边；圆角 10dp+卡间 4dp+`RippleDrawable`；展开行 `applyNested(...)` 方角+左竖线+零间距+缩进（`item_translate_page_state.xml` marginStart=14dp）。
- 在飞批也是行：`activeBatches`（`activeByChapter()`←`translatingPages()`）琥珀+「翻译中」，排在「等待」前；开翻前也推 UI。判据是 `translatingPages()`（真进翻译段），不是 `inFlightPages()`（含已预取）；`waitingBatches = waitingPages + queuedPages`。
- `waiting` 必须自 `rebuild()`：推送「先 waiting 后 active」，`active` 空时提前 return（`NovelPanelSyncTest`）。
- 原全局 `btn_translate_action`/`btn_translate_clear` 已删，别再往面板加。
- 参数两层：「等待页面稳定」单独一行常显；其余四入可折叠「批次处理」（`row_batch_group`+`btn_batch_group`+`batch_group_content`，顺序：启动增量向后→每批段数→单批预警→最大同时请求数），默认折叠，展开态存 `novel_batch_group_expanded`。五项都有说明；新控件（`tv_debounce_hint`/`tv_ahead_hint`/`tv_batch_hint`/`tv_batch_group_title`/`tv_batch_group_arrow`）必须接 `applyPanelTheme`（`NovelPanelThemeTest`）。组与筛选栏间留 10dp。
- 宿主字段两方向各一出口：`NovelPanelHostState`（+`NovelPanelState`）→`renderHostState`；面板→`NovelPanelCallbacks`（`onChapterPrimary`/`onChapterSecondary`/`onChapterClear`/`onConcurrency`/`onBatchWarn`）。`NovelPanelSyncTest` 是契约测试。
- 完成态显示「翻译完成」+「清空译文」；只有 `running || paused` 才显示「暂停/取消」（别用 `job != null`/`jobActive`）。

**并发（`NovelTranslationQueue`）**：

- `N = TranslationConcurrency.novelConcurrency(context, prefs)`（`novel_concurrent_requests`；本地引擎恒 1）。滑块必须读写默认 prefs（阅读器那份是 `novel_*`）。
- 默认 3（原 5）：`migrateConcurrency` 把还停在 5 的老用户迁到 3，自己拖过的不动。
- 满员（`inflight.size >= N`）60ms 轮询补位；AUTO 下 `slots` 夹 1（自动恒串行），N 只作用增量；`N > 1` 未满员按 500ms 错峰。
- 等页面稳定：翻屏或上批收尾各排一次；`AtomicBoolean spanChanged`/`settled`，日志 `页面稳定等待 Nms`。
- `done = 已译 ∪ failedAnchors ∪ 在飞批段号`：不把在飞批当已完成，否则同锚点被反复挑中、瞬间发 N 个相同请求。没有 `userCleared`：清译文=显式编辑，宿主当场停队列+回手动。
- `failedAnchors` 用并发集合；**在飞账本一切读写持锁**（否则 `ConcurrentModificationException` 抛在 `launch`，scope 无异常处理器=崩进程）。
- 纯文本批不持 `OcrLock`，本地模型由请求工作线程串行；插图只在 OCR 阶段持锁并登记执行任务。取消用单个请求句柄，不能中止共享模型上别的书/截图任务。
- 暂停=只停取批、留队列（「等待」）；取消=丢未开始批、留已翻；在途批「强制结束」（`stop()`→`job.cancel()`：译文仅成功后写库⇒取消不入库也不等，同漫画强制退出）。「等待」=`runner.waitingPages`+`queuedPages` 唯一源，不用「提交−完成」推。

**单批超长预警**：`NovelBatchWarning`（档位 `512/1024/2048/4096/8192/16384`，默认 **2048**；`TokenEstimator` 粗估）+`NovelBatchWarnGate`/`NovelOversizeConfirmer`（同轮只打扰一次）。档位围绕默认：2048 在第 3 格，往下可拖 512/1024；`migrateBatchDefaults` 把旧默认 4096 / 每批 3 段迁到 2048 / 2 段。判据只在 `NovelChapterTranslator.translateBatch`（本章/多选/自动/增量全汇入）；后台无 UI 可弹时必须放行，否则静默停半。弹窗：**忽略并继续**→照翻；**取消本次翻译**→关当前翻译进程+回手动（非只跳这批）：前台 `NovelReaderActivity.cancelCurrentTranslation()`（停队列+中止在途+回手动+取消当前章整章任务）；整章在 `NovelChapterJobHost.translateUnit` 收尾（`result.isEmpty && oversize.hasDeclined()`→`cancel(章)`）。60s 不点=继续（`novel_translate_oversize_timeout`）。

**暂停提示（退出/切后台同一套）**：离开阅读器、切后台（home/息屏）、开面板都**强制退出在途（含中止 HTTP）+回手动**→`reader_translate_force_stopped_to_manual`；章节任务取消（本就手动）→只报 `reader_translate_force_stopped`。提示在 `onStop` 发（`onDestroy` 的 Toast 常被吞），`onDestroy` 只兜底+防重复（也回手动）。提示必须走 `showSticky`：随后 `onDestroy` 的 `TranslationStatusOverlay.dismiss()` 会抹掉普通 `show()`。`pauseToManual` 不动章节任务；`novel_translate_paused_background` 已废弃。

**提示通道**：应用内 `TranslationStatusOverlay` 显示等待稳定/翻译页进度/整章批次（`showImmediate`/`showRunning`，可按句柄移除）；系统通知见下节。

**通知栏**：

- 整章：`TranslationJobService` 单章一条、多章总进度+当前章；通道只走 `TranslationNotifyChannel.ensure`（`translation_progress`+`IMPORTANCE_DEFAULT`）。旧 `chapter_translation` 为 `IMPORTANCE_LOW` 且不可改，换 id+删旧通道（`translate/batch/ReaderTranslationNotifyTest`）。
- 阅读器队列：`ReaderTranslationNotify`（id 9997，避开 9998 与 10000+），`observeQueue` 逐次镜像；必须先 `TranslationNotifyChannel.ensure`（Android 8+ 向不存在通道发通知静默丢弃，且它不经过前台服务）。只在 `TRANSLATING`/`WAITING_LOCK` 挂，DRAINED/IDLE、面板打开、`onStop`/`onDestroy` 立刻收；不进 `TranslationJobRegistry`、不需前台服务（队列在 `lifecycleScope`，离开阅读器即停）。

**结构性约定**：

- 控件只能在 `panelLabelIds`/`panelSubIds` 之一（重复登记静默变淡，`PanelThemeGuardTest`）；面板主题唯一入口 `applyPanelTheme`（随阅读背景，Tab 图标/筛选 chip/两个弹窗在清单内，新控件必须接入，`NovelPanelThemeTest`）。
- 报错不吞 `TranslationResult.Error`，带异常类型+message 的 cause 链/模型返回（`NovelBatchResult.error`→`failCode`→章行展开）。
- 无章节标记 TXT=整本一章；三态按页显示；「保持段落完整」默认关。
- 浮层判据全在 `NovelTranslateChrome`：翻译按钮按当前视野未翻可翻译段显示（翻页=本页，滚动=可见段，不按整章）；三态按钮按当前页/可见段有译文显示，`onPaged`/`updateFromScroll` 都调 `refreshTranslationChrome`；可翻译段=TEXT 且非空白（图片与 <4 字短行永不翻）；无「缓存命中」。
- 重翻=长按多选（唯一入口）：长按进选择→加减选→点空白/返回退出（切章/开面板/切模式/离开也清，翻页不清）；按钮语义随选中集（全未翻=翻译/全已翻=重翻/混合=翻译+重翻）；按每批段数拆请求逐批上屏，队列走 `translateExact`（不过规划器）。
- 清除选中译文（共用选中集）：有已翻段才显示回收站（`showClear = translatedSelected > 0`）→弹窗报 N=选中且已翻→删库+重载本章；清译文=显式编辑，`clearSelectedTranslations` 当场 `pauseToManual()`；刚清完不立刻翻回，之后再开自动/增量按普通未翻段翻（`NovelTranslationQueueTest`「清掉译文的段重新开启自动照常翻」）。
- 阅读位置=`NovelAnchor(段号, 段内比例)`：一段可跨多页，只按段号会落段首；翻页锚点取本页首 segment 的比例，恢复找包含该比例的页；滚动锚点记「首可见段滚过多少」，`scrollToPosition` 后补偏移。`pageOfParagraph` 只给「含该段第一页」，不要拿来恢复（`NovelAnchorPageFlowTest`/`NovelAnchorTest`）。
- 锚点也是强制分页点（`paginate(anchor=…)`→`forceBreak`）：`pageOf` 只给含锚点的页，锚点可能在页尾，译文更短时被挤回上一页；带位重排让锚点行另起一页，重排前后首行同一行。锚点进 `NovelChapterRepository.load` 缓存键（滚动/跳章末不传）；行号用同一份 layout 的 `getLineForOffset` 反查。锚点后正着填、前倒着填（`paginateAround`）；锚点在页上半部分不强分（`shouldForceBreak`）。
- 带位重排期间锚点钉住（`carryAnchor`）：`pageOf` 只给页，落位后 `onPaged` 若重取成页首，页首永远靠前→每批退一屏、误差累积、单向往回跑。只有真导航（滑动/点按翻页/拖进度/切章/换模式）可重取；不能「落地后清」（ViewPager2 同帧末补发 `onPageSelected`）。`refreshTranslations` 取锚点在读完译文后；重排后页数缩到当前页号以下会重置第 0 页→刷新页表后紧跟 `setCurrentItem`。
- 「本章翻完」分母=整章可翻译段数：SQL `COUNT(*)` 数库里行，而行按批惰性写；只写本批会让分母=已翻数。`translateBatch` 开翻前 `ensureChapterRows` 补整章 IDLE（`insertIgnore` 幂等）；章行/筛选用 `NovelChapterStateAdapter.totalOf`。
- 「本章多少字」=整章可翻译段字符和（`charCountOf`，按 `SPLIT_VERSION` 缓存），不是库里行数。`ensureChapterTotal` 与分母一次取回，显示「已翻 3/40 · 12,345字」（`novel_chapter_progress_chars`，中文无空格；分母/字数 0 时只显进度）。
- 增量=跟当前页的窗口：当前页第一段往后「向后批数 × 每批段数」段；用完停，翻页窗口自前移（`aheadLimitPara`）；面板显示换算段数，改批数/段数重算（`refreshDerivedUi`）。窗口起点取当前视野全部段（`currentPageSpanIndexes`，含图片/短行），不是锚点那份可翻译段：本页无可翻译段会退化成章首→`remaining` 0、只弹「已向后翻完 0 批」却不翻；`anchorForMode` 此时用窗口起点向后（自动模式不变）。
- 状态芯片显示页/段，不显示章号；DRAINED 不喊「已翻译」（本页完/窗口完/本章完/批失败跳过）。
- 滚动进度条按像素比例（`NovelScrollProgress`）：段落按空行切，几万字可能整章一段，按段序号恒 0/1；取 `computeVerticalScrollRange/Offset/Extent`。绿条按段序号等分切片；拖拽寻页按比例（`seekScrollTo`）并循环补齐。程序化 `scrollToPosition` 不派发 onScrolled，续读靠 `novelScroll` layout listener 补刷，且必须「首可见段变了才刷」，否则每帧死循环（`NovelScrollProgressTest`/`NovelScrollRebindTest`）。
- 双语段距 ×1.8（`BILINGUAL_PARA_SPACING_FACTOR`，`NovelPanelStyle.textStyle` 乘）：段距不拉开分不清译文归属；只作用排版，不改用户设置 dp。
- 琥珀高亮（`COLOR_ACTIVE_BATCH`）：只在 `TRANSLATING`/`WAITING_LOCK` 高亮在飞段，出结果立刻擦；失败由面板明细+红条报。高亮底铺满整行+8dp 圆角（`HIGHLIGHT_CORNER_DP`）。四色：选中蓝/翻译中琥珀/失败红/刚翻完绿（`COLOR_LAST_TRANSLATED`，只留最后一次落库段，换章清）；插图用不透明 `BORDER_*`（`NovelReaderTranslateRulesTest`「等页面稳定且黄底只画当前屏」）。
- 三态图标自绘 `ic_display_{translated,original,bilingual}`：不得与 `ic_reader_translate` 同形；不描汉字字形；原文=多行细行/译文=粗行+短行/双语=上下两块。
- 默认行距 1.4×；`migrateLineSpacing` 把「还停在旧默认」的迁到 1.4，自己调过的不动。
- 段距与字号/行距解耦：`paragraphSpacingDp` 只夹 `PARA_SPACING_ABS_MIN..PARA_SPACING_MAX`，`sb_para_spacing` 只设固定 min/max。别接回「段距 > 行距」动态下限：SeekBar 会把 progress 夹到新区间，调字号/行距时段距滑块自己跳（`NovelPanelStyleTest`「改行距不动段距」「改字号不动段距」）。
- 导出落点=手机 Download（`MediaStore.Downloads`+`RELATIVE_PATH=DIRECTORY_DOWNLOADS`，同漫画 `writeToDownloads` 与 `toast_saved_to_download`）。不写 `getExternalFilesDir()`（Android 11+ 文件管理器进不去、卸载即删）。重名交 MediaStore，写完回读实际名再提示。拼字节拆 `NovelExport.writeBook`（可单测）；MediaStore 层只真机验（`NovelExportTest`）。
- 模型切换立即生效：`chapterStore()`（`storageOnly`）与 `translatorOrNull()`（按 `TranslatorFactory.textConfigFingerprint` 缓存，配置变更/`onDestroy` 显式 `release()`）分离；`NovelChapterJobHost.invalidateTranslator()`/`shutdownAll()` 及 `NovelImagePipeline` 同样释放底层引擎；设置页只写 prefs，阅读器监听 `NovelEngineConfig` 并丢弃旧缓存。
- 队列事件驱动空闲挂起：`eventDrivenIdle = true`，`DRAINED`/`panelOpen` 挂 `wakeSignal`（空闲 0 轮询）；翻页、滚动范围变化、章节加载、面板关闭调 `notifyStateChanged()`；`selectableOnScreen()` 用 `paragraphsByIndex` 做 O(1) 查找（`NovelTranslationQueueTest`）。

**未做**：真机端到端翻译验证（仅单测+装机）。

样本：`tools/gen_novel_fixtures.py --repo` 生成英/日/韩长样本（每章 100 段，固定种子）。样本须用被翻译侧语言（中文样本测译中无效，`NovelPaginationRealismTest` 有语言占比守卫）。
