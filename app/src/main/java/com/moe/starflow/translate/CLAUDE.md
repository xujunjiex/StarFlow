# 翻译服务模块

> 范围：本文记录 `translate/` 的当前实现约束。跨模块规则见仓库根目录 `AGENTS.md` 和 `CLAUDE.md`。源码与测试为准；实现变化后同步更新本文。

## 翻译执行模式

`TranslationExecutionMode`（默认偏好 `translation_execution_mode`）有三种全局模式：

| 值 | 模式 | 行为 |
|---|---|---|
| `TRANSLATE(0)` | 文本翻译 | 本地 OCR → 文本翻译（原有链路） |
| `OCR_ONLY(1)` | 仅 OCR | 只识别并上屏/落库原文，不调用翻译 |
| `IMAGE(2)` | 图片直传 | 整张图交给云端图片接口，**不获取 `OcrLock`、不加载本地 OCR/检测模型** |

- 旧键 `Translate_Mode` 只作为兼容镜像：`set()` 会同步写（图片=1，其余=0）；读取时新键缺失且旧键为 1 才迁移成 `IMAGE`。业务代码只读 `isImage` / `isOcrOnly`，不要再读旧键。
- 图片接口由 `ImageTranslatorFactory` 按 `Pic_API` 创建：百度（`BaiduTranslationImage`）、腾讯云（`TencentTranslationImage`）、自定义（`CustomTranslationImage`）。每个宿主持有自己的实例，接口回调不回收调用方位图；只回收 `ImageUpload` 生成的缩略副本与临时文件。
- 百度 / 腾讯的响应解析在 `BaiduImageResponseParser` / `TencentImageResponseParser`：坐标是**上传位图空间**，`ImageUpload.scaledToOriginal` 再映射回调用方原图。自定义接口只有 JSON 文本路径，`blocks` 恒为空。
- 自定义接口的「JSON 响应路径」**支持对象属性 + 数组下标**（`data.translation`、`data.list[0].text`、`a[0][1].b`），实现在 `translationapi/customtranslation/JsonPathParser.kt`，自定义文本与自定义图片**共用这一份**（上游萌译同款语法）。⚠️ 别再写成「按 `.` 切分只认 JSONObject」：把译文放在数组里的接口会直接报 Invalid JSON path（`JsonPathParserTest` 覆盖）。
- ⚠️ **图片请求在同一个宿主里必须串行**：`TranslationPicAPI.cancelTranslation()` 取消的是**该实例上全部在飞请求**（接口没有单请求句柄）。现有四条路径（手动/自动/增量/章节）都在“准备”阶段发请求且串行，取消只命中自己；若以后要像文本翻译那样并发 N，必须先让每个请求持有自己的接口实例，否则取消会把别人的请求一起掐掉、等待方永久挂起。
- 图片结果按宿主分派：游戏/视频走既有 `TranslationResultView` 文本结果；漫画悬浮窗和导入阅读器有坐标时复用 `TranslatedBubble` / `OverlayRenderer` 画回原图，无坐标时用文本结果窗口/弹窗；小说插图有坐标时写 `NovelImageTextBlock`，无坐标时写 `NovelImageTranslation.plainText` 并显示文本弹窗。
- 图片模式的语言表来自 `TranslateTools.getLanguagesList(..., forImage = true)`（百度/腾讯 raw 资源；自定义无表）。文本翻译页与小说正文**必须显式传 `forImage = false`**，图片模式不能改变文本翻译的可选语言。
- 实际异步请求通过 `TranslationBusyRegistry`（可用 `begin()` 返回幂等 `Token`）登记；模式页在 `OcrLock`、章节任务或图片请求进行中拒绝切换。切换模式/图片接口后，服务按新配置重建翻译器并释放旧实例。

### 图片直传的日志与排障

图片直传的失败**几乎都发生在一次 HTTP 往返里**，而用户能提供的只有「关于 → 日志 → 导出」的 `starflow.log`（按 `LogCollector.MAX_ENTRIES` 滚动）。所以三个接口类（百度/腾讯/自定义）**不再用 `android.util.Log`**，统一走 `LogCollector` 的 `ImageTranslationLog`，tag = **`ImageTranslate`**。

**每条请求恰好两行**（`Session` 负责收尾，`ok/fail/cancelled` 只生效一次）：

```text
→ provider=baidu ctx=reader page=12 lang=ja->zh src=2100x2970 upload=1240x1754 scale=0.590
✓ provider=baidu ctx=reader page=12 http=200 blocks=23 textOnly=false chars=412 bytes=412KB 1830ms
✗ provider=custom#1 ctx=novel image=pic.jpg stage=provider code=54001 http=200 1870ms msg="..."
⏹ provider=tencent ctx=game 1200ms
```

| 字段 | 含义 |
|---|---|
| `provider` | 稳定 id：`baidu` / `tencent` / `custom#<序号>`（**不随界面语言变**） |
| `ctx` | 宿主与位置：`reader page=N` / `novel image=<文件名>` / `manga-overlay` / `game` / `factory` |
| `stage` | 失败层：`config`（没配置）/ `encode`（缩放或编码失败）/ `request`（请求构造）/ `timeout` / `network` / `http`（非 2xx）/ `empty`（空 body 或空结果）/ `parse`（结构不符）/ `provider`（服务商拒绝） |
| `code` / `http` | 服务商错误码（百度 `error_code`、腾讯 `Error.Code`）与 HTTP 状态；没有就是 `-` |
| `bytes` / `ms` | 上传 JPEG 字节数（共用 `ImageUpload.encodeJpeg`，质量 95）与本条请求耗时 |
| `blocks` / `textOnly` / `chars` | 返回坐标块数、是否只有文本、译文长度 —— 用来判断「有坐标却没画出来」这类问题 |

- **凭证与图片内容永不入日志**：错误消息与响应预览统一过 `TranslationResponseDiagnostics`（`api_key`/token/password 等打码，截断 240 字）。改日志文案时不要绕过它。
- **还没发请求就失败也要留痕**：`ImageTranslationLog.configMissing(...)`（凭据缺失 / 自定义配置缺项）与 `prepareFailed(...)`（位图缩放/编码失败）。⚠️ `configMissing` 按**宿主 + 原因** 30s 节流：未配置时阅读器/小说**每页都会试一次**，不节流会一次整章就刷满 300 行。
- **取消记 `⏹` 而不是失败**：用户自己点停止不该在日志里长得像接口故障；`CancellationException` 继续向上抛（渲染与落库都靠它判断"别写库"）。
- **看日志的顺序**：先按 `ImageTranslate` 过滤，再用 `ctx` 定位那一页/那张图；`stage=provider code=...` 直接查服务商错误码文档，`stage=timeout/network` 是网络与代理问题，`stage=parse` 才是「响应格式变了」——需要拿 `msg` 里的响应预览对照接口文档。
- ⚠️ **字段名是排障契约**，改它要同步 `ImageTranslationLogTest`（断言两行结构与脱敏）和本节。**不要**按像素/文字块打日志：300 行窗口会被一页漫画冲干净，故障现场反而没了。

## 简繁转换（离线替换表，`translate/cc/`）

**简体 ⇄ 繁体不走翻译模型**：命中这一对语向时用 OpenCC（Apache-2.0）的词典做字符串替换。
表**不打进 APK**，由「设置 → 翻译模型配置 → 简繁转换表（离线）」按需下载（1.2 MB / 8 个 txt）。

### 数据与下载

| 项 | 值 |
|---|---|
| 文件 | `STCharacters` / `STPhrases` / `TSCharacters` / `TSPhrases` / `TWPhrases` / `TWPhrasesRev` / `TWVariants` / `HKVariants`（.txt） |
| 条目 | 59,731 条；原始 UTF-8 1,200,718 B（`STPhrases` 独占 1.0 MB） |
| 落盘 | `getExternalFilesDir("cc")`（`CcPack.DIR`） |
| 清单 | `assets/models/downloadinfo.json` 的 `ZH_SCRIPT_CC_GROUP`；`ModelKey.ZH_SCRIPT_CC_GROUP(4001)` |
| 来源 | 固定 commit `CcPack.COMMIT` 的 `raw.githubusercontent.com/BYVoid/OpenCC/<sha>/data/dictionary/...`（**改表必须换 SHA 并同步 MD5/大小**） |

