# 数据与缓存模块

> 范围：`data/` 运行期约束；跨模块规则见根 `AGENTS.md` / `CLAUDE.md`，书库存储见 [library/CLAUDE.md](../library/CLAUDE.md)。

## 数据库与迁移不变量

- **双库职责隔离**：活动漫画/小说书目、进度与处理记录存储在按目录分离的 `library/LibraryDatabase`（事务内保存，不向作品目录镜像）；全局 `translation_history.db` 仅服务截图历史，旧书库表只作只读迁移输入。
- **Room 迁移约束**：新增实体字段在手工 `CREATE TABLE` 迁移语句中**不可**多写 SQL `DEFAULT`（Kotlin 默认值不在 Room schema 中，多写会导致升级打开即抛 `IllegalStateException`）；迁移改动必须配真实数据库 schema 逐列核对测试（参考 `ImportedPageSrDaoTest`、`PipelineTraceMigrationAndDaoTest`）。
- **页序重排事务性**：`rekeyPages` 必须在单个 `@Transaction` 内完成“读 → 删 → 按新下标重插”；逐行 `UPDATE pageIndex` 会在置换中撞主键，导致 `REPLACE` 静默丢行。
- **`novel_paragraph_translation` 主键陷阱**：主键 `(novelId, novelKey, chapterIndex, paraIndex)` 不含 `splitVersion`；改动切分规则时必须先清理旧版本行，否则 `insertIgnore` 会被旧行静默吞掉。
- **不可替代字段**：`imported_page_translation.ocrModel` 独立保存，不能复用会被翻译覆盖的 `translatorName`；v23→v24 须保持按列补齐的非破坏性兼容。

## 历史缓存与变更订阅

- **漫画 `bubbleRects` 载荷**：渲染、详情与复制统一经 `TranslationCacheUtils.readBubbleTexts` / `rebuildBubblesFromCache` 读取，禁止用展示用编号文本反推区域边界；仅 OCR 的显示回填文本序列化时必须排除，不得存成译文。
- **缓存命中边界**：游戏模式仅精确匹配；漫画模式 256-bit pHash 完全一致后再按 `(sourceLang, targetLang)` 与裁剪尺寸/位置过滤，相似度兜底默认停用。`TranslationCacheUtils.isSparseHash` 过滤低信息量 hash；pHash 展示保留 64 位完整十六进制。
- **双 `sessionId` 语义**：`sessionId` 与 `createdAt` 从同 pHash 旧记录继承（永不变，供按创建排序）；`lastSessionId` 与 `updatedAt` 每次翻译/缓存命中更新（供按修改排序）。
- **⚡ 缓存徽标来源**：仅内存 LRU 命中显示 `⚡`；数据库反序列化结果（`fromCache=true` 但 `isInMemoryCache=false`）永不显示 `⚡`。
- **变更监听陷阱（`observeHistoryChanges`）**：
  - 禁止加 `distinctUntilChanged`（原地更新旧记录时最新 id 不变但内容已变）。
  - 订阅方必须 `drop(1)` 跳过首帧通知，并做单飞 + 去抖（`HistoryFragment.scheduleRefresh`），防止 IO 并发回包旧覆新。
  - 自动刷新期间不得逐条打日志，以免冲掉 `starflow.log` 滚动崩溃块。

## 译图与重翻生命周期

- 有 `bubbleRects` 按区域实时渲染，缺失时回退 `imagePath` 以兼容旧记录。
- `MangaViewerActivity` 的 `BitmapLruCache` key 必须含条目 ID、模式、替换规则指纹与渲染参数指纹；运行期淘汰/替换仅移引用，仅视图释放后整体关闭才回收；交付前复核当前条目、模式与现读指纹，过期结果直接回收不上屏。
- 重翻沿用原框选区域与历史 ID，完成后先更新内存快照再作废该条目各态缓存；`manga-ocr` 重翻必须配 `RT_DETR_V2`（不可配忽略 ocr 参数的 `PP_OCR_V5`）。
- `ZoomableImageView` 通过图片矩阵旋转，三态切换与换页时复位，不得用 View 旋转绕过图片几何。
