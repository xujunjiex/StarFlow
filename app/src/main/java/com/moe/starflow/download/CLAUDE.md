# 模型下载与管理模块

> 范围：`download/` 的运行时约束；跨模块规则见根 `AGENTS.md`/`CLAUDE.md`，源码与测试为准。

## 下载状态机

- 校验只认 MD5，不按 `file_size` 匹配；清单大小常与实体不符，误判会陷入「下载→删除→重下」循环。
- 多文件 Done 必须确认每个文件都有完整 target；只查第一个会让强退后的模型误判已下载。
- 下载完成立即 `markDone`，否则状态停在 Running，只有重启 `initialize()` 才识别。
- 页面进入先 `refreshFromDisk()`；取消或删除已入队的 key 必须从 `queuedKeys` 移除，否则会被自动重启。
- 大文件用 `.part` 后缀，完成后 rename；暂停保留 `.part` 并释放保活，取消等实际清理结束再删。
- 404/403 不重试，其他错误最多 3 次；下载前先查文件是否存在。
- `dataSync` 前台服务 + CPU 唤醒锁，息屏与切页不取消；停止、销毁与系统超时都必须释放锁。
- 日志统一走 `LogCollector`。

## 清单与行绑定

- 真值在 `assets/models/downloadinfo.json`，代码不硬编码文件名、大小或下载 URL。
- 行模板的 `row_*` ID 在多次 `<include>` 间重复，查找必须以行根 View 为作用域；全局 `findViewById` 只命中第一行并串数据。
- 每个 `<include>` 必须带唯一 `android:id` 作为行根。
- 行按 id 复用时，四个下载按钮必须每个状态都显式赋值；只写要显示的那个会残留上一轮的暂停/取消（`LlamaCppRowButtonsTest`）。
- 卡片间距取自行模板 `layout_marginBottom` 并记在 `RowTag`，最后一张置 0；id 列表直接比 `List<String>`，不要拼分隔符。
- 新增模型要同步清单、`modelRows`、布局行、中英字符串，以及 `baseDirFor`（Repository/Service 各一份）与 `displayName` 等穷尽 `when`，否则编译失败。
- 下载通知里的模型名必须走 `SrModelManager.nameResOf`，不能硬编码英文或错档。

## 超分与简繁

- 所有 SR 档位都下载、不打进 APK；落盘 `getExternalFilesDir("sr")`，文件名取自清单。
- 同一 `files/sr/` 内所有 SR `file_name` 必须互不重名：SE 与 Pro 的 `up2x-*.param` 上游同名同 MD5，Pro 必须改名 `up2x_pro_*`。
- `LEGACY_KEY_MAP` 只允许「键已不存在」的族内迁移；照片族键回归后必须删掉指向动漫键的重定向，否则静默跑错权重。
- 简繁表不是模型；其下载状态与 `zh_script_table_*` 开关必须进 `NovelEngineConfig.KEYS`，否则小说队列缓存的引擎不重建。
- 简繁表文件逐字保留上游内容（含许可头），改表必须换 SHA 并同步 MD5/大小。

## OCR 文件边界

- assets 中已无 PP-OCRv5 模型，det/rec_zh/字典全部下载；`loadDictionary()` 只读外部目录，不 fallback assets。
- rec en/ko/ru 的字典随 rec 串行下载；缺字典等同缺模型。
- 语言可选中不等于模型可用：ZH/JA 仍要下载 rec_zh；EN 未下载回退 ZH，KO/RU 未下载必须提示。
- 方向分类（cls）已整体删除，不要按旧文档恢复。
