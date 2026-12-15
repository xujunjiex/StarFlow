# 小说导入与阅读模块

> 范围：`novel/` 的运行时约束；扫描与身份见 [书库存储](../library/CLAUDE.md)，共享任务设施见 [翻译模块](../translate/CLAUDE.md)。

## 分页几何与锚点

- `NovelPaginator` 与 `NovelPageView` 必须读同一份 `StaticLayout` 几何：段高 = `getLineBottom - getLineTop` 之和；探针估行高、substring 重排或把段距折成整行都会裁掉底部文字。
- 阅读位置是 `NovelAnchor(段号, 段内比例)`；`pageOfParagraph` 只给含该段首页，不能用来恢复。
- 锚点同时是强制分页点（`forceBreak`）；带位重排期间必须 `carryAnchor` 钉住，只有真导航可重取。
- 在途 `loadChapter` 完成时若同章但用户已主动导航（`turnPage`/`goToPage`/pager 拖动/滚动代次递增），仍更新内容/适配器但按最新 `pendingAnchor` 落位；`refreshTranslations` 必须单飞可取消，旧快照不得覆盖新快照。
- 重排后页数缩到当前页号以下会重置第 0 页，刷新页表后必须紧跟 `setCurrentItem`。
- Robolectric 文本引擎是桩，排版正确性只能真机确认；单测绿不代表行高正确。

## 段落与切分版本

- TXT 与文件夹 txt 必须「一行一段」；不切会让整章压成少数巨块，翻译一次超上下文、分母恒 1、锚点全落同段。
- 该规则只用于 TXT：HTML/EPUB 的单个换行是段内 `<br>`，再归一化会切碎整段。
- 显示与翻译解耦：所有非空段落（含 `SKIP`/`IMAGE`）在原文/译文/双语、翻页、滚动、导出中全部可见；`SKIP` 只表示不送翻译，原样透传一次且忽略误传译文，整章只有 `SKIP` 不算空章。
- `NovelParagraphSplitter` 按内容判据分类：含至少 1 个字母/数字/CJK 码点（排除长音符 `ー` U+30FC）为 `TEXT`，纯标点/符号/分隔符为 `SKIP`；非空块顺序占 `0..N-1`，`SKIP` 不计入 `translatableIndexes`/分母/字数/批次/多选翻译。
- 译文表主键不含 `splitVersion`，旧行会占住主键让新行 `insertIgnore` 静默写不进；段界或段号映射变化必须 +1 并保留 `resetStale`→`deleteOtherVersions` 清理路径（当前值 3；仅调整 `TEXT`/`SKIP` 内容判据不改变段号映射，不递增）。

## 导入与插图

- 单 HTML 读不到兄弟图片是 SAF 硬限制；有插图必须用文件夹导入。
- 夹内 html 图只能靠导入时递归拷贝，路径必须过 `sanitizeRelPath` 与 `resolveInsideTree`；放行 `../` 可覆盖别的书或日志。
- 抽取图片地址前必须先剥 `head`/`script`；标记 `📷 [图片]` 前后各留一空行，第 i 个 IMAGE 段配第 i 张图。
- 读不到的图写 `null` 并回落占位文本；少一张图不能丢正文。
- 图片放大封顶 3×、分页限一页高，绝不裁图。

## 翻译队列与锁

- 含图批外面绝不能再持 `OcrLock`（不可重入）；全包只有 `NovelImagePipeline` 持锁，等锁上限 20s。
- 含图批串行有两条路（前台 `imageBusy`、整章 `imageGate`），try/finally 漏放会让插图永远排队；`imageBusy` 在 `start`/`stop` 复位且 `set(true)` 必须与 `try/finally { set(false) }` 配对。
- 手动/选段/整章结束（成功或取消）必须复位队列状态并清空 `batchParaIndexes`。
- 同图不许两路同翻；删除尤其要拦，否则那批落库会把译文写回来。
- `resetToIdleRows` 必须同时把 `imagePayload` 置 NULL，它是「图已翻」的另一凭据。
- 在飞账本一切读写持锁，否则 `ConcurrentModificationException` 抛在 `launch` 里直接崩进程。
- 分母用 `paragraphCountOf(includeImages = true)`；单段 ensure 必须 `markEnsured = false`。
- 插图载荷列随 DB v21→v22 增加（可空、无 DEFAULT）；改 Entity 必须同步迁移，版本真值在 `@Database(version=)`。

## 面板、通知与导出

- 面板是打开瞬间的快照，宿主改值必须显式回推；新增宿主字段必须进 `notifyHostState`，面板不留第二份数据。
- 通知通道只走 `TranslationNotifyChannel.ensure`（`translation_progress`，`IMPORTANCE_DEFAULT`）；旧通道重要度创建后改不了，换 id 要删旧通道。
- 阅读器队列通知不进 registry、不要前台服务：队列活在 `lifecycleScope`，离开即停。
- 导出落点是手机 Download（`MediaStore.Downloads`），不写 `getExternalFilesDir()`（Android 11+ 进不去且卸载即删）；所有 `runCatching`/`catch` 放行 `CancellationException`，写入中途取消也删除未完成 MediaStore 文件，绝不把译文降级成原文。
- 模型切换立即生效：翻译器按 `textConfigFingerprint` 缓存，配置变更或 `onDestroy` 必须显式 `release()`。
