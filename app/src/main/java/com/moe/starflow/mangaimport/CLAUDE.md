# 漫画书架与阅读器模块

> 范围:`mangaimport/`的当前实现约束.跨模块规则见根`AGENTS.md`,`CLAUDE.md`;源码与测试为准.

## 增强擦除会话与私有几何

`ReaderEraseSession`由进程级`ReaderTranslationController`持有,只存不可变几何(≤64页LRU),有界`PersistedEraseSnapshot`(20MB字节预算LRU),载荷绑定与源像素摘要,不持Bitmap/View.文件读写,Deflate解压,`EraseSnapshotPlanner.compute`,条带化(64行批读+`IntBuffer`大端序)SHA-256摘要均在锁外;`restoreForRender`在一次像素哈希内同时校验`.bin`与`.erase`.完整OCR与最终译文按同一epoch调`commitTranslation`:流水线完成时一次算气泡掩膜(纯算法或BubblePop)与快速/精细填充像素,几何写`<page>.bin`,补丁写同目录`<page>.erase`(Deflate+SHA-256);半成品不授权擦除.新OCR,OCR/擦除阶段失败,取消使旧权限与`.erase`一并失效(OCR完成后翻译/API失败走`preserveGeometry=true`保留几何与快照);恢复校验页号,完整区域载荷,源像素SHA256,证据正文SHA256,禁止推测匹配或自动重OCR.写入原子化并检查取消;损坏文件移除并安全回退,持久化失败不丢译文.翻页(`applyPageVisual`单活取消+相邻 ±1预热;进度`ImportedMangaStore.patch`300ms防抖后台落盘,`onStop`/`onDestroy`flush),重开,Webtoon预热,导出都按行流式恢复`PersistedEraseSnapshot`,查看渲染不再跑边界检测/模型/BFS;改擦除开关/模型/填充方式不改已译页显示,只有"重新翻译"才重算替换.

Activity重建经`ReaderTranslationHub`保留控制器;退出或超时只清几何/摘要内存,保留仍获准继续的章节epoch,新控制器/进程可读私有几何.shutdown用`revokeAll`拒绝迟到提交;单页前台取消独立失效.新OCR,取消,清除单页/章节同时删证据;删除作品先等任务退出再清私有目录.原图按需解码,渲染借用至任务退出后释放.分页,SR,导出保留源几何;Webtoon有持久证据时校验完整原页再映射到采样底图.快速/精细下缺几何或事务拒绝仍显示译文,局部覆盖遵守设置背景色/透明度.渲染设置只作废译图与重合成,不触发OCR;档位/策略进渲染指纹.

## 书架与阅读器

### 当前页开发者调试

- 当前OCR引擎调试开关开启后,单页翻译按钮由`ReaderMangaDebugController`接管.
- 支持PP-OCRv5/v6,ML Kit,RT-DETR;调试只分析当前页.
- 自动/增量,长按模式菜单,双击自动,翻译本章/仅OCR本章一律提示"请先关闭调试模式"并拒绝,不静默转成当前页调试.
- 调试只读:不写翻译记录,历史,缓存.
- 明细是当前帧快照,可复制;参数写既有设置,显式"重新分析"才重跑OCR,勾选/预览切换不重跑.
- 复用`MangaPageDebugRunner`原引擎与PP合并入口.
- `Manga_Bubble_Boundary_Debug`走`runDetForDebug`+`detOnlyOcrResult`(score=1.0f防DET框被REC阈值过滤),跳过逐行REC,附各阶段耗时.
- 分析恒为源像素1:1,不引入阅读器倍率.
- 边界成功只显示5个可多选标记的边界图层,擦除预览是独立按钮/视图;失败(模型未下载/推理失败/整页无掩膜)或其他引擎才显示同帧OCR调试图.
- 工具子窗口由同一控制器持有,主窗口关闭,换页或切后台一起撤下;边界面板已有关闭入口时不重复加底部关闭行.
- Activity创建并取消调试任务;原图由调试会话持有,OCR锁登记实际后台执行Job.
- 关闭,换页,切后台使代次失效.
- 像素/原生任务实际退出后按序释放源图与锁;显示图先解View引用再回收.

**书架(`ImportMangaFragment`)**:

- 存储由`library/LibrarySession`固定启动根目录;File与自定义SAF共用`manga_import/`,`.starflow/books/<UUID>/`(见 [书库存储](../library/CLAUDE.md)).
- 一次性迁移`StorageDirStore.migrate()`:旧`filesDir`漫画搬到外部专属目录并重写清单路径(后台,幂等);封面缓存留应用私有目录.Manifest已移除READ/WRITE/MANAGE_EXTERNAL_STORAGE(漫画导入走SAF).
- 手动导入建独立UUID副本到选定书库;封面用`.starflow/books/<UUID>/cover/`新修订,提交后清旧修订;SAF待写文件存内部持久目录,确认提交后释放读取副本.
- `ImportedMangaStore`用按位置隔离的App内部数据库;SharedPreferences仅作旧资料迁移输入.
- 漫画/小说共用`FileAccessDiagnostics.ensureDirectory()`,保留系统原因与父目录写权限诊断.普通导入/扫描失败显示红色可复制详情与存储位置入口;App不自动改权限或重建来源目录.扫描按单本隔离失败并分组展示;保存/恢复页面不弹重建确认,重建仅在存储窗口高级操作发起.
- 长按多选:已读/未读(改`lastReadPage`)/删除(含`filesDir`副本+封面)/重命名/换封面(photo picker复制进covers)/编辑简介;顶部全选+返回退出.
- 简介/重命名确认后再`refresh()`(弹窗打开时就刷新会导致改了不显示).
- `lost`文件丢失标记:刷新时按`localRoot`实时推导(瞬态,`toJson`不持久化,加载回恒false);徽章+封面`alpha 0.35`;书架/阅读器入口拦截(`reader_file_lost`);`ReaderPageSource`zip缺失/损坏不崩溃(空列表回退).

**阅读器(`MangaReaderActivity`)**:

- 存储统一`ReaderPageSource`(zip=`ZipFile`/目录=枚举;页+全图+缩略图`LruCache`),`ReaderAdapters`两态:单页`ViewPager2`(横/竖/竖排)与Webtoon竖`RecyclerView`.横屏双页已移除(`DoublePageAdapter`,`item_reader_double_page.xml`已删),横竖同为单页.
- Webtoon按目标宽精确缩放:`loadWebtoon` → `PdfRasterPolicy.webtoonSize`(宽=min(原宽,目标宽),只缩不放;超12×目标宽或12M像素才续缩),~64MB `LruCache`防OOM.禁止退回2的幂`inSampleSize`(会解小再拉大).缓存key=页号+宽度;zip复用单例`ZipFile`.守卫`PdfRasterPolicyTest`,`WebtoonDecodeQualityTest`.
- `WebtoonZoomView`整列缩放:双指/双击把列宽放大1–3×(子视图宽=视口×zoom,高恒一屏),纵向滚动仍归RecyclerView;未放大不参与手势.捏合逐帧真换列宽,禁止`scaleX/scaleY`预览.每帧`onZoomPreview` → `WebtoonAdapter.repinItemHeights(新列宽)`(只改可见页layoutParams,不重绑/解码)+ `scrollToPositionWithOffset(手指下方页)`;松手`onZoomCommitted`按最终宽重绑可见页+预热译图+同步当前页.缩放中心横竖均为手指:横向`scrollX=焦点比例×新内容宽−手指x`(在子视图宽度变化回调算);纵向按手指下方页的页内比例,书首/书尾钳制(书首允许负offset).倍率除以当前布局倍率(同帧多个`onScale`被合并).视口宽度监听挂`webtoonZoom`不挂`webtoonList`;点击分区把x换算回视口(`x-webtoonZoom.scrollX`).守卫`WebtoonZoomViewTest`.
- 阅读模式prefs `manga_reader` / `reader_mode`:0 LTR,1 RTL(页码不变,页面/滑动/点击分区反转),2竖排,3 Webtoon.竖排=竖向整页`ViewPager2`(`ORIENTATION_VERTICAL`),上半上一页/下半下一页.
- 翻页动画`reader_animation`:0 `NoneTransformer`(全程钉住当前页,无过渡换页),1默认null(ViewPager2滑动),2 `CoverTransformer`,3 `SimulationTransformer`+`ReaderCurl.kt`的`CurlPageView`(页脚卷曲,镜像纸背);`configChanges`旋转不重建.
- 单击分区(`handleTap`/`webtoonTapToPage`共用`consumeChromeOrMenuTap`):中格(`w/3≤x<2w/3`且`h/3≤y<2h/3`)显隐UI;右上(y<22% 且x>72%)菜单;其余左右(竖排上下)半屏翻页.仅`GestureDetector.onSingleTapConfirmed`判定;滑动触发`ACTION_CANCEL`,双击走`onDoubleTap`,不误触.
- 显隐UI(`chromeHidden`+`applyChromeVisibility`):顶部/底部/翻译浮层组`CHROME_FADE_MS=160`逐控件alpha动画,跟随系统动画缩放;状态会话内保持,不持久化,无自动恢复.动画结束才GONE;`withEndAction`加`v.alpha==0f`兜底.`fadeOutChrome`开始即`setChromeInteractive(v,false)`(递归`isEnabled`,不能用`isClickable`,恢复置true会让不可点层吞事件).显示前调`refreshTranslationChrome()`定位,只淡入`VISIBLE`组并继续尊重`chromeHidden`.
- 背景`reader_background`:0默认,1浅,2深,3白,4黑,5自动(0/5跟随系统);切换时面板/进度条/页指示即时联动.
- 颜色矫正`ReaderColorFilter`(ColorMatrix):反色/灰度/书本+亮度/对比度;面板顶部"原图vs处理后"实时预览;持久化两滑块三开关`reader_color_*`.反色`RGB'=255-RGB`且保alpha,偏移量0–255;分页/Webtoon/预览共用,`ReaderColorFilterTest`.三开关行内上下padding 2dp;护眼与亮度间1dp `#11000000`分割线+左右16dp缩进.
- 进度条`ReaderProgressBar`:左右箭头+细线;拖拽或长按细线出3列当前章缩略图预览跳页(页面长按不弹).Webtoon仅当前章(`ReaderProgressScope.pageRange`),章尾停止不自动切章,须按钮/目录切换;上下半屏约80% 视口平滑步进(`WebtoonViewportPolicy.tapScrollDeltaPx`,20% 重叠防跳漏);页号经`globalPage`/`localPosition`互转.
- 页面分隔线(仅连续滚动):`reader_page_divider`/`reader_page_divider_color`(`manga_reader`),默认关,`#80808080`;页图下方`ReaderPageDivider.THICKNESS_DP=2dp`真实行高通栏线(非overlay,避免裁掉2dp画面),关闭时GONE不占行高;本章末页不画(`visibleAt`);切换发带`PAYLOAD`的整列range change(`mCachedViews`复用不触发`onBindViewHolder`,刚滑出的2个holder会留旧态);3参onBind命中payload只刷线,不取图/解码.颜色走`utils/ReaderColorPicker`(HSV+透明度+hex+恢复默认);分页/竖排下开关与颜色行一起置灰(`ReaderMenuSheet.applyModeDependence`).守卫`ReaderPageDividerTest`.
- 三种打包下载(更多→下载;`MediaStore.Downloads`;临时zip在`cacheDir`;三态共用一个`exportJob`,导出中再点提示"正在导出中"):