- 文件**逐字保留上游内容**（含文件头许可注释），不做任何格式转换；`CcPackCatalogTest` 钉住 8 个文件名、
  体积、MD5 与 `CcPack.TOTAL_BYTES`（对不上就是「下完判损坏 → 删除 → 重下」的死循环）。
- 下载走 `download/` 既有管线（前台服务、通知、`.part` 断点续传、MD5 校验、暂停/恢复/删除），
  **不新写下载逻辑**；`download/` 里 `baseDirFor`（Repository 与 Service **两份**）与 `displayName`
  是穷尽 `when`，改 key 会直接编译不过。

### 链路（与 OpenCC config 等价，**必须分层**）

| 语向 | 步骤 |
|---|---|
| 简 → 台 | `STPhrases+STCharacters` → `TWPhrases`（用词，可关） → `TWVariants`（字形） |
| 简 → 港 | `STPhrases+STCharacters` → `HKVariants` |
| 简 → 通用繁 | `STPhrases+STCharacters` |
| 台 → 简 | `TWPhrasesRev`（用词回退） → `TSPhrases+TSCharacters` |
| 港/通用繁 → 简 | `TSPhrases+TSCharacters` |

⚠️ **不能把用词表塞进第一遍**：`TWPhrases` 的键是**繁体**（`軟件 → 軟體`），简体输入 `软件` 在第一遍
只匹配得到 `STPhrases` 的 `软件 → 軟件`；用词层必须在**第一遍产出繁体之后**再扫一遍 —— 这正是
OpenCC `s2twp` 用多步 `conversion_chain` 的原因。

⚠️ **香港只有字形**：OpenCC 没有官方港式用词包；`HKVariantsRev` 是构建期生成物、不随仓库分发，
所以 `zh-HK → zh` 不还原 `衞/綫/説` 这类港式字形（本 app 的语言表本来也只提供 `zh` 与 `zh-TW`）。

### 判定与接线

- `ScriptVariant.kindOf/directionOf` 是**唯一判据**：简体 `zh/zh-CN/zh-SG/zh-Hans*`、台湾 `zh-TW/zh-Hant-TW`、
  香港 `zh-HK/zh-MO`、通用 `zh-Hant`；`auto` 一律**不转换**（原文可能本来就是繁体，s2t 会把 `干→幹` 改坏）。
- `ChineseConversionTranslation` 是**逐请求**路由器（不是建对象时判一次）：主页允许翻译中切语言，
  阅读器还会按行传不同源语言。**委托引擎延迟创建** —— 简繁请求永远不实例化 NLLB / LlamaCpp / 在线 API。
- 工厂：`TranslatorFactory.create` 在开关打开时返回路由器（`createDelegate` 保留原有逐行逻辑）。
  ⚠️ **只有「当前偏好语向就是简繁」才是延迟委托**；其它语向仍然在建对象时预建委托
  （否则「引擎未配置/模型未下载/凭据缺失」的报错时机与 `null` 返回值都会变）。当前语向是简繁时
  顺手 `LlamaCppSharedHolder.releaseIfNotCurrent(null)` 把模型换出内存。
- 目标语言表：`TranslateTools.getLanguagesList(type=2)` 在**表已下载**时补 `zh`/`zh-TW`
  （NLLB 资源里没有 `zh-TW`，不补这批用户选不到）；未下载**不补**，否则 NLLB 会报不支持的语言。
- 热生效：`zh_script_table_enabled` / `zh_script_table_tw_wording` 已并入
  `FloatingBallService`(:~657) / `MangaFloatingService`(:~458) 的重建分支与 `NovelEngineConfig.KEYS`。
- 状态栏/引擎名：`TranslatorNames.of` / `TranslatorFactory.engineLabel` 命中也显示「简繁转换表」。

### 未下载 / 被删除的降级

工厂不接管 → 原引擎照常翻译；首次遇到「简繁 + 表缺失」用 `TranslationStatusOverlay.showSticky` 提示**一次**
（`cc_need_download_hint_shown`），不打断翻译。若连引擎都没有，路由器返回带指引的 Error（`cc_engine_missing`）。

### 本地重计算语义（`LocalHeavyAware`）

`translate/LocalTranslationEngine.kt` 的 `isLocalHeavyEngine()` 现在**先问接口**：路由器回答
「当前语向不是简繁 && 配置的引擎是本地引擎」。简繁替换是毫秒级，**不该占 `LocalTranslationCoordinator`**
（否则正在超分时会莫名提示「等待其他翻译」）；真转交给本地模型时必须占锁 + 用 stall 超时。

### 性能与日志

- 解析：整文件解码成 `CharArray` 手工扫描（**不要改回 `readLine()` + substring**，5 万行会多花几百毫秒）；
  紧凑存储 `CharArray + 偏移索引`（~1.2 MB，不用 `HashMap` 的 ~6 MB）。实测 `STPhrases` 30 ms、`STCharacters` 13 ms。
- 预热：路由器创建时（语向已是简繁）与下载完成后各预热一次（`ChineseScriptConverter.warmUp`）。
- 日志 tag `ChineseConv` / `CcTranslate`：加载一行（条目/耗时）、失败一行；**不逐条打请求日志**。

### 守卫

`ScriptVariantTest`（语向归类）、`CcTableTest`（解析/最长匹配/identity/坏行/增补平面）、
`ChineseScriptConverterTest`（词优先、台港字形层、用词开关、双向、fail open）、
`ChineseConversionTranslationTest`（简繁不建引擎、其它语向延迟委托、开关/表缺失降级、取消）、
`CcPackCatalogTest`（清单 8 文件 + MD5/体积 + 枚举键 + NovelEngineConfig 监听）、
`TranslateToolsScriptTableTest`（目标表注入两态）。

## 自动翻译

**翻译中单击悬浮球（终止/确认语义，游戏/漫画通用）：**
- 手动翻译中单击：**无部分结果上屏 → 直接终止 + 提示「已停止翻译」**（不弹确认）；**已有部分结果**（分批渲染首批 / 本地模型流式已出字）→ **弹「停止/继续」确认框**避免误丢
- 自动翻译开启 + 正在翻译：单击**只提示**「翻译中...终止翻译请关闭自动翻译」（终止=双击悬浮球关自动翻译）；自动开启 + 空闲时单击=强制翻译当前页
- 强制关闭自动翻译时翻译在途 → 同样丢弃部分结果不保存
- 标志：漫画 `partialRenderShown` / 游戏 `partialResultShown`（渲染上屏才置位）；`translationCancelled` 贯穿保存路径，取消后不写库

### 游戏翻译（像素驱动）

**核心文件：** `AutoTranslateEngine.kt`（状态机）、`FloatingBallService`（主服务）、`GameOcrEngine.kt`（OCR 封装）、`PixelCompare.kt`（像素比较）、`GameDebugOverlay.kt`（调试浮窗）

**悬浮窗语言切换：**
游戏和漫画模式的悬浮菜单都支持运行时切换源语言。
- **循环仅在常用的 4 个源语言间转：中(繁)zh-TW → ja → en → ko**（`OcrEngineGroup.FLOATING_COMMON_LANGS`）；完整源语言目录只在主页可选
- **逻辑统一收敛到 `OcrEngineManager.cycleFloatingSourceLang`**，游戏/视频和漫画共用一份实现，按各自实际 OCR 路径筛选语言
- 只循环「常用 ∩ 当前模式 OCR 引擎支持」的语言，跳过不支持的；RT-MANGA 在漫画模式仅支持 ja，在游戏/视频模式映射为 ML Kit
- 悬浮窗与主页**读写同一个 `Source_Language` pref**，一一对应；悬浮窗切换后主页选中同步更新
- 自动翻译时禁用切换，显示提示
- 切换后不关闭菜单，显示新的语言名称
- 实时生效：切换后下次翻译使用新语言
- 主页语言切换限制已移除，翻译运行中也可在主页切换语言

