# 图片超分模块

> 范围：`sr/` 运行期约束；跨模块规则见根 `AGENTS.md` / `CLAUDE.md`，阅读器接线见 [mangaimport/CLAUDE.md](../mangaimport/CLAUDE.md)。

## 执行与精度边界

- 唯一页超分路径：`ReaderSuperResolution.runSr` → `SrProcessor` → `NcnnSrEngine` → JNI。Anime4K 是独立 GLES3 显示处理，不得算作模型超分成功产物。
- 禁止引入邻页预加载、宽高跳过阈值、1080 短边限制或隐藏输入/输出 MP 上限；仅按用户 MP 阈值内存下采样（`0` 不压缩），失败不自动改参数重试，产物比原图小仍保存。
- 无 Vulkan 时 ESRGAN 必须明确报不可用，其余模型回落 CPU；存储精度与 FP16 算术分开控制，GPU 不支持的精度回落须写入记录；SPIR-V shader 禁止跨精度复用。

## 锁、代次与队列所有权

- 获取 `OcrLock` 时登记真实执行 `Job` 与来源；原生退出前保持锁与“正在停止”态，不提交已取消页结果。模型切换受原生 `shared_ptr` + Kotlin lease 保护，禁止释放在用实例；`Anime4kEngine.initialize()` 失败须显式关闭 `glThread`。
- 页任务在解码前捕获页 `generation`，注册与提交前均复核；删除页先递增 `generation` 再取消任务，禁止迟到任务采用新 `generation` 复活已删产物。
- `SrRequest` 冻结参数与权重版本；`SrChapterQueue` 同书按提交顺序串行，等待章仅存页号与请求快照，轮到本章时才做模型预检。删除书籍前必须等待队列退出。

## 产物存储与渲染一致

- 活动产物存当前书库 `.starflow/books/<UUID>/sr/`，调用捕获 `LibrarySession` 与作品引用；基准广播仅 debug 启用，产物在 `files/sr/`。
- `SrStore` 按书籍身份 + 稳定源页键每页保留一份有效结果：新图写入并校验后才提交新 JSON 修订再删旧图（SAF 不依赖原子重命名，失败保留旧图）；产物无容量上限，不按 LRU 淘汰，仅清无引用图与临时文件。
- 进度条紫色标记以实际可用产物为准，与翻译状态独立；保存/删除由 `ReaderSuperResolution` 同步更新底图并作废译图缓存；渲染缓存签名含产物修订，签名变更丢弃结果且预览不得回收缓存自持位图。
- 改动 `ImportedPageSr` 状态字面量须同步 DAO 查询；页序重排与译文表共用同一 Room 事务。