| 入口 | 内容 | 包内命名 |
|---|---|---|
| 原文 | 全部页 | 未启用超分直接复制原包;目录保留路径 |
| 译文 | 全书页:已译出译文,未译(OCR空/失败/没翻)原图回填 | 已译`<原目录>/<主干>.jpg`(JPEG 95);回填原样原名原扩展名 |
| 双语 | 全书页:已译页两项(原+译),未译只出原文 | 原文原名原扩展名,译文`<主干>_译文.jpg`,同层混放 |

- 译文导出前问一句(`reader_download_untranslated_*`,仅zip且确有未译页):一并导出=全书页;只导译文=只有已译页,收尾`reader_download_done_translated_only`.双语与PDF不问.一页未译仍提示`reader_download_nothing`.PDF出口是PDF(原文复制/译文全页回填/双语原图页+译图页),走`ReaderPdfExport`+`PdfJpegWriter`,不套zip命名.
- 命名沿用原包序号,绝不按已译页重编号;规则在`ExportNaming`(`ExportNamingTest`12例).条目必须保留原目录前缀(`ch1/005`),重名抛`ZipException: duplicate entry`整包失败.条目必须去重(`ExportNaming.uniqueEntryName`,撞名`_2`,"谁先写谁保名"):同目录`005.png`/`005.jpg`译文都映射`005.jpg`,双语再导入时`005_译文.jpg`还会撞.
- 下载共用`reader_export_prefer_sr`(默认关,记住选择):开启优先读持久超分产物,不受显示/模型开关影响;无产物保留原图.双语ZIP每页共用同一超分副本渲染原/译;超分条目`.jpg`,原图保原字节与扩展名;PDF原文开启时按页重建图片PDF.
- 未用超分时双语原文走`ReaderPageSource.openEntry`原样搬运,不能`loadFull`+重编码(二次有损).译文渲染用`renderForExport`,不写`renderLru`;`renderOverlay`开头`copy()`,源图`finally`立刻`recycle()`,逐页进行.
- 进度用`TranslationStatusOverlay.showImmediate`"正在导出 %1$d/%2$d…"(受`status_overlay_enabled`控制),结束`dismiss()`+toast.文件名后缀走strings(`reader_export_suffix_translated`/`reader_export_zip_suffix_*`),不硬编码中文.
- 先渲染译文再写任何条目(zip/PDF同约束).三计数不可互替:`written`=进包页数(双语一页两条目仍算一页,`written==0`→导出失败);`skipped`=该页未进包(源缺失/读图失败/重名异常);`untranslated`=页在但没译文(回填/双语只出原文/渲染时译文被删).守卫`ReaderZipExportAccountingTest`(6例),`ExportNamingTest`,`ReaderPdfExportAccountingTest`.
- 导出异常必须`LogCollector.e`落盘,`CancellationException`重抛(协程取消≠失败).临时zip `delete()`在`finally`.进度只在`lifecycle.currentState.isAtLeast(STARTED)`显示(导出跨onStop继续跑,后台`showImmediate`会把芯片贴到别的应用);`overlay.dismiss()`只在真显示过时调(单例清空全部堆叠消息).`writeToDownloads`的`contentResolver.insert`在try内,写失败`delete`空行;`DISPLAY_NAME`非空且不含控制字符(`safeTitle()`过滤`\p{Cntrl}`+兜底).原文导出用原key,不扁平化文件名.`pendingRealignPage`必须在`applyPager()`/`goToPage()`清空(Webtoon下`viewPager`GONE,布局回调不触发).
- Manifest`supportsRtl="true"`.

**阅读器内嵌翻译(`mangaimport/translate/`)**:

- PP-OCRv5/v6与截屏翻译共用"PP异常选区尺寸过滤":普通/分批/章节经`DetectionBridge`在裁剪及分批前过滤整页检测框,不在批次内重算阈值;已存OCR/译文需重新识别才生效(算法见[漫画模块](../manga/CLAUDE.md)).
- 图片直传(`TranslationExecutionMode.isImage`):`ocrPhase`走`imagePhase(page)`,`ImageTranslatorFactory`请求整页图,不取`OcrLock`,不调`TranslationEngineInit`;`translatePhase`先看`PreparedPage.image`,有`blocks`复用`TranslatedBubble`/`renderInto`,无坐标把整段文本落成功行并只在当前页`onImageText`;三态按钮在`imageTextOf(page)!=null`时打开文本弹窗.图片请求用`TranslationBusyRegistry`登记;文本页/小说正文显式`forImage=false`.
  - `imageTextOf`不按当前模式过滤(只看成功+无`bubbleRects`+有译文),否则切回文本模式成"已翻译,画面空白,按钮点不出内容"死页.
  - 无坐标成功行导出按未翻译回填.每页两条`ImageTranslate`日志(`ctx=reader page=N`,开始/结束`✓/✗/⏹`,失败带`stage`/`code`/`http`/耗时),不加第三行.