**状态机：**
```text
IDLE（跳过OCR）──像素变化──→ CHANGED ──稳定1帧──→ STABLE_1 ──稳定2帧──→ STABLE_2（触发OCR）→ IDLE
```
- IDLE：翻译完成后进入，像素不变则跳过 OCR（节省性能）
- CHANGED：像素和上帧不同，重新计数
- STABLE_1/STABLE_2：连续稳定帧，达到 2 帧触发 OCR
- 稳定性检测可关闭：关闭后像素变化立即触发 OCR（适合视频字幕）

**LRU 缓存：** `LruCache<String, String>(20)`，OCR 文本精确匹配，命中直接返回翻译结果

**像素比较（PixelCompare）：** YIQ 感知色彩差异（移植自 pixelmatch），在 `Dispatchers.Default` 上按 `sampleBitmapPixels`（≤64k 像素自动降采样）+ 达到 `diffThreshold`（默认 1%）即早退执行。

**自适应调度与设置：**
- **不再提供手动检测间隔**（已移除 `pixel_check_interval` / `Game_Pixel_Check_Interval`）：
  - 录屏模式：活跃/稳定期 `150ms`、连续 `IDLE` 3s 后降频 `500ms` 兜底，新帧到达通过 `Shooter` 回调即时唤醒；`frameSeq` 未变时零拷贝跳过或推进状态；裁剪区直接局部拷贝，免 13MB 整屏分配；翻译完成后立即衔接下轮检测；关闭稳定性检测时首帧即翻。
  - 无障碍模式：基础 `400ms`，截图回调在后台线程拷贝位图；限流或失败通过 `ScreenshotManager.failuresFor(GAME)` 自动退避（`500→800→1200ms`），避免永久卡死。
- `Game_Pixel_Similar_Threshold`：像素变化阈值（默认 1%）
- `pixel_stability_check`：翻页稳定性检测开关（默认关）

**OCR 引擎（游戏模式）：**
- ML Kit、PP-OCRv5、PP-OCRv6；选中共享组 RT-MANGA 时，游戏/视频路径固定解析为纯 ML Kit
- 悬浮切换顺序：v5 → v6 → ML Kit（`FloatingBallService.engineCycle` + `engineLabel()`）；旧引擎编号 `2` 迁移到 ML Kit
- ML Kit 和 PP-OCRv5 固定使用直接合并（不保留换行）

**竖排读取方向（`Game_Text_Direction`）** —— 与漫画的 `Manga_Text_Direction` 是**独立两项**：
- 个性化页「翻译结果设置」；`FloatingBallService.readVerticalDirection()` 每次识别**现读**
- **只对 PP-OCRv5/v6 生效**；ML Kit 使用自身的阅读顺序。游戏/视频路径不调用 MangaOCR
- 生效链：`GameOcrEngine.recognize(bitmap, dir)` → PP 路径 `OcrResult.toReadOrderText(dir)`
  → `PPOcrDetGeometry.sortDetCandidates(boxes, scores, dir == LR)`
- ⚠️ **两模式的「生效半边」不同，排查时最容易在这里走错路**：

  | 模式 | 谁把方向落进 `verticalScanFlowIsLr` | 结果 |
  |---|---|---|
  | 漫画 | `PPOcrV5/V6Engine.refreshParams()` 读 `Manga_Text_Direction` | det 序与最终序一致 |
  | 游戏 | **无人**（`refreshParams` 只读漫画 key） | det 内部用漫画方向，最终序由 `toReadOrderText` 按游戏方向**再排一次**覆盖 |

- ⚠️ **已知未修**：游戏模式下 `Game_Text_Direction` 进不到 `verticalScanFlowIsLr`。
  当前被 `toReadOrderText` 覆盖，所以**最终文本顺序是对的**，但 det 与最终是两套方向 ——
  两个设置相反时内部是打架的。修法是把方向**显式传进 `runOCR`**（而不是让它自己读 prefs），
  未做。排查时若出现「设置了却像按另一个方向读」，先查这里。

**调试浮窗（GameDebugOverlay）：** 关于页面开启，显示状态 + 像素差异 + 耗时，点击展开日志面板（最近 20 条，自动去重）

**翻译结果容器（TranslationResultView）：**
- 继承 `FrameLayout`，包含 TextView + 锁定按钮（左上角）+ 关闭按钮（右上角）
- 默认解锁状态可拖动，锁定后不可拖动
- 关闭后再次点击悬浮球：有缓存显示缓存，无缓存触发新翻译
- 自动翻译中临时关闭后，下次翻译自动恢复显示
- 自动翻译时不能关闭悬浮球
- 可穿透性：⚠️ 结果容器本身**没有 alpha 开关**（原来这条写的是"通过 alpha 控制"，代码里查无实现）。半透明是**悬浮球**自己的 `Floating_Ball_Alpha`；漫画侧的"穿透"是复制模式的触摸分支（`isCopyMode`）

**结果上屏只有一个入口：`FloatingBallService.showGameResult()`**。五条成功路径 —— 自动模式的
内存 LRU 命中、自动模式的数据库命中、手动模式的数据库命中、`translateByText` 的成功回调、
`translateByPic`（图片翻译，`source = null`）—— 都必须走它。它负责三件事，别在调用点各写一遍：
① 记入最近译文队列（`GameRecentResultQueue`，只保存译文，按完成时间从旧到新）；
② 按设置渲染单条 / 多条（`renderResults`）；③ 确保结果窗口在屏（`showResultView`）。
⚠️ 失败、流式中间态（`onPartial`）、仅 OCR 的原文**不进**最近列表，也不走这个入口
（它们仍然直接 `translationResultView.setText(...)`）：它们不是「翻译完成」。

**「最近多条译文」设置**（键与解析都在 `translate/GameRecentResults.kt`，XML 在 `personalization.xml`
的「游戏/视频翻译结果设置」分类）：

| 键 | 默认 | 语义 |
|---|---|---|
| `game_recent_results_enabled` | `false` | 打开后浮窗一次显示最近 N 条译文（多条只画译文，相邻条目之间是**满宽实线**，不拼原文） |
| `game_recent_results_count` | `3` | 条数，字符串存储，取值收敛到 1..5；上限 5 是因为浮窗 `wrap_content` 且**不带滚动** |

⚠️ **「同时显示原文」只在单条模式生效**：多条模式刻意不拼原文（N 条再拼原文会高到出屏），
所以开了「原文 + 译文对照」的用户切到多条后看不到原文 —— 这是有意的取舍，别当 bug 修。
**与此配套**：开启多条显示时，设置页的「显示原文」被禁用（灰掉）并把摘要换成
`show_source_text_disabled_summary` 说明原因，关闭多条后自动恢复 —— 否则用户会以为设置坏了。
三者（多条显示 / 条数 / 显示原文）的可用性统一由 `PersonalizationConfig.syncResultSettingsAvailability`
一处决定（开关变化时 `view.post` 同步一次、`onResume` 再补一次），**别在别处再写 `setEnabled`**。
⚠️ 单条模式拼原文用的是 `lastRenderedSource`（**本条结果**的原文），**不是** `lastTranslatedSource`
（那是「重新翻译」用的、只有文本翻译才更新）。图片翻译没有原文文本，用后者会把上一次文本翻译
的原文贴到这次图片译文上。
⚠️ 最近译文队列**只活在本次服务会话里**（`onDestroy` 清空），不落库、不从数据库恢复：
历史里同一原文会被 `refreshGameCache` 覆盖成一条，用它当「最近 N 条」会给出错误顺序。

