# 漫画书架与阅读器模块

> 范围：`mangaimport/` 的运行时约束；扫描与身份见 [书库存储](../library/CLAUDE.md)，任务调度见 [翻译模块](../translate/CLAUDE.md)。

## 擦除几何与所有权

- `ReaderEraseSession` 只存不可变几何、有界持久快照与源像素摘要，不持 Bitmap/View；文件 IO、解压、规划与 SHA-256 都在锁外。
- 恢复必须校验页号、完整区域载荷、源像素 SHA256 与证据正文 SHA256；禁止推测匹配或自动重 OCR。
- 新 OCR、OCR/擦除阶段失败与取消同时使旧权限和 `.erase` 失效；完整 OCR 后翻译/API 失败保留几何。
- 半成品不授权擦除；损坏文件移除并安全回退，持久化失败不能丢译文。
- Activity 重建经 `ReaderTranslationHub` 保留控制器；退出只清几何/摘要内存，章节任务继续；`shutdown` 用 `revokeAll` 拒绝迟到提交。
- 删除作品先等任务退出，再清按完整作品身份隔离的私有目录。

## 位图、缩放与 Webtoon

- Webtoon 按目标宽精确缩放，禁止退回 2 的幂 `inSampleSize`（会解小再拉大）。
- 行高按原图宽高比钉死：`wrap_content + adjustViewBounds` 在 `setImageDrawable(null)` 会塌成 0 并连锁重排。
- `webtoonList.itemAnimator = null` 必须关，否则每次 `notifyItemChanged` 叠淡入淡出。
- 适配器三件套：重绑前 cancel 上次取图、同 holder 同页不清图、落地前双校验 `isActive` 与 `adapterPosition`。
- 切换显示态用 `notifyItemRangeChanged(0, itemCount)`；`notifyDataSetChanged` 会重置锚点弹走滚动位置。
- 旋转后三处尺寸必须靠布局回调重算，`pendingRealignPage` 在 `applyPager()`/`goToPage()` 清空。

## PDF

- 像素空间唯一来源是 `PdfRasterPolicy`（300 DPI 钉死），两处不一致即气泡错位；改 DPI 会废掉老译文。
- 权威缓存预算必须不小于单页上限（64MB ≥ 12M 像素 × 4B），否则 `LruCache.put` 立即自挤、恒不命中。
- 不在 `entryRemoved` 里 `recycle`：另一线程可能正在 `copy()`，会偶发白屏。
- PDF 关闭是终态；合法重建只能新建数据源，否则每次退出漏 FD；已缓存几何仍作答，别改成 0。
- 导出只有写完 trailer 才算成功，截断 PDF 无 xref 打不开；`skipped` 与 `untranslated` 必须分开计数。

## 导出与任务边界

- 先渲染译文再写任何条目；命名沿用原包序号，绝不按已译页重编号，条目必须保留原目录前缀并去重。
- `CancellationException` 重抛且临时文件在 `finally` 删除；进度只在 `STARTED` 后显示，`dismiss()` 只在真显示过时调。
- 章节 OCR 与页面模式共用 `OcrLock`；原生实际退出前不得释放，取消只是不再等待、不能提前放行。
- 章节取消标志必须与手动/队列解耦：`startChapterJob()` 会置 true，章节路径读它会把每页判成已取消。
- `preparedChannel` 容量必须为 0；写 8 会抽干整章，暂停时队列已空。
- 在途表 key 用自增 `Task.id` 而非页号（多章同页号会覆盖并结算错章）。
- 章键是剥过公共外层目录的标签，不能当路径；删除、元数据与导出目标一律从 `MangaPageRef.path` 推导。

## 主题与元数据

- 阅读器深浅跟 `reader_background`，不是系统主题；弹窗统一走 `ReaderDialogs` 强制 uiMode，否则白底白字。
- 一个控件只能登记在 `panelLabelIds`/`panelSubIds` 之一，重复登记会静默变淡。
- 来源字段已从模型删除：曾用 id 拼第三方 URL 被安装器按域名黑名单拒绝安装，禁止再引入。
- 坏元数据绝不能让导入失败；解析结果必须过 `isMeaningful()`，否则会填出全空简介。