- 跳"个性化设置"返回必须`recreate()`:字号/颜色/字距行距/竖排方向/合并开关创建时入缓存并被译图固化.现场经`onSaveInstanceState`带当前页/翻译模式/"从设置返回"标记;恢复判据必须是`restoredTranslateMode >= 0`(-1=非设置返回),写成`!= MODE_MANUAL`会一进阅读器自动开翻(`ReaderMenuSheetTranslateTest`).
- `ReaderMenuSheet`新增控件两件事:①接`applyPanelTheme`,按`darkPanel`翻转,"标签"进`labelColor`,值进`subColor`,两组都登记;②字号与邻居一致(说明12sp,正文14sp),谨慎挂浅色drawable;文案双语.守卫`ReaderMenuSheetTranslateTest`(底色/文字亮度差,与OCR模型行同字号).
- 译文字号唯一来源`utils/MangaFontSize.kt`(`PRESET_SIZES`/自动开关):个性化"字体大小",悬浮窗菜单,阅读器翻译面板三入口都调它.开"原文擦除"`Manga_Erase_Enabled`时三处仍可调并提示"仅对未擦除气泡生效",调用点透传用户设置,`OverlayRenderer`对擦除成功组自动适配字号并按底色选黑白高对比,未擦除组用用户字号/颜色/背景.旧直写`Manga_Font_Size`/`Manga_Auto_Font_Size`已收敛;游戏`utils/CustomFontSize.kt`独立,不混用.服务侧`watchedKeys`含两键,实时生效.
- 三种模式(`ReaderTranslationController.translateMode`):0手动/1自动/2增量;每次进阅读器默认手动,不持久化.自动与增量共用串行队列,仅窗口不同(自动1页;增量`[当前页, 当前页+N)`,N=1–10).
- 队列:每轮`delay(debounceMs)`(默认500ms,200–2000可调)→重读当前页→重算窗口→取首个`IDLE`页→串行翻译;翻页不重启队列,在翻页不打断.只翻`IDLE`,跳过`SUCCESS`/`FAILED`(否则空白页OCR空每轮重挑无限重试).
- 队列/按钮读`OcrLock.isRunning`时同步检查已结束持有者;原生未退出的取消任务保持互斥并显示"正在结束";取锁登记执行`Job`与来源,日志输出实际页号与持有者.
- 只在当前看的那页渲染上屏(`page == currentPageProvider()`),后台队列页只写库(否则预翻100页塞100张全页图进100MB `renderLru`).增量禁用分批/流式(`incrementalEnabled = mode != MODE_AHEAD`).
- 按钮:运行中/前台任务单击只提示,300ms内双击取消并回退手动;手动空闲双击开自动,空闲首次单击延迟300ms再翻;失败/已成功页仍单击重试/重翻.长按弹手动/自动/增量菜单,初始手动,选中切换后关闭;切换先取消旧页面任务,`OcrLock`由旧任务收尾释放.提示按`queuePage >= 0`分两种;判据是有没有正在翻的页,不是模式.
- 面板开合:打开→`setPanelOpen(true)`强制退出在途翻译(取消协程,产物不入库,不等待)+回退手动+提示;关闭恢复队列;`onDestroy`同样停止并回退.队列耗尽发`ReaderTranslatePhase.QUEUE_DRAINED`,顶栏提示后消失,翻页经`onCurrentPageChanged`重启.
- 状态浮层带批次与页码:分批用管线文案"识别中(1/2)…""翻译中(2/2)…"+`· P%2$d`;`onBatchResult`置`batchIndex=2`(回调只给resId);队列页检测/翻译照常上报,仅成功/失败静音.管线:分批`manga/pipeline/IncrementalBatchPipeline`;非分批`TranslationEngineInit.ensureReady`→`DetectionBridge.runOCR`→`ocrToBubbleRegions`→`TranslateUtils.translateBubbles`.
- `ReaderTranslationController`:模式,每页记录,译图缓存(~100MB);key含页号,显示模式,底图签名,文字/区域载荷.渲染参数变化用`refreshIfRenderParamsChanged()`(`OverlayConfig`稳定指纹:字号/自动/颜色/方向/字距/行距/对齐/合并/结果字体)→`invalidateRenders()`清`renderLru`/`webtoonLru`并取消在途渲染,`onStart`与`refreshIfRulesChanged()`任一为true重渲染当前页(Webtoon prewarm);替换表仍由`refreshIfRulesChanged()`负责,指纹不重复含它.
- `RenderKey`同时绑定页码,模式/目标宽度,底图签名及原文/译文/区域载荷精确值;`RenderPayload`不含状态/时间戳,重翻在途或取消仍显示同载荷旧图,新载荷不命中旧原文.`visualBitmap`/Webtoon提交前再校验载荷,迟到结果释放;`renderInto`按传入气泡建新载荷身份,不覆盖已改变页.控制器拥有缓存,淘汰只移除引用;不改DB schema.`ReaderRenderPayloadTest`验证状态回退,分组更新,迟到结果.
- 半成品用独立PARTIAL key:首批/流式上屏时状态仍`TRANSLATING`,`cachedDisplayBitmap`先PARTIAL再上一版完整载荷;最终`renderInto`时`remove(partialKey)`.
- `TRANSLATING`永久卡死治理:①进阅读器`dao.resetTranslating()`;②取消时`withContext(NonCancellable)`退回`IDLE`(普通catch写库会被取消打断);③`runTranslate`开翻先`renderLru.remove(partialKey)`.`rows`用`update{}`原子更新,`fail()`upsert局部变量(读-改-写会丢更新,`getValue`并发替换抛`NoSuchElementException`).
- 进度条四色三层:绿2dp已译压在5dp粗带中间(白已读/灰未读,交界=阅读位置);紫3dp已超分画在粗带下方.两细线必须分居上下(翻译/超分独立维度).紫色数据源`srPages()`只算`STATE_SUCCESS`.守卫`SrRecordSystemWiringTest.theProgressBarMarksUpscaledPagesSeparatelyFromTranslatedOnes`.
- 失败页三态按钮位置显`ic_reader_warn`,点击浮层小气泡显示原因(不弹窗).
- Webtoon翻译:支持手动/自动/增量/仅OCR/图片全流程.焦点页与可见页由`WebtoonViewportPolicy.resolveViewport`按视口中心线(及最大可见高度)推导;`goToPage`后临时锚定`pinnedWebtoonPage`防短页回调漂移,拖动/点击释放.滚动或`isScaling`暂缓取页,`SCROLL_STATE_IDLE`后按`debounceMs`启动;自动优先焦点页并覆盖全部可见页,增量合并可见页与`[焦点, 焦点+N)`.仅可见页开分批/流式(独立单槽`webtoonPartial`,不挤占64MB `webtoonLru`,可复用缓存BubblePop掩膜首批擦除预览);落库后清半成品,`renderWebtoonInto`写`webtoonLru`,`onPageVisual(page)`单页重绑,低清放大在6M像素预算内超采样.横屏同样支持翻译.
- Webtoon浮层与单页三态同分页:已移除菜单"连续滑动"图标的历史"译/无译"角标;右下`translateGroup`统一(翻译/重翻,三态,图片无坐标纯文本弹窗,清除本页,失败感叹号,均操作焦点页);左下`srGroup`隐藏(按列表宽采样,不用2x超分底图).`webtoonKey`含`OverlayMode`与上屏宽度;`cycleVisual`切未缓存`ORIGINAL`/`TRANSLATED`触发`prewarmWebtoon`,切`PLAIN`不驱逐.
- 旋转后三处尺寸必须重算(都靠`viewPager`布局回调在新尺寸布局后触发):①`ZoomableImageView.onSizeChanged`复位`isInitialized`(`fitCenter`只在`!isInitialized`,否则旧矩阵偏位裁切);②`realignPagerAfterResize()`重吸附+`applyPageVisual(target)`(ViewPager2按像素保滚动位置,不能靠`setCurrentItem(页,false)`早退,需内部`RecyclerView.scrollToPosition`;`target`用`onConfigurationChanged`记的`pendingRealignPage`,不是被`onPageSelected`改过的`currentPage`);③`webtoonZoom`宽度监听重绑(行高按绑定宽度钉死).用`addOnLayoutChangeListener`不用`view.post`(配置回调在新布局前).
- Webtoon切显示态一次性全量重绑:`notifyItemRangeChanged(0, itemCount)`(逐页增量会闪;`notifyDataSetChanged`重置锚点弹走滚动位置).切换不`evictAll`译图缓存(`webtoonLru`只存译图,`clearWebtoonCache()`只在离开Webtoon时清).缓存key含上屏宽(`webtoonKey(page, sig, targetWidth)`),`bindWebtoonSource`与`webtoonCachedBitmap`同读`binding.webtoonList.width`.
- 行高按原图宽高比钉死:`item_webtoon_page.xml`的`wrap_content+adjustViewBounds`在`setImageDrawable(null)`会塌成0→列表连锁重排;绑定开头用`source.originalWidth/Height`写`targetW×oh/ow`到layoutParams(`ReaderPageSource.originalHeight()`).`webtoonList.itemAnimator = null`必须关(`DefaultItemAnimator`会给每次`notifyItemChanged`叠淡入淡出).
- `WebtoonAdapter`三件套:①重绑前cancel上次取图(`VH.loadJob`,否则慢解码覆盖译图);②同holder重绑同页不清图(`VH.boundPage`,只有复用别页才清图+转圈);③落地前`!isActive`+`adapterPosition == position`双校验.`refreshWebtoonRange`并入当前可见页范围(否则屏尾3页落出 ±`WEBTOON_PREWARM_RADIUS`=2外).
- 每页记录`ImportedPageTranslation`(`imported_page_translation`,key=`mangaId+pageIndex`):`state`0/1/2/3+`failCode`(OCR_EMPTY/TRANSLATE_EMPTY/PROCESS_EXCEPTION/OCR_MODEL_MISSING/TRANSLATION_API_NOT_CONFIGURED)+`failMessage`+`sourceText/translatedText`(`[N]`)+`bubbleRects`+`translatorName/sourceLang/targetLang`+`ocrModel`+`mangaKey`;只存数据不存图,显示`PageTranslationCodec.fromRow → renderOverlay`.库版本见`data/CLAUDE.md`.
- 翻译面板:模式分段器+启动延迟滑块(200–2000ms)+向后页数(1–10,仅增量)+汇总+筛选+每页徽章;详情行内展开不弹窗;点行跳页.滑块`progress`是绝对值(设`android:min`时写`value-MIN`会错位).即显示右下翻译浮层组(圆角矩形,成功变`ic_refresh`,三态并入同背景,有结果才出现),显示经`ReaderAdapters.Shared.pageImage`+`notifyItemChanged`按页槽位取图,绝不写`visibleImage`(会串页).活动记录按目录身份/类型/UUID读取,旧记录只归档;进入书架不清孤儿.
- 取消并行OCR必须先join再回收裁剪图(`IncrementalBatchPipeline.cancelAndJoinQuietly`:`cancel()`只置协程标志,`recognizeBatchWithCls`是同步native,中途不响应,回收即use-after-recycle).状态浮层是进程级单例+系统窗口,退出阅读器必须在`onDestroy` `dismiss()`.