⚠️ **多条之间的分隔线不是字符**：`TranslationResultView.setEntries()` 用 `LineBackgroundSpan`
在占位行上按 `layout.width` 画满宽实线，颜色取 `textView.currentTextColor`（跟着「字体颜色」设置）。
不要退回 `————————` 那种字符画线 —— 字符数固定，框一宽/字号一大就只剩前半段，
而 `drawBackground` 回调里的 left/right 是**当前行文本边界**（占位行只有一个空格 ⇒ 画出来很短），
必须用 `layout.width` 才铺满。

**「游戏分屏翻译」分类**（`personalization.xml`）：给「游戏在主屏、结果只在副屏主窗口看」的用法，
两个开关配套使用。

| 键 | 默认 | 语义 |
|---|---|---|
| `game_hide_result_overlay` | `false` | **不在游戏画面显示结果浮窗**：结果只进主窗口历史 |
| `history_auto_refresh` | `true` | 历史页自动刷新（实现在 `ui/history/HistoryFragment`，见 data 模块说明） |

⚠️ **`game_hide_result_overlay` 的语义是「永不显示」，不是「翻译中临时隐藏」**：`showResultView()`
第一句就返回，翻译**完成后也不会**弹出来。文案按这个口径写，写成「翻译时隐藏」用户会以为翻译完会弹。
收口就在 `showResultView()` 一句，四个调用点（`doTranslate` / 自动翻译 / 缓存命中 / `showGameResult`）
自动跟随；框选（`CropView`）、截图、OCR、翻译、入库都不依赖这个窗口。
- 开着时浮窗不能当「复制译文 / 重新翻译」的入口 —— 只能从悬浮菜单的历史对话框走，摘要里要写清。
- 流式中间态永不上屏 ⇒ `partialResultShown` 不置位 ⇒ 手动翻译中单击悬浮球退化成**直接终止**
  （不弹「停止/继续」确认）。逻辑一致，别当 bug 修。
- 开着时「多条显示 / 条数 / 显示原文」全部失效（浮窗根本不出现），由
  `PersonalizationConfig.syncResultSettingsAvailability` 统一灰掉。
- ⚠️ **图片翻译（`translateByPic`）不写历史**，所以隐藏浮窗时它没有任何地方能看到结果（只有状态浮窗一闪）。
  刻意**不做**「隐藏时补写历史」：落库与否不该由显示开关决定，而且图片翻译没有原文
  （`sourceText = null`），落库既不能按原文去重、复制/导出时原文为空，`saveToCache` 还会走
  `evictIfNeeded` 把别的游戏历史挤掉。真要让图片翻译进历史，应该是「一律写」的独立改动。

**悬浮球长按延迟：** 默认 300ms（`FloatingBallConfig.LONG_PRESS_DELAY`）

## 用户自定义「翻译前 / 后处理」脚本

设置项在个性化页的「文本预处理与后处理」分类，键与预置模板都在 `translate/TextTransformScripts.kt`：

| 键 | 默认 | 语义 |
|---|---|---|
| `text_transform_enabled` | `false` | 总开关；关闭时翻译路径完全不碰脚本 |
| `text_transform_pre` | `return s;` | 原文脚本：**送进翻译引擎的文本** |
| `text_transform_post` | `return s;` | 译文脚本：**引擎返回的译文 → 最终上屏/入库的译文** |

执行器 `translate/TextTransformer.kt`（Rhino，纯 Java 的 JS 实现；用它的理由与 `compileFunction` 的
坑见该文件注释）。接线只有两个方法：`FloatingBallService.preprocessSource()` 与
`postprocessTranslation()`，两者都在总开关关闭时原样透传。

**硬约束（改之前必读）**

- ⚠️ **必须跑在 `Dispatchers.Default` 上**：本服务没有「翻译线程」——`translateByText` 由主线程的
  截图 collector 与点击回调进来，成功回调也在 `Dispatchers.Main`。因此 `translateByText` 是
  `suspend`，前后处理各自 `withContext(Dispatchers.Default)`；非协程回调（历史对话框长按、
  `retranslateCurrentText`）用 `lifecycleScope.launch` 起它。别把脚本改回就地同步执行。
- ⚠️ **翻译前处理只改「喂给引擎的文本」**：缓存查找、历史 `sourceText`、LRU、AI 上下文仍然用
  **原始 OCR 原文**。否则处理后的文本与库里存的原文对不上 → 同一个画面每轮都判「未命中」而反复重翻。
- ⚠️ **只处理最终译文**：流式中间态（`onPartial`）不处理后处理 —— 逐段套用（如「加方括号」）会得到
  一堆半截结果；最终 `callback` 的 Success 才处理一次。
  **代价**：译文脚本的结果会随 `saveTranslationToCache` / LRU 落库，改脚本后旧画面走缓存仍是旧结果。
- ⚠️ **脚本失败一律按原文返回**（`apply` 里 catch + `LogCollector.w`）：翻译是主流程，
  一段可选脚本不能让它失败。前处理结果为空、后处理结果为空（而引擎译文不空）时都退回上一级文本。
  **返回 `undefined`/`null`（忘了写 `return`）也按原文返回** —— 否则字面量会当译文喂给引擎。
- ⚠️ **超时保护有边界**：靠「全局 Context 工厂」的指令计数回调（`initGlobal` + **必须**
  `optimizationLevel = -1`，否则回调根本不触发）。它拦得住纯 JS 死循环，**拦不住**单条指令里的
  Java 耗时（灾难性回溯的正则、`'x'.repeat(1e9)`）。锁用 `tryLock`：上一次卡死时后续调用等
  一个超时就按原文返回，不会把翻译链路永久钉死。
- ⚠️ 不要用 `Context.compileFunction(...)` 编译用户脚本：该版本不会把源码当**函数体**解析，
  `return s;` 直接报 `EvaluatorException: invalid return`。现在是自己包一层
  `function __starflow_transform(s) { ... }` 再取函数。
- 作用域用 `initSafeStandardObjects()` + `ClassShutter` 全拒：脚本拿不到任何宿主 Java 类。
- **作用范围**：只接在**游戏/视频的文本翻译**路径上（`translateByText`）。漫画气泡批翻
  （`TranslateUtils.translateBubblesBatch`）、小说章节翻译、`translateByPic` 都**还没接**。
- **release 要实测**：Rhino 的 keep 规则在 `minifyEnabled=true` 下出问题只会表现为「脚本静默不生效」，
  debug 正常不算验证过。

**悬浮球手势自定义：**
三个手势（单击/双击/长按）分配不同动作，互斥配置（不能重复）。
- `Constants.BallAction`：TRANSLATE(0)、MENU(1)、AUTO_TRANSLATE(2)、**CLOSE_FLOATING(3)**
- 存储：`SharedPreferences` String 类型（`Ball_Gesture_Single_Click` 等）
- 读取：`prefs.getString(key, "0").toIntOrNull() ?: 0`
- 配置 UI：`PersonalizationConfig` → 悬浮球分类下 3 个 ListPreference
- 选择时自动互换冲突项（如单击=翻译改为菜单，原菜单的手势自动变为翻译）

**自动翻译框选前置：** 启动自动翻译前必须先框选翻译区域（`mRectF != null`），未框选时提示"请先框选翻译区域"。

## 全局状态浮层 `TranslationStatusOverlay`

所有显示入口在复用现有芯片时也必须确保窗口已经附着；窗口被系统移除或 `updateViewLayout` 失败后走既有重新附着流程，不能只相信内存中的显示标志。`showSticky` 仍自动到期，`dismiss()` 保留 sticky；其他并行任务提示按各自句柄移除。

进程级单例 + `TYPE_APPLICATION_OVERLAY` 系统窗口，游戏/漫画/无障碍/阅读器/小说共用同一个浮窗
（多条消息在竖直容器里堆叠，最多 3 条，超出排队）。位置与时长读 prefs：`Status_Position`
（top/center/bottom）、`Status_Duration`（默认 2000ms），总开关 `status_overlay_enabled`。