### 导入流程与清理

- 扩展名与自然排序唯一来源`mangaimport/data/ArchivedMangaReader`(`IMAGE_EXTS`+`naturalComparator`),导入`MangaImporter`与阅读`ReaderPageSource`都调;改白名单/排序只改这一处,否则导入顺序≠阅读顺序.
- 导入跑进程级`ImportManager`(`mangaimport/data/`),不在Fragment lifecycleScope;旋转/切页不取消.`LibraryShelfBinding`观察`tasks`显示状态栏进度/取消,书架不插临时卡;Fragment观察`events`(`drainEvents()`).
- 失败按阶段分类:SAF拒绝访问/打开/读取,目标写入,目录枚举分别映射;弹窗附最深层异常类型/消息,不把`FileNotFoundException`/`SecurityException`混成"权限不足或文件被移动".
- SAF `DISPLAY_NAME`/`SIZE`是可选列,不等于内容流权限;`SafDocumentMetadata`先合并查询,provider不支持合并投影则分别查缺失列;记录authority/URI/缺列/null cursor/异常.树URI查根名先构造document URI;文件名可回退URI,大小未知显示不确定进度;只有`openInputStream`/`read`失败才阻止复制.
- 来源扫描限当前`manga_import/`;进入/恢复/切回页签/切书库/下拉都重扫,也可手动.先枚举再逐本提交;失效来源留占位,按相对路径复用身份,已收录不重解码封面/页序.
- `File.listFiles()==null`记录`canRead()`,UID,目录UID/GID与权限模式;`getExternalFilesDir()`无需权限;MTP/ADB建的子目录归`shell`且无遍历权限时不能误报成SAF失败.
- 手动扫描排除含`META-INF/container.xml`的EPUB(即使改名ZIP);`ImportedMangaStore.mergeScanned()`在存储锁内合并,只加id与规范路径都未收录的,保留并发导入与最新书架编辑.
- 文件/目录导入与小说共用两个执行槽位(复制/封面/提交);排队可取消,不建来源副本;`ImportedMangaStore`修改同一同步锁.
- ZIP/RAR/7z/图片/自选封面共用`library/ImportCoverDecoder`先读尺寸再采样;目录首图按封面尺寸,PDF首图采样渲染;原图/缩略图成功与异常都释放.
- `ImportManager`scope挂`CoroutineExceptionHandler`(未捕获异常会崩应用);SAF查询异常由`SafDocumentMetadata`记录降级.
- 运行时身份=目录身份+类型+UUID;`addedAt`只记导入时间.删记录用`(mangaId, mangaKey)`,书库删除意图阻止迟到写入,全部删完才移除条目.取消/失败清理本次UUID来源,未提交索引,私有索引归档,暂存封面;扫描失败只清新产物,已发布UUID保留;已入库写回失败保留重试.
- SAF扫描可取消(`collectImageDocs`suspend+每层`ensureActive()`;`SafDocumentTreeReader`每层一次子项查询,万级几十秒);不改回逐child `DocumentFile.name/isDirectory`(IPC多且吞provider错误).
- 目录枚举显式栈深度优先,每document ID访问一次,循环/重复报错不递归;仅UUID名称查导入意图,定向查询不加载全库元数据.
- 导入结果弹窗扛旋转:MainActivity无`configChanges`,事件已`drainEvents()`取走→队列进`onSaveInstanceState`,`onDestroyView`把展示中的放回队首.
- `ImportManager.cancel()`返回false(刚跑完)提示"已经导入完成了",不报"已取消".
- 入口仅两个:导入文件(zip/cbz多选),导入文件夹(整夹=一部);文件夹模式不认夹内压缩包,子目录递归,按"先目录名,再夹内页名"自然排序.

### 章节与压缩包格式

- 复合目录与嵌套归档:`MangaSourceIndex`保存跨图片目录/PDF/ZIP/RAR/7z章节与稳定页键,导入与阅读共用,不转容器.主包内含多个子压缩包(ZIP/CBZ/RAR/CBR/7z/PDF)时保持外层不拆,`NestedArchiveSupport`(`"!/"`分隔)识别为独立章节,阅读器按需缓存最近2个内部容器临时文件,`ReaderPageSource.close()`清理;`BookMetadataReader.chapterMetadata`同路径按需读子包XML/JSON.外层目录名默认书名,用户标题`titleOrigin=user`.索引为不可变UUID产物;在途读取租约结束前不能关闭被淘汰容器.
- 独立压缩包切分唯一来源`mangaimport/data/MangaChapter.kt`的`MangaChapterSplitter`,同时决定章区间与权威页序(按章分组+章内自然排序),导入`MangaImporter`与阅读`ReaderPageSource`都调;两边各算会错位.禁止`sortNaturally(完整路径)`(散图与子目录交错,第0章裂成两段).
- 切分规则:①剥所有页共有最外层目录(剥到无公共外层);②按第一层子目录分章(`ch1/part1`,`part2`各一章);③最外层散图单独成章排最前,章号0,仅与子目录章并存时叫"第0章",整本一层时为"第1章";④章标题=文件夹名,有标题只显示标题(`mangaChapterLabel`,与小说`chapterDisplayTitle`同约定),无标题才"第N章".
- 目录书必须走对称剥壳:`MangaSourceIndex.applyDirectoryChapterKeys`在`build`用`directoryWrapperPrefix`重推章键,不是`path.substringBefore('/')`;否则`书名/书名/ch1/…`整本并一章,胶囊/进度条/目录只剩一章且显示整本页数.根散图+包装目录含多子章/容器也剥(封面留第0章);唯一章或单容器包装目录不剥;单章书保留目录名.章标题仅当章单位是单容器文件时去扩展名(`Vol.1/part1.cbz`不截断).章键是标签(剥过壳),真实路径从`MangaPageRef.path`推导;删章(`MangaChapterManager.deleteChapterFilesOnDisk`),章元数据(`BookMetadataReader.chapterSource`,混排时返回共有目录),整书元数据都不能把章键当路径.守卫`DirectoryChapterScopeTest`,`MangaChapterSplitterTest`,`MangaReaderPillResizeTest.pillShowsCurrentChapterPageCountNotWholeBook`.
- 封面=阅读顺序第一页(有第0章取第0章首张,否则第1章首张).ZIP/RAR/7z保留原包,统一`ReaderPageSource`按需读;RAR/7z `LibraryArchiveReader`按作品共享串行原生游标,只缓存实际请求的最多4页;构造/首读尺寸在IO;关闭与原生读取串行,不永久整本解压.
- 独立文件清单的`chapters`只供书架显示:导入算好持久化(`ImportedMangaStore`JSON,空串=旧条目);旧迁移重置进度并归档处理行;进入书架不再打开来源回填.禁止"读全表→改→整表save"(与并发导入收尾互相覆盖);阅读器按实际文件推导页序,不回写外部编辑,不修复清单.
- 旧书迁移重置进度,设当前页序版本,归档失效旧OCR/译文/超分记录;目录新增章用`MangaSourceIndex`+`MangaDirectoryUpdates`事务重排并重置进度,被移走来源保留稳定键与记录;PDF分页改变拒绝复用旧页号,不自动识别改名/不同内容.资料修改用`ImportedMangaStore.patch`或字段接口从最新记录改单字段,异步任务不提交旧快照.
- 阅读器:顶部胶囊="章标题 · 章内第几页/本章共几页"(`reader_page_indicator_chapter`),点击开`ReaderChapterDialog`(每章"已译x/y");底部左右箭头=切章(到头toast;单章同理).胶囊`maxWidth`由`ReaderPillLayout.maxPillWidthPx`(两侧各40dp钮+10dp外边距+14dp间隙+内边距),章名`TextUtils.ellipsize`只截章名,页码完整;监听根布局实际宽度,首次布局/旋转/分屏重算;分页与Webtoon当前页未变也刷新胶囊.小说共用宽度预算(`NovelReaderActivity.applyPillWidthBudget()`→`titleBudgetPx`)但截断方式不同,需分别维护;改常量核对两份布局与`ReaderPillLayoutTest`.
- 换章必有app内提示(`notifyChapterIfChanged`):箭头/目录/面板跳章/翻页跨章(含Webtoon)都`notifyUser`"已切换到 第N章 · 共x页"(`AppNotice`,胶囊下方,非系统Toast).判据是章下标变化:落点章不提示(首帧只记账),同章不重复;高频切换按`CHAPTER_NOTICE_MIN_MS`=1s节流,不能排队(浮层3槽位).
- 进度条本体=当前章口径:拖拽/点击寻页,绿条,紫条只表达本章,坐标系`ReaderProgressScope`换算(章内↔全书),与胶囊/小说一致.三处同源:`setPage`喂章内页号,`onSeek`加回`startPage`,两条色带整本页集合先过`localPages()`.Webtoon滚动只走`refreshOverlay()`(无`applyPageVisual`),跨章页数相同时`setPage`不重算区间→色带停在上章,需显式重刷.长按预览网格也是本章(`openPagePreview`传`pageRange()`整本区间,格子章内序号,点击回全书页号);别写`0 until source.size`.守卫`ReaderPagePreviewDialogTest`.
- 提示条:胶囊`layout_marginTop=38dp`(两阅读器一致);提示顶边=`getLocationOnScreen(胶囊)[1]+胶囊.height+2dp`,经`TranslationStatusOverlay.setTopScreenY`推给浮层,`onStop`传null恢复.不能用`pill.bottom`(浮层窗口被WMS按系统栏内缩,差≈42dp).浮层是`TYPE_APPLICATION_OVERLAY`会吞触摸,压住胶囊就点不动.改一处必须改另一处(`activity_manga_reader.xml`/`activity_novel_reader.xml`),守卫`ReaderTopPillInsetTest`(两处一致,旧`setTopOffsetPx`已消失)."当前章"不存独立状态,恒等于`chapterIndexOf(当前页)`;胶囊/面板选中/批量翻译同源.
- 翻译面板(`ReaderMenuSheet`):已改版,翻译本章/清除本章在章节卡片上,左右切章与"已译x/y…"汇总行已删.记录列表两段式(`ReaderPageStateAdapter`+`item_translate_chapter_row.xml`),每章卡片(点行跳章/点箭头展开),展开只列有记录页+排队页.筛选全部/完成/进行中/失败,过滤交`pageAdapter.setFilter`(先筛会筛掉无记录章表头).行内详情后的删除删该页整行翻译数据(原文+译文+气泡+状态),按钮在共用`item_translate_page_state.xml`默认gone,仅`ReaderPageStateAdapter`置VISIBLE.整章翻译默认只翻未成功页(未译+失败重试),确认可"全部重翻"覆盖成功页(正按钮默认不覆盖).清除本章删章内所有翻译行+三个渲染缓存(`renderLru`三态/`PARTIAL`/`webtoonLru`)+内存行,带确认,不做整本清理.

### PDF 导入

- 分页真值=`PdfRenderer.pageCount`(page tree,与文本层无关,扫描PDF同样);章节=整本1章(framework不暴露outline,`MangaChapter(number=1,title="")`),`MangaChapterMigrator`对PDF跳过(`localRoot`是文件).识别按魔数(`ArchiveTypes`):`%PDF-`可在前1KB(`SNIFF_BYTES=1024`),只比第0字节会误判BOM/注释文件.
- 存储保留原PDF,页图仅内存按需生成(`PdfPageRenderer`);译文从不落图(只存气泡+文本,`renderOverlay`实时渲).导入只做`pageCount`探页,渲第1页封面,算章节表,不写页图(`PdfImportWiringTest`断言importPdf无`FileOutputStream`/`compress(`).
- 像素空间唯一来源`PdfRasterPolicy`(300 DPI+上限):`loadFull`/`loadWebtoon`/`loadThumb`/`originalWidth/Height`/导出页尺寸全调它,两处不一致=气泡错位.`RASTER_DPI=300`钉死(A5≈1750×2479,B5≈2150×3033),改它废老译文,`PdfRasterPolicyTest`锁定.上限长边`MAX_LONG_SIDE=4096`,总像素`MAX_PIXELS=12M`,下限`MIN_LONG_SIDE=600`;Webtoon/缩略图在目标尺寸直接光栅化(`render`的`transform=null`).上屏尺寸唯一判据`PdfRasterPolicy.webtoonSize`(目标宽精确缩放+12×目标宽+12M像素),图片与PDF路径都调.
- 权威位图缓存预算`CANONICAL_CACHE_BUDGET_BYTES=64MB ≥ MAX_PIXELS×4B=48MB`:小于单页上限会让`LruCache.put`立刻自挤,恒不命中(A4 2480×3508≈34.8MB,曾写32MB);守卫`PdfRasterPolicyTest.theCacheBudgetCanHoldTheLargestPage`.
- `ReaderPageSource`PDF分支7方法全接:页key `PdfPageKeys.of(i)`=`page_0001.jpg`,页序=page tree,`MangaChapterSplitter`得单章+顺序页;`of(-5)`不产`page_0000`,`all(n)`得恰好1章/章号1/页序不变(10005页覆盖补零变宽),`PdfPageKeysTest`.`private val pdf`必须声明在`rawKeys`之前(`rawKeys`初始化读`pdf.pageCount`,晚声明PDF一开就NPE).尺寸查询用独立`pdfGeometry`渲染器(`ReaderAdapters`在onBind主线程查`originalWidth/Height`;渲染持锁80–275ms/页,共用会掉帧;不预取全页尺寸,不返回0否则Webtoon行高退回`WRAP_CONTENT`);代价2个FD.
- `loadFull`契约是调用方拥有的新位图,缓存命中返回`cached.copy(...)`;额度64MB,峰值≈3页(与`renderLru`100MB叠加).不在`entryRemoved`里`recycle`(另一线程可能正`copy()`→`IllegalStateException`偶发白屏).`pageBytes`对PDF恒0(面板显`-`).
- FD生命周期:`PdfRenderer`持`ParcelFileDescriptor`,一个源2个;`close()`由阅读器`onDestroy`与控制器`shutdownAll()`(`ownSource`,判据`ownSourceCreated`,直接close会lazy初始化白解析整本)调用.关闭是终态,拒绝重开(`closed`+`PdfPageRenderer`),合法重建=新建数据源(否则每退出漏FD).终态:碰文件的`loadFull`/`loadThumb`/`loadWebtoon`/`openEntry`/`pageBytes`一律拒绝;已缓存几何`originalWidth/Height`仍作答(纯map,不碰FD),别修成0(否则Webtoon行高塌).`openEntry`只能现渲+JPEG编码(PDF无原始条目字节流),正式出口是PDF导出.
- PDF导出(`PdfJpegWriter`):原文=未开超分原样复制/开启按页重建图片PDF;译文=全页(未译回填原图,避免页码错位);双语=已译页原图+译图成对,未译只出原图(页数N+已译页数).三出口直写`MediaStore`(`streamToDownloads`),不落`cacheDir`(100MB–1GB双份盘);只有写完trailer(`completed`)才算成功,截断PDF无xref打不开.`translated`是开始快照,`renderForExport`现读载荷,中途删译文记`untranslated`(非skipped)并落日志.不用`android.graphics.pdf.PdfDocument`(FlateDecode无损,300页数GB);JPEG直嵌`/DCTDecode`.
- xref每条恰好20字节(偏移>10GB变21字节须`check`报错),条目数=trailer `/Size`,偏移落在`N 0 obj`,`startxref`指向`xref`,流`/Length`等于真实字节(内容流与图像流都要),`PdfJpegWriterTest`按PDF解析0/1/N页.`skipped`(没进包)与`untranslated`(页在没译文)分开,`ExportOutcome.Done`三字段,提示`reader_download_done_skipped`/`..._untranslated`;`!wroteThisPage→skipped++`,`rendered==null→untranslated++`;`written`必须真累加(`written<=0→Failed`,漏加会每次判失败并删MediaStore记录,靠`ReaderPdfExportAccountingTest`行为断言,不能只grep字符串).
- 导出页图由调用方lambda注入(`readOriginal`/`renderTranslated`/`encodeJpeg`),不直接吃`ReaderPageSource`+控制器;`ReaderPdfExportAccountingTest`(9例)行为断言.
- 直写流收尾重抛`CancellationException`(具体catch在`catch(Exception)`前),重抛前删MediaStore记录.导出进度芯片`dismiss`在`notifyUser(结果)`之前(`showImmediate`替换/`show`追加,反了成两条),取消靠`onDestroy`兜底.页点尺寸按`RASTER_DPI`反推,超分只提像素不改纸张;进度按原书页(双语一页可写两张).
- 打不开:`PDF_ENCRYPTED`/`PDF_INVALID`;`PdfRenderer`无密码接口,加密与损坏都抛`IOException/SecurityException`无错误码,只能嗅探异常文本(password/encrypt→加密,其余→损坏,判不出按损坏且文案写两种).本地副本打开失败→`UNREADABLE`;SAF源访问/打开/读取用独立原因.文件选择器mime显式带`application/pdf`.

### 阅读器超分职责与所有权

`ReaderTranslationController`保留阅读器/通知宿主的公开入口及`SrAction`,`SrClickResult`,`SrChapterJob`,超分工作委托内部`ReaderSuperResolution`.

- `ReaderSuperResolution`持超分记录,产物索引,显示底图缓存,自动超分任务和`SrChapterQueue`;原生仍走`SrProcessor`,不引入第二套调度或存储.
- 控制器持翻译记录,分页/Webtoon译图缓存和UI回调;底图变更经宿主作废译图并按当前UI重绑刷新.超分底图签名含实际产物修订,迟到渲染仍核对签名与渲染代次.
- 控制器持自持`ReaderPageSource`;超分组件借用不关闭;UI解绑后加载入口切回自持来源,清Activity回调,章节队列继续运行.
- 本次解码的超分输入执行退出后回收;借用OCR的输入由翻译流水线等超分结束后回收;预览/导出返回独立副本由调用方回收;显示底图淘汰只移除引用.
- 关阅读器取消页面自动超分并解绑UI;完整关闭先取消并等待章节队列/在途工作退出,再释放来源,不能以发取消信号代替实际结束.