| API | 语义 |
|---|---|
| `show(text)` | 追加一条（autoDismiss） |
| `showImmediate(text, autoDismiss)` | **替换**最顶部一条（进度/状态；`autoDismiss=false` = 常驻到被替换） |
| `showError(text, autoDismissMs = null, sticky = false)` | 红底、可点击复制。**默认常驻**（翻译失败等"等用户读完"）；`autoDismissMs` 到点自动消失（「说完就关页面」的报错，如阅读器本地文件丢失）；`sticky` 登记进 `stickyChips`，`dismiss()` 清屏时**保留**它（否则 `onDestroy` 那次清屏会把刚发的报错吃掉） |
| `showSticky(text)` | 普通提示，但存活期内不被 `dismiss()` 清掉（转屏这类通知） |
| `showRunning(text, toastIfUnavailable = false)` / `removeRunning(id)` | 追加一条**「进行中」芯片**（不替换顶部、不自动消失），返回句柄供**精确移除**。给「正在超分…」这类**必须与别的提示并存**的连续状态用。⚠️ `toastIfUnavailable` **只给用户主动点击那一路**传 true（一次点击一条，退化成 Toast 不刷屏）；批量/自动保持 false —— 那里退 Toast 会每页刷一条 |
| `setTopScreenY(screenY)` | 把提示条**顶边对齐到屏幕坐标**（像素）。**阅读器**用它在不改用户 `Status_Position` 的前提下让提示条紧贴章节胶囊下沿（`getLocationOnScreen` 实测胶囊下沿 + 2dp），`onStop` 传 null 恢复；`READER_TOP_OFFSET_DP = 66` 是**胶囊还没布局时的兜底估算**（同为屏幕坐标口径） |

- ⚠️ **参数是「屏幕坐标」，不是 `LayoutParams.y`**（2026-10-01 用户报「提示还是太靠下，一直在原地都没动」的根因）：
  `TYPE_APPLICATION_OVERLAY` 窗口会被 WMS 按系统栏/刘海**内缩**（真机 `Frames: parent=[0,138][1220,2660]`，
  即窗口 `y=0` 对应屏幕 138px），而阅读器窗口是 `layoutInDisplayCutoutMode=always` 的**整屏**窗口
  （`frame=[0,0][1220,2712]`，视图坐标 == 屏幕坐标）。宿主按 `pill.bottom` 推、浮层按窗口 y 用，
  中间差的 138px（≈42dp）就是"提示条永远比胶囊低一大截"。改这一区时**一律用 `getLocationOnScreen`**。
- ⚠️ **内缩量只能"量"，不能算**：WM 用的是 stable/override insets，阅读器沉浸全屏时
  `WindowInsets.statusBars` 会报 0 而 parent frame 仍是 138；也没有公开 API 能拿到。
  `TranslationStatusOverlay.calibrateTopOffset` 的做法是
  `内缩量 = getLocationOnScreen()[1] − 我们上次写进 LayoutParams.y 的值`（精确、跨版本、无假设），
  量到后重下发一次；每轮 `post` 一轮、上限 3 轮（`getLocationOnScreen` 可能读到尚未 relayout 的旧值）。
  守卫：`ReaderTopPillInsetTest`。
| `dismiss()` / `release()` | 清屏（保留 sticky）/ 释放容器 |

- ⚠️ **`showRunning` 存在的唯一理由是「并存」**（用户口径 2026-10：「超分执行时也要有提示，
  而且要和翻译中**一起出现**」）：现成的三条路都做不到 —— `showImmediate` 是**替换**顶部一条
  （超分一开就把「翻译中…」顶掉）、`show` 会自动消失（超分单页可跑几分钟）、`showSticky` 登记进
  sticky（翻译收尾那次清屏清不掉它，会赖在屏幕上）。所以新语义 = **追加 + 不自动消失 + 按句柄移除**。
  不进 `stickyChips`（任何一次 `dismiss()` 都会兜底收走它，防调用方漏移除）；槽位满时**优先挤掉
  最旧的同类芯片**，绝不先动普通/进度芯片（整章批量时每页都发一条，否则会把并排的进度芯片挤掉）。
  ⚠️ 芯片被 `showImmediate` / `showError` **复用改写**时会自动从句柄表摘掉 —— 否则那一页超分结束
  时会把这条已经变成进度/报错的芯片一起删掉。守卫：`TranslationStatusOverlayTest`。

- ⚠️ **`canDraw(context)` 必须由调用方判**：没给「显示在其他应用上层」权限时浮层**静默失败**
  （既不显示也不报错）→ 调用点要退回系统 Toast，否则用户"点了毫无反馈"。
  阅读器已把这条收敛成唯一出口 `MangaReaderActivity.notifyUser`（见 `mangaimport/CLAUDE.md`）。
- ⚠️ **`showImmediate` 是替换、`show` 是追加**：要换掉一条常驻的「正在…」芯片（`autoDismiss=false`）
  必须用 `showImmediate` 或先 `dismiss()`，否则新旧两条会一起挂着。
- ⚠️ 退出宿主（Service / Activity）时必须 `dismiss()`：它是**系统窗口**，宿主没了它仍会挂在别的应用上方。

## 双模式截图

截图方式通过 `Screenshot_Method` 偏好设置（关于页面选择）：
- **MediaProjection（默认）**：弹窗授权，门槛低，每次启动都要授权
- **AccessibilityService**：需要手动开启无障碍服务，永久有效

⚠️ **无障碍截图依赖 API 30**：`AccessibilityService.takeScreenshot()` 从 Android 11 才有。Android 10 机型（含底层仍是 API 29 的 HarmonyOS 3.0 老机型）只有录屏一条路：`checkScreenshotMethod()` 在低版本遇到 `Screenshot_Method=1` 时弹窗拦截并引导用户自己切到录屏，**不做静默回落**（偏好值不改写，服务仍按存储值创建 provider）。

截图、框选与漫画结果使用默认显示屏的同一物理像素空间。Android 14+ 请求整屏 MediaProjection，`Shooter` 在每次取帧时核对真实旋转角度、尺寸、密度和投影内容尺寸；180° 翻转同样重建缓冲并清除旧帧。调整失败不能返回旧帧。`Shooter` 的 `imageListener` 仅在 `listenerThread` 上持有最新一帧 `Image`（`maxImages = 3`，零堆分配与像素拷贝），由上层按需拉取：自动检测走零等待的 `captureLatestFrame` / `captureLatestCropped`（`frameSeq` 未变返回 `Unchanged`），手动截屏与藏球重截走事件唤醒的 `captureFreshFrame`。

截图结果携带唯一请求编号和不可变裁剪映射，游戏／漫画使用独立流（含失败流 `failuresFor`）。无障碍截图在后台线程执行位图拷贝与裁剪，在请求和回调之间再次检查几何；旧请求不进入新任务。裁剪越界或帧尺寸不符时，不回退成另一种坐标空间。