验证:`ReaderSuperResolutionTest`(后台执行,取消收尾,输入所有权,缓存通知),`SrChapterQueueTest`,`SrActionStateTest`;JVM后端替身不代表原生推理已验证.

### 章节批量翻译

> "翻译本章"要像模型下载一样后台跑,通知栏看进度,可暂停/取消;按钮在章节卡片上;漫画OCR串行,翻译请求并发.

| 组件 | 位置 | 职责 |
|---|---|---|
| `ChapterJobRunner<T>` | `translate/batch/`(跨模块共用) | 纯协程调度:OCR串行+翻译并发N+按章暂停/取消/等待,不依赖Android,可JVM单测 |
| `TranslationJobs.kt` | `translate/batch/` | `ChapterJobState`/`ChapterJob`(`label`,`startPage`)/`ActiveChapterJob`/`ChapterJobSource`/`TranslationJobRegistry`(通知与前台服务唯一数据源) |
| `TranslationJobService` | `translate/batch/` | 前台服务(`dataSync`):单章一条,多章最多两条通知;当前章可暂停/继续/取消,点击返回阅读器;状态只在registry,空则`stopSelf` |
| `ReaderTranslationHub` | `mangaimport/translate/` | 漫画应用级宿主:按`manga.translationKey`(位置+类型+UUID)缓存控制器(应用级scope),实现`ChapterJobSource`,UI解绑且章节翻译/超分/收尾均结束时`releaseIfIdle` |
| `ReaderTranslationController` | 同上 | 两阶段单页翻译+章任务API(`startChapterJob/pause/resume/cancel`)+`chapterJobs`/`waitingPages`flow |

- 两阶段:`ocrPhase(page)`检测+识别,持`OcrLock`(全局串行),产`PreparedPage(bitmap,bubbles,det,ocr,langs)`;`translatePhase(page,prep)`查文本缓存→调API(并发,不持`OcrLock`)→当前页才渲染→写库→回收bitmap.手动/自动在OCR完成后释放锁,队列仍等当前页;分批在两批OCR都结束后释放;第1页请求与第2页OCR可并行.
- 章节任务页内分批`Incremental_Render`关闭(`incrementalEnabled=false`),手动/自动/增量三条前台路径不变.
- 章节取消判据必须与手动/队列`cancelFlag`解耦(`ReaderBatchHost(isCancelled=…)`):`startChapterJob()`先`cancelEverything()`(置true),章节路径若读它会把每页判成已取消,静默导致整章翻不出,进度照涨.手动/队列传`{cancelFlag.get()}`,章节传`{false}`(靠`ChapterJobRunner`协程取消),且`startChapterJob`里`cancelFlag.set(false)`,`translatePhase`进出各记日志.守卫`ChapterTranslationCancelGuardTest`.
- 进行中只有两态:识别中(`OCR`)/翻译中(`TRANSLATE`);`ChapterTaskStage`+`inFlightTasks`→`ocrPages()/translatingPages()/panelWaitingPages()`→行徽章(识别中蓝,翻译中琥珀,等待灰)+浮层文案.`QUEUED`=已进流水线未轮到识别→等待;`OCR`恒 ≤1;`TRANSLATE`识别一结束就切,≤N+至多1页待交班.面板"等待"=`panelWaitingPages()`(队列+`QUEUED`在途),`childRowsOf`从在途减掉,避免误标.
- 并发`utils/TranslationConcurrency.mangaConcurrency()`(`manga_concurrent_requests`,2–5,默认3,面板滑块):本地引擎强制1;文本侧独立设置(`NOVEL_DEFAULT=3`,1–10).生效范围=整章任务+增量模式:整章`ChapterJobRunner`;增量`runWindow`(OCR逐页串行+翻译并发N),先占槽位再OCR(`Semaphore(N)`)把深度压在"1页识别+N页翻译";增量不走单页`runTranslate`(自动模式保留分批+流式).手动/自动并发无意义.
- 暂停:只停取下一页,队列保留(面板"等待"),在途页跑完.取消:丢未开始页,保留已翻好译文,强制结束在途页(`ChapterJobRunner.cancel`标记并`cancel()`各自`Deferred`,只掐本章,产物丢弃,`translatePhase`取消分支退回未翻译,立刻`dispatchFinished`+`Runtime.finishedDispatched`至多一次).阻塞native OCR/已发HTTP无法中途打断,只是不再等,不采用结果.守卫`ChapterJobRunnerTest.cancel_forceAbortsInFlight_immediatelyAndFinishesOnce`.
- 打断提示统一两句(`reader_translate_force_stopped`/`..._to_manual`):打开面板/退出阅读器/双击取消=强制退出+真回退手动→接",回退到手动模式";取消整章任务→只报"翻译进程已强制退出".
- 等待标签纯内存(`waitingPages`+`queuedPages`)不写库;进程消失即回未翻译.同书多章按提交顺序排队,仅一章`RUNNING`,当前章在途全部结算后才启动下一章;暂停保留队列,待结束后跳过;继续不抢占当前章.章内OCR串行,翻译并发不变.
- 每章一个任务(`chapterJobs: StateFlow<List<ChapterJob>>`);`onJobFinished`走监听器列表(`addJobFinishedListener/remove`),单个`var`会被hub与阅读器互相覆盖.
- 预取深度必须"1页OCR+N页翻译",`preparedChannel`容量=0(会合点):曾写8,泵毫秒抽干整章,暂停时队列已空.容量0也把内存压在N+1张全尺寸bitmap.通道容量唯一来源`newOcrChannel()`/`newPreparedChannel()`:通道一次性,收尾关闭后重建必须调同一工厂(曾手写`Channel(8)`,第二次起预取整章).
- 翻译工人开翻前再确认本章仍`RUNNING`:暂停则`addFirst`退回队列(重新成等待,不计done),取消直接丢(不计done).
- 在途表按`Task.id`(内部自增唯一号)做key,不能按页号(小说每章从0/1编号,漫画多章同页号会覆盖→结算错章/卡死).
- 并发数变更延迟生效:`ensureStarted`有在途项时不重建工人(重建丢项→永久进行中),等本轮排空.
- 控制器由`ReaderTranslationHub.controllerFor(applicationContext, manga)`提供(应用级scope);阅读器`onCreate`取,`onDestroy`只`onReaderClosed()`(停前台队列+回退手动+`unbindUi()`),不销毁控制器→章节任务继续.`unbindUi()`必须把`loadFull`换回自持`ownSource`(`ReaderPageSource(manga)`)并清回调,否则后台调已销毁Activity的加载器(泄漏+往桌面贴芯片).`uiAttached=false`时不渲染上屏(`renderInto`仅`uiAttached && page==currentPage`),`onPartialRender`直接return.重进是同一控制器,任务/记录/缓存都在.
- 面板:字号滑块(`sb_font_size`=`MangaFontSize.PRESET_SIZES`下标)+自动胶囊紧跟标题(守卫`ReaderPanelLayoutTest`);改字号必须`controller.invalidateRenders()`;并发仅整章+增量,不含本地引擎.
- 章卡片`CardBackdrop`:浅色白底+1dp描边,深色深灰+亮描边;圆角10dp、间距4dp、自补`RippleDrawable`;展开行`applyNested`方角+左3dp竖线+缩进14dp,不做成独立圆角块.
- 回归守卫:`ChapterJobRunnerTest`(OCR串行/翻译并发/重叠/等待页/按章暂停/取消丢等待留已完成/可再次提交/每页结算/阶段查询/取消=强制结束且只收尾一次/通道重建不失控),`ChapterTranslationCancelGuardTest`,`ReaderIncrementalConcurrencyGuardTest`(增量走并发信号量),`ReaderPanelLayoutTest`,`ReaderMenuSheetTranslateTest`,`MangaChapterSplitterTest`.

### 阅读器提示

所有提示从`MangaReaderActivity.notifyUser(text, style)`发出,样式四选一(`AppNotice.Style`,`utils/AppNotice.kt`):`PROGRESS`=`showImmediate`(替换顶部芯片,Hint)、`INFO`=`show`(堆叠/到点消失)、`ERROR`=`showError`(红底/可复制/常驻到下一条)、`BRIEF_ERROR`(说完关页面,限时消失且扛`onDestroy`的`dismiss()`).

- 进行中走`AppNotice.showRunning`/`clearRunning`(不替换任何东西):`val id=showRunning(...)`与结束(含失败/取消)`clearRunning(this,id)`必须成对;超分侧`onSrProgress`(`withSrRunningNotice`,`NonCancellable`收尾)+宿主`srRunningChipByPage`(按页记账)承接.超分结果只收自己那类芯片(`clearAllSrRunningChips()`),不许`overlay.dismiss()`清空全部堆叠.
- 兜底:`status_overlay_enabled`关闭或无"显示在其他应用上层"权限→系统Toast;`notifyUser`是阅读器里唯一允许`UiUtils.showToast`的地方.翻译进行中常驻芯片(`onTranslatePhase`的DETECTING/TRANSLATING)直接`showImmediate`,故意不做Toast兜底;结果类仍走`notifyUser`.
- 位置/时长读`Status_Position`/`Status_Duration`.暂停提示`showForceStoppedNotice(toManual)`委托`notifyUser`;退出提示在`onStop`判`isFinishing`发(`onDestroy`只兜底,`pausedToManualNotified`防重复).
- 守卫`ReaderNoticeOutletTest`(Toast只在`notifyUser`兜底、`show`/`showError`只从`notifyUser`、`showImmediate`只在`notifyUser`/`onTranslatePhase`、既有提示逐条经`notifyUser`)、`SrReaderWiringTest.everySrNoticeClearsOnlyItsOwnRunningChip`、`TranslationStatusOverlayTest`.

### 超分记录与章节任务

- 记录列表挂在超分面板(调色面板`sr_panel_group`,紧挨超分开关/模型行):`sr_filter_row`筛选chips+`rv_sr_records`章卡片列表,两段式+行内详情,复用`item_translate_chapter_row.xml`/`item_translate_page_state.xml`与`CardBackdrop`.不得做成翻译面板里的来源页签(`tab_records_translate`/`tab_records_sr`/`recordsSource`/`refreshRecordsTabs`已整体删除).
- 记录列表定高=半屏(`ReaderMenuSheet.onCreateView`的`sheetRecordsHeightPx`设给`rv_sr_records`/`rv_translate_pages`,XML 200dp仅初始);`wrap_content`会量完全部条目卡死;面板用`NestedScrollView`接续滚动;`android:maxHeight`是死属性.
- 筛选键独立`srFilterKey`(超分选失败不影响翻译列表).宿主推送唯一出口`pushToAdapter()`必须同时喂两个适配器,`ChapterPanelState`新增`srRecords`/`srJobs`必须加进`refreshChapterState`字段清单(漏一处UI停打开那一刻).
- 超分记录真值与写入在`ReaderTranslationController`(表`imported_page_sr`,DB v19),详见`sr/CLAUDE.md`.底部两组各自贴边不共用容器:`sr_group`左下(`bottom|start`+`marginStart`),`translate_group`右下(`bottom|end`+`marginEnd`);组内按钮逐位对称(三态/切换在前,主按钮居中,删除最右).守卫`SrReaderWiringTest.srGroupMirrorsTheTranslateGroupIncludingTheDeleteButtonPosition`.
- `MangaReaderActivity.prefs`是`getSharedPreferences("manga_reader")`(模式/动画/背景),与默认prefs是两个文件;超分/Anime4K键在默认prefs,传错会"永远读不到模型"(手动超分走控制器默认prefs,正常).给SR/Anime4K传prefs前先确认是哪一份.
- "超分本章":`startSrChapterJob(chapterIndex, pages, request)`提交`SrChapterQueue`,同书按提交顺序排队,`ReaderSuperResolution`章内逐页`runSr`并回收原图.排队只存页号与冻结的`SrRequest`,不解码/加载模型;轮到后先模型预检,失败跳过本章.
- `srChapterJobs`(StateFlow)含当前及等待章,宿主经`ChapterPanelState.srJobs`推送;`srChapterJob`保留当前章用于忙碌/停止.等待章显示"等待",主按钮取消该章;正在停止时禁用主按钮直到原生退出.`cancelSrChapterJob(chapterIndex)`只取消指定章,无参取消当前章并清空等待;取消后等实际协程与原生收尾完成才交接,已完成产物保留.
- 超分全局串行,不用翻译的两阶段`ChapterJobRunner`;与翻译/页面模式互斥不变.`ReaderTranslationHub`汇总两类任务,UI解绑且都结束才回收.超分用`ChapterJobOperation.UPSCALE`,与翻译的通知ID/PendingIntent/取消动作隔离;通知点击回该章起始页,超分只提供取消.
- 锁屏/切后台/退出阅读器都保留章节超分队列;`onReaderClosed`只取消页面模式和自动超分,不调`SrProcessor.cancelManga`误伤章节;`unbindUi`切回自持来源,后台进度走系统通知,不建应用浮层.删除书籍`shutdownAndJoin`等队列退出再移除来源.CPU保活见[共享任务指南](../translate/CLAUDE.md).
- 章节翻译/超分提交及继续只补系统通知授权,不加锁屏类别或应用内入口;单章一条进度,多章只显总进度与当前章,操作与点击目标随交接更新;锁屏沿用系统设置,从系统设置返回刷新快照.
- 超分模型预检失败记录原因并发独立失败通知,不能只靠阅读器提示;失败通知不随进度服务退出清除,点击仍回对应章.

互斥(都抢`OcrLock`,同开会互相拖死):判据收敛为`ReaderTranslationController.busySource()`:`CHAPTER_SR`(超分本章)＞`CHAPTER_TRANSLATE`(翻译本章)＞`PAGE_MODE`(自动/增量/手动在途)＞`NONE`.顺序即优先级(超分本章不会自动停页面模式),提示报最重的.

| 入口 | 被挡于 | 行为 |
|---|---|---|
| `btn_sr_page`(超分/重新超分) | 任一种 | 单击`busyHint()`,双击`cancelBusy()` |
| `btnTranslate`(单页翻译) | 同上 | 同上(`PAGE_MODE`走`CancelledToManual`老语义) |
| "翻译本章"主按钮 | 超分本章 | 一次性拒绝+`reader_translate_blocked_by_sr` |
| "超分本章"主按钮 | 翻译本章或页面模式 | 一次性拒绝+`reader_sr_blocked_by_translate` |

- `cancelBusy`只关挡路的那一个,绝不顺手全清.被挡时`btn_sr_page`保持可点(置灰就没有第一次提示);守卫`ReaderBusyExclusionGuardTest`用下标锁"`isEnabled=false`在busy分支之后".互斥判据不许引用`SrSettings`/`sr_reader_auto`(不管自动超分开没开都不能点)."超分本章"把页面模式算被挡(自动/增量持续抢锁).守卫`SrRecordSystemWiringTest`(记录落库/迁移/同模型判据/互斥两道+提示/面板复用/离阅读器停任务/逐页回收)+`ReaderBusyExclusionGuardTest`(优先级/只关一个/入口接线/与自动超分开关无关).

### 翻译时自动超分

- `sr_reader_auto`(`SrSettings.isAutoEnabledForReader`)只决定页面模式下翻译时是否顺带超分.
- "翻译本章"不自动超分:`translatePhase`被章节批量与增量共用,靠`allowAutoSr`区分,只有增量传true(`translatePhase(page, prep, label="增量", allowAutoSr=true)`),章节默认false;无条件调`maybeStartAutoSr`会让开关开着时整章被偷偷超分.要超分再开一轮"超分本章"(互斥已串起).
- "超分本章"和单页超分按钮不受此开关影响(`srActionOf`只看`sr_reader_enabled`).守卫`ReaderBusyExclusionGuardTest.onlyTranslateAheadAutoUpscales`+`ReaderIncrementalConcurrencyGuardTest`(后者源码匹配只取到`label = "增量"`,别写全参数).

### 弹窗与面板主题

- 阅读器深浅跟"阅读背景"(`reader_background`→`MangaReaderActivity.isDarkBackground()`/`NovelPanelStyle.isDarkBackground`),不是系统主题;裸`AlertDialog.Builder(this)`在系统浅色+阅读背景深色下是白底.
- 漫画/小说统一`utils/ReaderDialogs.kt`(`object ReaderDialogs`,唯一入口):`context(ctx,dark)`强制uiMode造深浅上下文,`style(dialog,dark)`,`show(...)`建弹窗,`tintCustomView(root,dark)`重着色.不是"换底色+递归刷字色"(面板底色来自主题,字色来自阅读背景,不同源会白底白字),必须强制uiMode(守卫`ReaderThemeGuardTest`).小说`NovelDialogs.kt`(`applyNovelDialogTheme`)已删除合并到此.调用方覆盖各阅读器、面板与弹窗;`ReaderPagePreviewDialog`与其`PreviewAdapter`都要传`dark`(格子深色变体`bg_preview_cell_dark`/`bg_preview_current_dark`).
- 面板控件必须登记`applyPanelTheme`(`ReaderMenuSheet`的label/sub清单+`NovelPanelSheet`同类):漏登记深色下看不见;带drawable底的尤其要查(如`cell_orig_preview`/`cell_proc_preview`).
- 一个控件只能出现在两个配色清单之一(`panelLabelIds`/`panelSubIds`):两段`setTextColor`后写赢,重复登记会静默变淡色("翻译模型最大同时请求数"标题被弄淡过).两清单是`intArrayOf`字段+`// PANEL_THEME_*_IDS_BEGIN/END`标记,`PanelThemeGuardTest`只读标记间内容机械校验(重叠/漏登记都红);别改回内联`listOf(...)`.

### 压缩包元数据