`OverlayWindow.context` 复用独立显示屏窗口 Context，`DisplaySize` 从其最大边界查询整屏尺寸。框选和漫画结果共用 `fullDisplayParams`；结果图片清除密度、保持像素 1:1。绘制前的实际窗口校验及结果生命周期见[漫画模块指南](../manga/CLAUDE.md#截图几何与结果对齐)。

- **悬浮窗 `WindowManager` 增删改约定（游戏/漫画共用）**：`addView` 后视图已同步登记到 `WindowManager`，但 `isAttachedToWindow` 在首帧布局遍历前仍为 `false`。`FloatingBallService` 与 `MangaFloatingService` 对 `cropView`、`resultOverlayView`、`translationResultView`、`floatingBallView`、复制按钮/点击层执行 `addView`、`removeView`、`updateViewLayout` 或置顶重加前，必须通过 `isViewInWindow(view)`（`view.isAttachedToWindow || isViewAdded(view)`，其中 `isViewAdded` 先判 `layoutParams as? WindowManager.LayoutParams`）与显式状态标志（移除后同步复位，如 `ballViewAdded = false`）校验；`onDestroy` / 停服清理 `lateinit` 窗口视图前先检查 `::xxx.isInitialized`。具体竞态案例与回归见[漫画模块指南](../manga/CLAUDE.md#异步取消与位图所有权)。

### 架构

```text
ScreenshotProvider（接口）
├── MediaProjectionProvider — Shooter 截图
└── AccessibilityProvider — 无障碍服务截图

ScreenshotManager（单例）
├── screenshotsFor(target): 游戏／漫画独立的截图流（含请求编号和帧映射）
└── eventTriggerFlow: MutableSharedFlow<String>
```

### 前台服务

MediaProjection 截图需要前台服务与有效投影授权。按各服务在 Manifest 中声明的类型启动：`MangaFloatingService` 按截图方式选类型 —— 录屏模式直接上报 `MEDIA_PROJECTION`（`getMediaProjection()` 要求该类型先就位），无障碍模式没有投影，Android 10–13 用无类型的 2 参 `startForeground`，只有 API 34+ 才用 `SPECIAL_USE` 占位（该类型 API 34 才存在，低版本不得上报）。`FloatingBallService` 按自身截图授权路径启动 `mediaProjection` 服务。不能把漫画常驻服务的类型策略无条件复制到其他服务，也不能在未满足投影授权条件时直接启动投影类型。
FloatingBallService 和 MangaFloatingService 在 MediaProjection 模式下自动启动前台服务。

## 章节翻译与超分共用的后台基础设施

章节翻译在后台继续，通过通知查看和操作；准备阶段串行，翻译阶段按设置并发。超分复用通知与保活设施，执行仍由独立的串行队列负责。

| 文件 | 职责 |
|---|---|
| `ChapterJobRunner.kt` | **纯协程调度器**（不依赖 Android，可纯 JVM 单测）：`ocr(page)` 阶段串行、`translate(page, prep)` 阶段并发 N、按章 `pause/resume/cancel`、`jobs`/`waitingPages` flow。调用方给「页号或批号」当唯一标识即可 |
| `TranslationJobs.kt` | `ChapterJobState` / `ActiveChapterJob`（通知栏用快照）/ `ChapterJobSource`（谁的快照）/ `TranslationJobRegistry`（**通知栏与前台服务的唯一数据源**） |
| `ChapterTaskWakeLock.kt` | 共享前台服务的 CPU 唤醒锁：运行、等待及在途清理时持有；仅暂停且无在途项时释放。10 分钟租约、每 5 分钟续租，服务每分钟检查，任务结束和服务销毁时释放，不点亮屏幕 |
| `TranslationJobService.kt` | `dataSync` 前台服务；单章复用服务通知，多章只增加当前章节通知。`ChapterNotificationQueue` 保留本轮已结束章节，汇总进度按每章完成比例计算，章节出队后分母不缩小；当前章操作与点击目标随执行章切换。无活动任务时退出 |
| `TranslationNotifyChannel.kt` | **通知通道的唯一创建入口**（`translation_progress` + **`IMPORTANCE_DEFAULT`**）：旧通道 `chapter_translation` 建成 `LOW`，而通道重要度**创建后 App 改不了** → MIUI 上不亮状态栏图标、容易被折叠，用户报的「整章翻译看不到通知」就是它；换 id 时顺手 `deleteNotificationChannel(旧 id)`。⚠️ **两条通知路径都必须调 `ensure`**：Android 8+ 往**不存在**的通道发通知是**静默丢弃**，而阅读器队列那条不算前台服务 —— 只用自动/增量、从没点过「翻译本章」的用户，通道根本没人建 |
| `ReaderTranslationNotify.kt` | **阅读器前台队列**（手动一批 / 自动 / 增量）的进度通知（固定 id 9997，共用上面的通道）。⚠️ 不进 registry、不要前台服务：那个队列活在阅读器 `lifecycleScope` 里、离开阅读器就停，没有后台保活需求。只在真的在翻时挂着（DRAINED/IDLE 立刻收）。守卫 `ReaderTranslationNotifyTest`（id 不撞 + 通道重要度 + **两条路径都 ensure** + 接线） |

**约定（改之前必读，漫画侧踩过的坑都在这）**
- 章节和下载进度复用已有 `translation_progress` 通道（显示名“任务进度”），不另设应用内锁屏入口。新通道默认无声无震，保留既有用户设置；缺少通知权限时才申请或提示系统设置。普通进度不附加常驻标志，服务通知由系统管理前台服务标志；通知及公开版本均提供进度，锁屏显示仍遵循系统应用通知设置。恢复权限后即使进度未变，也补发当前快照。
- `TranslationJobRegistry.notifyChanged` 必须串行聚合，防止较早读取的空快照晚于新任务写回，误停前台服务和 CPU 唤醒锁。
- `TranslationJobService` 同时镜像漫画／小说章节翻译与漫画章节超分。`ActiveChapterJob.operation` 区分任务类型，通知 ID 和 PendingIntent 的 data 必须包含该类型，超分取消不能误取消同章翻译；超分仅提供取消动作。
- 任务执行与原生收尾需要保持 CPU 运行。`hasInFlight` 让暂停／取消后尚未退出的请求继续计入活动与唤醒判据；注册表必须跟随在途 flow 更新。锁屏或退出阅读器仅解绑 UI，不停止章节任务；后台不能创建浮层或等待新的超长确认弹窗。Android 15 的前台服务超时回调取消任务并释放通知、唤醒锁与服务，不能任其触发系统 ANR。系统省电和网络限制仍可能影响长时间后台工作。
- **预取深度 = 「1 项在准备 + N 项在翻译」**：`preparedChannel` 容量必须是 **0（会合点）**。
  曾写 8 → 泵在毫秒内把**整章**从队列抽干 → 用户点暂停时队列已空、「等待」瞬间消失、暂停/取消
  拦不住已预取的项。容量 0 同时把内存（漫画每页一张全尺寸 bitmap）压在 N+1 张以内。
- **开翻前必须再确认该章仍是 RUNNING**：从预取到发出请求之间用户可能已暂停/取消 →
  暂停则把该项 **`addFirst` 退回队列**（重新成为「等待」，不计 done）、取消则丢弃（也不计 done）。
  少了这步就是"暂停/取消点了没反应"。
- **在途表按内部自增 `Task.id` 做 key，不按页号**：多章同页号/同批号会互相覆盖（任务卡死、结算错章）。
- **并发数变更延迟生效**：`ensureStarted` 在途不为空时不重建翻译工人（重建会丢掉工人手上那一项
  → 该页永不结算 → 任务永久停在「进行中」）。
- **暂停 / 取消语义**：暂停只停"取项"，队列留着（=面板「等待」）；取消丢"还没开始翻"的，**已翻好的保留**；
  **在途项「强制结束」（2026-09-28 用户口径，与手动/自动/增量打开面板/退出阅读器的强制退出同一套）**：
  `cancel()` 标记 `Task.cancelled` + `cancel()` 它**自己的 `Deferred`**（`taskJobs`，按 Task.id）——
  单项协程 ⇒ 只掐这一章、OCR/翻译工人继续服务别的章；产物一律 `discard`（宿主侧的完成回调把行退回未翻译，
  **不写译文**）；并**立刻派发收尾事件**（不等在途 unwind），`Runtime.finishedDispatched` 闩保证只派发一次。
  ⚠️ **阻塞中的 native OCR / 已发出的 HTTP 请求无法从中途打断** —— 我们只是不再等它、也不采用它的结果。
  等待态是**纯内存**的（`waitingPages` + `queuedPages`），不写库。
- **单项跑在自己的协程里**（`runTask` 用 `scope.async` + `await`，**不能**用 `launch`：单项异常会走
  未捕获处理器 = 崩进程）：取消分两种来源，必须分清 —— 这一项被单独取消（工人还活着 → `Aborted`，
  继续干别的）vs 整条流水线被取消（`shutdown`/scope 取消 → 原样抛出，循环退出）。
- **同书章节串行排队**：仅当前章为 `RUNNING`，后续章为 `QUEUED`。队列取空仍需等该章在途项全部结算，不能提前准备或翻译下一章；暂停/取消也先等在途项退出再交接，继续不能抢占正在执行的章。章内并发设置不变。每章一个 job，`onJobFinished` 走**监听器列表**
  （`addJobFinishedListener/remove`），不要用单个 `var`（会被多个宿主互相覆盖）。
- **提交顺序 = 阅读顺序**（用户口径：「即便是翻译整章，也要按照文章顺序提交请求」）：队列是 FIFO，
  并发只决定"同时在飞几个"，**不改变提交顺序**。调用方传进来的列表必须已按页/段序排好。
- **取消/收尾必须把在途项结算掉**（`onPageSettled`）：OCR 阶段被取消、`preparedChannel.send` 被取消、
  `shutdown()` 掐流水线，这三条路径都要么回报一次收尾、要么显式清在途表 ——
  漏一条那一项就永远留在 `inFlight` 里 → 任务的 done 到不了 total → **章卡片上的「暂停/取消」永远挂着**
  （用户 2026-09-27 报的正是这个症状）。`maybeFinish` 另有一层**安全网**：队列空、无在途却仍有未结算页时
  按"提前收尾"处理（记 W 级日志），宁可少报成功数也不能让任务悬着。
- **`discard` 回调**（构造参数，可选）：被退回/丢弃/关流水线时把 `product` 里的资源还回去
  （漫画每项一张全尺寸页图）。**在途项的清理只此一处**，别让宿主自己猜。
- **`inFlightPages()`**：正在 OCR/翻译中的项（页号/批号）。宿主用它做两件事 ——
  ① 面板高亮"正在提交/等待返回"的片段；② 清"残留的翻译中状态"时**排除**这些项（否则会把别人
  正在翻的那一页打回未翻译）。
- **`inFlightTasks`（flow）/ `ocrPages()` / `translatingPages()` / `queuedPages()`（2026-09-28）**：
  在途项**分三段** —— `QUEUED`（已进流水线但还没轮到识别：在 OCR 通道排队 / 泵等着交班，
  界面显示「等待」）/ `OCR`（真正在识别工人手里，**恒 ≤1**）/ `TRANSLATE`（识别一结束就切，
  界面「翻译中」，≤ 并发数）。`ChapterTaskStage` 挂在 `Task` 上，由泵（QUEUED）、OCR 工人（OCR）、
  OCR 结束（TRANSLATE）改写，`publish()` 里一起发。用户口径：「进行中的状态只包含识别中与翻译中
  两个，提示系统和历史记录要分清楚」+「只要 OCR 结束立刻就可以交给 api 显示翻译中」。
  ⚠️ **泵取页不能标「识别中」**：泵会预取，标早了屏幕上会同时出现 3 个「识别中」，
  与"OCR 串行"直接矛盾（用户 2026-09-28 追问的正是这个）。预取中的项必须算「等待」。
- ⚠️⚠️ **取消判据「谁的标志」不能共用**：`IncrementalBatchPipeline.translateWithCache` 第一句就是
  `if (host.isCancelled()) throw TranslationCancelledException()`，所以宿主（`ReaderBatchHost`）
  的 `isCancelled` 必须**由调用方注入** —— 手动/自动/增量传 `{ cancelFlag.get() }`（用户按下的停止），
  **章节批量传 `{ false }`**（章节任务靠 `ChapterJobRunner` 的协程取消来停）。
  曾经章节路径共用 `cancelFlag`，而 `startChapterJob()` 会先 `cancelEverything()` 把它置 true
  → **整章每一页都在管线第一句被判"已取消"、catch 还静默** → 进度照涨、一页都翻不出来、
  没有任何日志（2026-09-28 用户事故）。守卫：`ChapterTranslationCancelGuardTest`（源码级）。
  同理那个 catch 分支**必须记 W 日志**（静默是这次排查最大的障碍）。
- ⚠️ **`publish()` 必须在 `synchronized(lock)` 里调**（它遍历 runtimes/queue/inFlight，而别的线程正在锁里改它们）：
  泵里那次曾经在锁外 → CME/IOOBE 抛在**应用级 scope 的根协程**（无异常处理器）= 崩进程。
  同理**两条通道的 `send` 都要 catch 非取消异常**（通道被 shutdown/收尾关掉时抛 IllegalStateException）。
- ⚠️ **关闭一次性通道必须同时置 `channelsClosed = true`**（`shutdown()` 与 `finishIfIdle()` 两处都要）：
  `ensureStarted` 只认这个标志决定"要不要换新通道"，漏了它下次 `submit()` 会往**已关闭**的通道 send。
- **`inFlightPages()` / `runningOwnedPages()` 语义不同**：前者含暂停章的在途项（宿主清残留状态时排除用），
  后者包含 **RUNNING/QUEUED** 章的队列和全部在途项（宿主做"别重复翻同一页"的去重时用），不包含暂停章的待翻队列。
- **通道容量只有一个来源**（`newOcrChannel()` / `newPreparedChannel()`）：通道是一次性的，
  收尾关闭后下次提交要重建；重建处曾手写 `Channel(8)` 与声明的 0 不一致 → **第一次任务正常、
  第二次起预取整章**（「等待」页数不对、暂停拦不住）。重建必须调同一个工厂函数。
  `finishIfIdle()` 里还要 `workerJobs.forEach { it.cancel() }`：光丢引用，旧工人仍挂在**旧通道**上。
- **宿主职责**（漫画 `ReaderTranslationHub` / 小说 `NovelTranslationHub`）：应用级 scope、按书缓存、
  实现 `ChapterJobSource` 并 `register` 进 registry；**无 UI 且无任务时回收**（同时取消收集协程）。
  前台服务由宿主在任务开始时 `TranslationJobService.start(context)` 拉起。
- ⚠️ **前台服务的启动竞态**（`TranslationJobService.observeJobs`）：`start()` 与宿主的
  `notifyChanged()`（跑在 IO 线程）是并发的，服务可能先看到**空快照**就 `stopSelf()`
  → 整段任务都没有通知栏进度（2026-09-28 日志实证：任务开始 4 秒后"服务已停止"）。
  两道防线：`observeJobs()` 开头先同步 `TranslationJobRegistry.notifyChanged()`；
  且**没活动任务时先等 `REGISTRY_SYNC_GRACE_MS` 并复查**，不能没见过活动任务就自杀。
- **并发度设置是两套、不共用**：`utils/TranslationConcurrency`（漫画 2-5 默认 3；文本 1-10 默认 5）；
  **本地引擎（NLLB / LlamaCpp）一律强制 1**（LlamaCpp 是进程级共享实例，本地推理本来就不能并发）。
  ⚠️ **漫画侧的生效范围是「整章任务 + 增量模式」**（用户口径 2026-09-28）：整章走本 runner，
  增量走 `ReaderTranslationController.runWindow`（OCR 逐页串行 + `Semaphore(N)` 限并发翻译请求）；
  手动/自动同时只有 1 页，无所谓。
- **单批超长预警**（小说）：`NovelBatchWarning`（档位 2048/4096/8192/16384/32768，默认 **2048**）+
  `utils/TokenEstimator`；判据收敛在 `NovelChapterTranslator.translateBatch` 一处，
  后台任务没有 UI 可弹窗时**放行不拦**。
- **回归守卫**：`ChapterJobRunnerTest`（OCR 串行 / 翻译并发 / OCR 与请求重叠 / 等待项 /
  多章等待前章全部请求结束 / 暂停交接与继续不抢占 / 取消等待章及在途收尾 / 取消丢等待留已完成 / 收尾后可再提交 / **每页都要结算** /
  **阶段查询** / **通道重建后预取深度不失控**）、小说侧
  `NovelTranslationConcurrencyTest`、`NovelBatchWarningTest`。

### 截图与识别故障诊断

无障碍服务通过 `LogCollector` 记录连接、断开、截图请求、尺寸、失败码和异常，导出日志可区分截图故障与 OCR 故障。Android 11+ 的截图能力声明位于 `res/xml-v30/accessibility_service_config.xml`，排查时同时核对基础与版本限定资源。

游戏与漫画截图服务遇到真实分配失败转换的 `OcrMemoryException` 时停止自动翻译、恢复处理状态并提示详细错误已记录到日志；该错误不触发整套 OCR 回退，不引导导入阅读器用户缩小框选。PPv5/v6 的输出复用与分配异常处理见[漫画模块指南](../manga/CLAUDE.md)。

### 权限请求

ScreenCapturePermissionActivity — 透明 Activity，弹出系统授权弹窗。
MediaProjectionIntentHolder — 存储授权 Intent。

### 响应时间差异

- 游戏模式：无差异（300ms 轮询）
- 漫画模式：MediaProjection 翻页后等轮询周期，AccessibilityService 翻页后 ~500ms 触发

### Shooter `convert()` 失败保护

`Shooter.kt` 的 `OnImageAvailableListener` 在 `convert(image)` 返回 null 时**必须设置 `imageAvailable = true`**，否则后续所有 `shot()` 调用永久超时，返回同一张缓存图 → 状态机永远 `simToTranslated=1.0` → 自动翻译卡死。此 bug 已在 listener 中添加保护。

## AI 上下文 token 预算

> 原来是「保留最近 N 轮」（`game_context_count`，5-20 轮）。轮数与 token 完全不成比例：
> 一页 34 气泡的漫画批量**单轮**就几千 token，两句短对话只有几十 —— 档位对不上真实开销。现已整体替换。

**设置项**：`ctx_token_budget`（ListPreference，`res/xml/personalization.xml`，档位 **4K/8K/16K/32K/64K/128K** = 4096…131072，**默认 32768**，存 String；数组 `ctx_token_budget_entries`/`_values` 在 `values/` 与 `values-zh/` 各一份，文案「越大越慢、越费 token」双语）。
**旧键 `game_context_count` 已废弃**：preference 条目、监听、读取、数组、字符串全部删除，**不要在任何新代码里读它**（读取会拿到旧值或被默认值兜底，静默不生效）。

**裁剪只有一个实现**：`utils/ContextBudget.kt`（纯逻辑，单测 `app/src/test/java/com/moe/starflow/utils/ContextBudgetTest.kt`）
- `parseBudget(raw)` / `budgetOf(prefs)`：解析档位（非法值回默认档，越界向 4K~128K 收敛）
- `trim(history, budget)`：**从最新往前**累加 `TokenEstimator.estimatePair src+tgt`，装不下的最旧轮**丢掉**（连续最新窗口，不跳轮）；预算是硬上限——最新一轮就超预算时返回空表；另有 `MAX_TURNS=200` 条数兜底
- `trimInPlace(history, budget)`：服务侧 `LinkedList` 用（返回保留轮数）
- `applyTo(translator, history, enabled, prefs)`：**唯一的上下文写入入口**（内部 `translator as? ContextAwareTranslation`）

**调用点**（原先两处各写一份 `while (size > max) removeFirst()`，已删）
- `FloatingBallService.translateByText`：`ContextBudget.applyTo(...)` 推给引擎；翻译成功后 `addLast` + `trimInPlace(contextHistory, contextTokenBudget)`
- `TranslateUtils.translateBubblesBatch`：同样 `applyTo` + `trimInPlace`（漫画只在 `forceContext=true` 的批次间用）
- 设置实时生效：`FloatingBallService.prefChangeListener` 里 `key == ContextBudget.KEY_TOKEN_BUDGET → 重读`；`TranslateUtils` 每次批量翻译现读 `budgetOf(prefs)`。**`MangaFloatingService` 不需要登记**（它没有上下文状态，预算由 TranslateUtils 现读）

**引擎侧**：新增接口 `translate/ContextAwareTranslation.kt`（`updateContext(history, enabled, budgetTokens)`）
- **OpenAI 兼容**（`OpenAITranslation`）：按传进来的设置预算 `trim` 后存，`buildRequestBody` 照旧插 user/assistant 对；不加历史时系统提示词也不加「根据上下文剧情」前缀
- **本地 LlamaCpp**（`LlamaCppTranslation`）：**刻意忽略设置预算**，用模型自己的 ctx：`ContextBudget.localHistoryBudget(contextSize, maxTokens, 原文)` = `ctx − maxTokens`（maxTokens 不可用则 `ctx/4`）再减去本轮原文与标记开销。历史经 `localContextBlock` 拼成 `[Context/前文]\n原文\n译文…\n[Current/当前]\n` 作为 **user 段原文之前的前缀**（native 只有 system/user 两个字符串，没有多轮接口）。因为历史落在模板 `{source_text}` 位置，**前缀 KV 缓存仍只覆盖固定指令**，缓存不会被历史破坏
- **NLLB / 用户自建 API**：不实现该接口（没有提示词通道），`applyTo` 直接跳过；`NLLBTranslation` 类注释已写明

**重置时机（`clearContext()`，两个服务同名同义）**：**新会话开始**（`onCreate` 里翻译器建好后）与**服务停止**（`onDestroy`）各清一次 —— 清内存历史 + 引擎侧那份。
⚠️ **不在「退出漫画阅读器」时清**：阅读器退出后仍可能有章节后台批量翻译在跑，此刻清会把在途批次正在用的上下文抽走；阅读器自己的历史是 `ReaderTranslationController` 的实例字段、随 Activity 消失，不依赖 Service 侧清理。
⚠️ **引擎侧必须显式清**：`LlamaCppTranslation` 是**进程级共享实例**（`LlamaCppSharedHolder`），服务重建后还是同一个对象，不清就会把上个会话的历史接着当上下文用。

## 请求取消与本地模型互斥

`TranslationTextAPI.startTranslation` 返回单次请求句柄；共享本地模型的调用方必须取消自己的句柄。`TranslationAwaiter` 统一处理成功、异常、取消与超时，并丢弃迟到回调。LlamaCpp/NLLB 工作线程持有原生互斥直到实际返回，协程停止等待不能提前放行下一次原生推理。

截图请求按代次过滤阶段、流式和终端回调。本地批次锁使用幂等的请求租约，旧回调不能释放新请求的租约；正常结束、取消和异常均解除 screenshot busy 登记。游戏/视频 OCR 同样登记全局 OCR 锁，停止信号通过 `OcrExecution` 进入原生推理。

## 进程级模型生命周期与统一回收（`model/ModelLifecycleManager`）

- **NLLB 进程级共享与原生释放**：`NLLBSharedHolder` 复用进程级 `NLLBTranslation`（`keepAlive=true`），切引擎或删除模型时异步完整关闭 4 个 ONNX Session 与 C++ `SentencePieceProcessor`（`DestroyNative`）。
- **LlamaCpp 线程池休眠**：`llamacpp_bridge.cpp` 以 `poll=0, paused=true` 创建线程池，经 RAII `ThreadpoolActiveGuard` 仅在解码作用域内 resume、离开后立即 pause；本地推理与预热线程使用 `Thread.NORM_PRIORITY`。
- **统一进程级回收**：`StarFlowApplication` 注册全部 9 个本地模型槽位（`ModelSlotRegistry`）、`ActivityLifecycleCallbacks`、`onTrimMemory` 与 `TranslationJobRegistry.hasActiveJobs` 监听；双悬浮窗服务通过 `registerHost` / `unregisterHost` 登记宿主。
  - 前台空闲 TTL：视觉/OCR/擦除/超分 3 分钟，本地翻译（LlamaCpp / NLLB）5 分钟；全部槽位卸载后自动取消 one-shot 定时器，空闲 0 唤醒。
  - 无悬浮球且无后台整章任务时，退后台 30 秒宽限回收（30 秒内回前台自动取消）；系统内存压力（`TRIM_MEMORY_RUNNING_LOW` 及以上）立即在 `"Model-Reclaim"` 后台线程非阻塞回收空闲槽位，正忙槽位跳过并延迟重试。
- **日志异步落盘**：`LogCollector` 通过单线程低优先级守护队列异步格式化并写盘，避免主线程与高频循环同步双文件 I/O；`E` 级日志及未捕获异常处理调用 `LogCollector.flush()` 保障崩溃日志落盘。