- 书架卡片代表整部作品.单章允许读唯一章内部资料;多章只采用归属明确的作品资料,没有整部介绍留空,不提升第一章资料.
- `BookMetadataReader`按`MangaSourceIndex`的页区间,真实路径和条目定位当前章;旧目录无索引时只允许直接子项的明确名称匹配,不按标题顺序猜压缩包.
- 数据页顶部整部资料,下方多章作品的当前章资料;单章不重复显示章节卡.实际当前页优先于落库进度,之后观察该作品Room行;同章复用读取结果,跨章取消旧任务,恢复前台重读.记录分页仍属整部,按章分组.
- 漫画`description`存简介正文,作者/系列/页数/标签分开展示;`summaryText`去除来源摘要HTML;书名保持来源命名或用户重命名.
- 长按编辑整部简介:`descriptionOverride=null`用原始简介,空串=主动清空;`effectiveDescription`是书架与数据页统一显示值;成功读取的源摘要先更新内部缓存.无法核实的旧内容保留,已识别旧人工内容作覆盖保护.
- `ImportedMangaStore.editDescription`在同一Room事务保存编辑及文件待写意图;提交后统一提示"简介已保存";后台正常排队不弹待写/重试,实际文件失败由卡片显示.`MangaDescriptions`为目录写`starflow.json`,独立文件写`<完整文件名>.starflow.json`;不重写压缩包或第三方元数据.新收录恢复配套文件,已有记录不被旧文件覆盖;显式编辑后才建副本.
- 文件副本先写有界临时文件并校验;File后端替换目标,SAF不要求提供器支持重命名;临时结果与持久待写意图支撑中断重试.文件失败保留数据库编辑,可从作品数据或书库存储重试;不阻塞编辑框,不触发书库重建.SAF中断替换用持久标记恢复,下一修订继续写.
- 元数据版本9只把核实一致的旧拼接正文转纯简介.多章污染简介与标签分别同章资料精确核对,保护人工覆盖,不因缺书根JSON就清空;读取失败只记日志不重建书库.源路径,索引与元数据文件大小/修改时间构成核对指纹,未变不重复解包;扫描发现源摘要变化更新缓存,人工覆盖始终保留.
- 标签存`ImportedManga.tags`,书架折叠前6个,单个12字截断,数据页完整展示.复制标签是长按:`BookMetadataChips`胶囊长按复制,短按转发容器动作(书架行=进数据页,数据页无动作则静默);守卫`BookMetadataChipsTest`.
- 认公开格式不认厂商(`ComicMetadataParser`):

| 格式 | 形状 | 谁写 |
|---|---|---|
| ComicInfo.xml | XML根`<ComicInfo>` | ComicRack事实标准(ComicTagger/Kavita/Komga/Mylar) |
| CoMet | XML根`<comet>` | 较早通用标准,字段少但跨工具 |
| ComicBookInfo | JSON根键`ComicBookInfo/1.0` | ComicRack JSON导出,常写在zip注释 |
| 通用JSON | 任意对象 | 各家下载器键名,按通用别名+booru角色标签读 |

- 按内容嗅探不看文件名(叫`meta.json`的可以是CoMet,叫`ComicInfo.xml`的可以是ComicBookInfo);白名单`isMetadataEntry`只决定要不要读.优先级ComicInfo>CoMet>ComicBookInfo>通用JSON,逐字段合并(高优先级为空才由低补),同格式内浅层目录优先.优先级不能只按目录深度(多格式常在根,只比深度=谁靠前谁说了算,作者/系列会换来源).
- 字段映射:`Writer`/artist角色→作者(无Writer退画师/上色/嵌字);`Translator`/group角色/`credits[role=Translator]`→社团·译者;`Series`/parody角色→系列;`Tags`/`type=tag`→标签;`Year/Month/Day`,`publicationYear/Month`→日期(按位数拼`YYYY`/`YYYY-MM`/`YYYY-MM-DD`).`language`常是`japanese`/`English`名字不是ISO码,不能塞`languageIso`.
- 来源字段已从模型删除(`ComicMetadata`无`web`,简介无"来源"行):曾用`id`拼第三方URL,字面量进dex被安装器按域名黑名单报"含色情内容".禁止再引入来源推导,链接不进简介.旧简介仅在与实际元数据生成内容完整一致时转换,不能凭"来源／标签"前缀删手写内容,也不引入域名关键字.
- 坏数据绝不能让导入失败:解析异常/截断返回null,只影响少填简介.被截断XML(`<ComicInfo><Title>oops`)在KXmlParser下不一定抛,会留全null对象,所以结果必须过`isMeaningful()`(一个字段都没解析=没元数据),否则填出空简介.
- 资料读取收敛`BookMetadataReader`,导入按可选资料边界容错:zip/cbz直接从`ZipFile`读归属明确条目及ComicBookInfo注释(不解压);rar/cbr/7z经串行`LibraryArchiveReader`按需读,关闭后释放临时页,不永久展开;图片目录手动导入复制有限大小元数据,SAF扫描直接读原提供器并与页数/体积统计复用一次枚举;独立文件(含PDF)扫描读同名`作品.meta.json`/`作品.ComicInfo.xml`(单文件SAF授权不含兄弟文件),只含一本的独立子目录也读普通`meta.json`/`ComicInfo.xml`;文件选择器导入可复用已有书库目录授权复制相邻元数据,不额外授权或改写来源.
- `Summary`/`description`/`summary`优先正文;普通JSON的作者/系列/标签同样支持;下载器标题/系列/章名/页数/日期分别保留为元数据,来源链接不展示,标题不覆盖书架命名.都按basename匹配(忽略大小写与目录);条目超`MAX_METADATA_BYTES`=256KB直接跳过(不能整读进内存).
- 验证:`BookMetadataReaderTest`,`MangaDescriptionsTest`,`SafLibraryStorageTest`;解析器`ComicMetadataTest`+`ComicMetadataRealFileTest`(`COMIC_METADATA_REAL_FILE=<路径>`opt-in,默认skip).

### 译文与底图分层

- 分层存储是既有约定(见[数据与缓存](../data/CLAUDE.md)):底图与区域载荷分离;新记录`bubbleRects`含完整原文/译文/几何,是区域映射事实来源,`sourceText/translatedText`编号仅供展示.`imagePath`已停止写入(仅旧行回退),改设置/替换规则只需重渲染.
- `TranslationTextRules`(`manga/config/`)两件事:①`normalizeEllipsis`硬保证无开关,删"两侧都是点"的换行(模型把编号译文写多行,`NUMBERED_TRANSLATION_REGEX`的`[\s\S]*?`跨行捕获);调用点`parseNumberedTranslations`/`…Partial`+`TranslateUtils.translateBubbles`出口+`OverlayRenderer`(覆盖旧数据),幂等可重复.②用户译文替换表在渲染时套用(`OverlayRenderer.renderOverlay(..., replacementRules)`的`process()`),不是翻译时;挪回`translateBubbles`会逼重翻且非幂等规则套两次.规则只作用译文,切原文态不套.
- 规则变更必须作废已渲染译图:`refreshIfRulesChanged()`(比对原始JSON串不解析)→`renderGeneration++`+取消在途`prewarmWebtoon`/`showPartial`+清`renderLru`/`webtoonLru`;`onStart`为true时,分页重渲染,Webtoon先prewarm(不要先rebind,会闪回原图).在途写缓存前比对代次.
- `OverlayConfig`只能整份从`getOverlayConfig(prefs)`取:手写位置参数漏字段会让`replacementRules`/合并/对齐/字距行距落默认,悬浮窗缓存命中页看不到规则.加字段检查所有构造点.
- `BitmapLruCache`(截图查看器)key带规则指纹(`MangaViewerActivity.overlayCacheKey`,必须以`${entryId}_`开头供`retainEntries`认id),重翻失效同函数.
- 排版`LayoutEngine`:竖排去掉`\r`/`\n`(连续竖流),横排断行/竖排分列切点不落点串中间(`pullBackToDotRunStart`,点串比整行长才硬切).守卫`LayoutEngineTest`,`TranslateUtilsNumberedParseTest`,`TranslationTextRulesTest`.

### 悬浮球尺寸与透明度

- `FloatingBallStyle`(`utils/`)唯一来源:`Floating_Ball_Size`(50–200%)/`Floating_Ball_Alpha`(10–100%),游戏与漫画共用;两个Service建球时与`prefChangeListener`收到两键都调`apply`.
- 尺寸改子视图`layoutParams`,不走`scaleX/scaleY`(点击脉冲/双击/长按收尾会把scale收回1f,用户设的大小就没了).长按动画收尾alpha用用户值`ballAlpha`,否则一次长按抹成1.
- 错误态红圈只改自己那层alpha,不碰根视图;漫画藏球用`visibility=GONE`(不动alpha),三者不冲突.
- 尺寸变了要把窗口夹回屏幕(`FloatingBallStyle.clampIntoDisplay`,两Service的`applyBallStyle`都调):窗口x/y是左上角,球向右下长,调大贴边会出屏,转屏后可能整球不可达.

### OCR 与翻译取消

- `OcrExecution`把执行任务和停止信号传入同步ONNX调用;取消触发`RunOptions.setTerminate`,解码每轮检查取消,不把取消当识别失败回退.
- `OcrLock`在原生调用实际退出前保持互斥,持有者完成后自动清令牌与心跳;禁止仅凭任务已取消或心跳超时抢仍在执行的任务.
- 本地文本请求在`TranslateUtils`统一取批次互斥,工作线程持原生互斥到真正结束;退出阅读器只取消本次请求句柄.
- 页面模式取消,打开面板,切后台同步释放页面busy登记;回前台恢复模式时重新登记.
