package com.moe.starflow.data
import com.moe.starflow.translate.widget.*

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        HistoryEntity::class,
        PageCacheEntity::class,
        TextTranslateRecord::class,
        ChatMessageEntity::class,
        ImportedPageTranslation::class,
        NovelParagraphTranslation::class,
        ImportedPageSr::class,
        PipelineTraceEntity::class,
        PipelineTraceLinkEntity::class,
    ],
    version = 25,
    exportSchema = false
)
abstract class TranslationHistoryDatabase : RoomDatabase() {

    abstract fun historyDao(): TranslationHistoryDao

    abstract fun textTranslateRecordDao(): TextTranslateRecordDao

    abstract fun chatMessageDao(): ChatMessageDao

    abstract fun importedPageTranslationDao(): ImportedPageTranslationDao

    abstract fun novelParagraphTranslationDao(): NovelParagraphTranslationDao

    /** 超分逐页记录（阅读器超分面板的记录系统）。 */
    abstract fun importedPageSrDao(): ImportedPageSrDao

    /** 全应用翻译/识别/擦除/超分管线耗时追踪记录与关联索引。 */
    abstract fun pipelineTraceDao(): PipelineTraceDao

    companion object {
        @Volatile
        private var instance: TranslationHistoryDatabase? = null

        // 版本 2 → 3：添加 sessionId 字段
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE translation_history ADD COLUMN session_id TEXT NOT NULL DEFAULT ''")
            }
        }

        // 版本 3 → 4：page_cache 添加 cropWidth/cropHeight 字段
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE page_cache ADD COLUMN cropWidth INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE page_cache ADD COLUMN cropHeight INTEGER NOT NULL DEFAULT 0")
            }
        }

        // 版本 4 → 5：translation_history 添加 updated_at 字段
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE translation_history ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0")
            }
        }

        // 版本 5 → 6：无 schema 变更（版本号跳转，迁移为空）
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) { /* no schema change needed */ }
        }

        // 版本 6 → 7：无 schema 变更（版本号跳转，迁移为空）
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) { /* no schema change needed */ }
        }

        // 版本 7 → 8：无 schema 变更（版本号跳转，迁移为空）
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) { /* no schema change needed */ }
        }

        // 版本 8 → 9：translation_history 添加 original_image_path / is_retranslated
        // page_cache 添加 crop_left / crop_top / crop_right / crop_bottom
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE translation_history ADD COLUMN original_image_path TEXT")
                db.execSQL("ALTER TABLE translation_history ADD COLUMN is_retranslated INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE page_cache ADD COLUMN crop_left INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE page_cache ADD COLUMN crop_top INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE page_cache ADD COLUMN crop_right INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE page_cache ADD COLUMN crop_bottom INTEGER NOT NULL DEFAULT 0")
            }
        }

        // 版本 9 → 10：translation_history 和 page_cache 添加 pHash2/pHash3/pHash4（256-bit 扩展感知哈希）
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE translation_history ADD COLUMN pHash2 INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE translation_history ADD COLUMN pHash3 INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE translation_history ADD COLUMN pHash4 INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE page_cache ADD COLUMN pHash2 INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE page_cache ADD COLUMN pHash3 INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE page_cache ADD COLUMN pHash4 INTEGER NOT NULL DEFAULT 0")
            }
        }

        // 版本 10 → 11：修复漏加的 last_session_id 列，以及 createdAt → created_at 列名问题
        // 根因：1ec7831 添加 lastSessionId 时用了 fallbackToDestructiveMigration()（旧数据丢弃），
        // 导致后续重建 DB 时字段以当时的 Entity 为准（createdAt 而非 created_at），且从未经过迁移添加 last_session_id
        // 注意：必须幂等——先 PRAGMA 检查列是否存在，再决定操作。直接 ALTER TABLE 会在列已存在时崩溃
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val cursor = db.query("PRAGMA table_info(translation_history)")
                val columnNames = mutableSetOf<String>()
                while (cursor.moveToNext()) {
                    columnNames.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
                }
                cursor.close()

                // 在 createdAt 重命名之前先确保 last_session_id 存在
                if (!columnNames.contains("last_session_id")) {
                    db.execSQL("ALTER TABLE translation_history ADD COLUMN last_session_id TEXT NOT NULL DEFAULT ''")
                }

                if (columnNames.contains("createdAt")) {
                    // SQLite 不支持直接重命名列，需要重建表
                    db.execSQL("""
                        CREATE TABLE translation_history_new (
                            id INTEGER NOT NULL PRIMARY KEY,
                            type INTEGER NOT NULL,
                            sourceText TEXT,
                            translatedText TEXT,
                            imagePath TEXT,
                            thumbnailPath TEXT,
                            sourceLang TEXT NOT NULL,
                            targetLang TEXT NOT NULL,
                            translatorName TEXT NOT NULL,
                            pHash INTEGER NOT NULL,
                            pHash2 INTEGER NOT NULL DEFAULT 0,
                            pHash3 INTEGER NOT NULL DEFAULT 0,
                            pHash4 INTEGER NOT NULL DEFAULT 0,
                            created_at INTEGER NOT NULL DEFAULT 0,
                            session_id TEXT NOT NULL DEFAULT '',
                            last_session_id TEXT NOT NULL DEFAULT '',
                            updated_at INTEGER NOT NULL DEFAULT 0,
                            original_image_path TEXT,
                            is_retranslated INTEGER NOT NULL DEFAULT 0
                        )
                    """.trimIndent())
                    db.execSQL("""
                        INSERT INTO translation_history_new
                        (id, type, sourceText, translatedText, imagePath, thumbnailPath,
                         sourceLang, targetLang, translatorName, pHash, pHash2, pHash3, pHash4,
                         created_at, session_id, last_session_id, updated_at, original_image_path, is_retranslated)
                        SELECT
                        id, type, sourceText, translatedText, imagePath, thumbnailPath,
                        sourceLang, targetLang, translatorName, pHash, pHash2, pHash3, pHash4,
                        createdAt, session_id, last_session_id, updated_at, original_image_path, is_retranslated
                        FROM translation_history
                    """.trimIndent())
                    db.execSQL("DROP TABLE translation_history")
                    db.execSQL("ALTER TABLE translation_history_new RENAME TO translation_history")
                    // 重建索引
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_translation_history_type_created_at ON translation_history(type, created_at)")
                }
            }
        }

        // 版本 11 → 12：添加 bubble_rects 列，存储气泡位置数据
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE translation_history ADD COLUMN bubble_rects TEXT")
            }
        }

        // 版本 12 → 13：新增 text_translate_record 表（文本翻译页最近记录）。
        // ⚠️ 纯新增、幂等，绝不 ALTER 现有表。fallbackToDestructiveMigration 已启用，
        //    不提供此迁移会导致升级用户整库删除（数据丢失）——此迁移是数据安全的第一道保障。
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS text_translate_record (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "original_text TEXT NOT NULL, translated_text TEXT NOT NULL, " +
                    "source_lang TEXT NOT NULL, target_lang TEXT NOT NULL, " +
                    "engine_name TEXT NOT NULL, created_at INTEGER NOT NULL)"
                )
            }
        }

        // 版本 13 → 14：新增 chat_message 表（AI 对话历史）。
        // ⚠️ 纯新增、幂等，绝不 ALTER 现有表。fallbackToDestructiveMigration 已启用，
        //    不提供此迁移会导致升级用户整库删除（数据丢失）。
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS chat_message (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "role INTEGER NOT NULL, content TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL)"
                )
            }
        }

        // 版本 14 → 15：新增 imported_page_translation（阅读器每页翻译记录）。
        // ⚠️ 纯新增、幂等，绝不 ALTER 现有表。
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS imported_page_translation (" +
                    "mangaId INTEGER NOT NULL, " +
                    "pageIndex INTEGER NOT NULL, " +
                    "state INTEGER NOT NULL, " +
                    "sourceText TEXT, " +
                    "translatedText TEXT, " +
                    "bubbleRects TEXT, " +
                    "failCode TEXT, " +
                    "failMessage TEXT, " +
                    "updatedAtMs INTEGER NOT NULL, " +
                    "PRIMARY KEY(mangaId, pageIndex))"
                )
            }
        }

        // 版本 15 → 16：imported_page_translation 添加 mangaKey（漫画身份指纹 title|addedAt）。
        // 修复：删除漫画后重导会复用旧 id，残留的孤儿记录会把「已删除漫画的译图层」错误映射到新漫画；
        // 指纹不匹配即忽略 → 从根上杜绝（旧行 mangaKey 为 NULL 也不会被采用）。
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE imported_page_translation ADD COLUMN mangaKey TEXT")
            }
        }

        // 版本 16 → 17：imported_page_translation 添加翻译元数据列（翻译器/源语言/目标语言），做详情展示。
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE imported_page_translation ADD COLUMN translatorName TEXT")
                db.execSQL("ALTER TABLE imported_page_translation ADD COLUMN sourceLang TEXT")
                db.execSQL("ALTER TABLE imported_page_translation ADD COLUMN targetLang TEXT")
            }
        }

        // 版本 17 → 18：新增 novel_paragraph_translation（小说段落译文）。
        // ⚠️ 纯新增、幂等，绝不 ALTER 现有表。fallbackToDestructiveMigration 已启用，
        //    不提供此迁移会导致升级用户整库删除（数据丢失）——此迁移是数据安全的第一道保障。
        //
        // ⚠️ 列定义必须与 NovelParagraphTranslation **逐字对齐**，包括**不要写 DEFAULT**：
        //    Kotlin 的数据类默认值（`translatedText = ""`）是语言层的，Room 生成的建表语句
        //    里**没有** DEFAULT 子句。这里多写一个 `DEFAULT ''` 就会与 Entity 的 schema 不符，
        //    升级用户一打开库即抛 IllegalStateException —— 而全新安装的用户完全遇不到。
        //    有守卫测试逐列比对（NovelParagraphTranslationDaoTest）。
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS novel_paragraph_translation (" +
                    "novelId INTEGER NOT NULL, " +
                    "novelKey TEXT NOT NULL, " +
                    "chapterIndex INTEGER NOT NULL, " +
                    "paraIndex INTEGER NOT NULL, " +
                    "sourceText TEXT NOT NULL, " +
                    "translatedText TEXT NOT NULL, " +
                    "state INTEGER NOT NULL, " +
                    "failCode TEXT, " +
                    "translatorName TEXT, " +
                    "sourceLang TEXT, " +
                    "targetLang TEXT, " +
                    "splitVersion INTEGER NOT NULL, " +
                    "updatedAt INTEGER NOT NULL, " +
                    "PRIMARY KEY(novelId, novelKey, chapterIndex, paraIndex))"
                )
            }
        }

        /**
         * v18 → v19：**超分逐页记录表**（阅读器超分面板的记录系统）。
         *
         * 纯新增 + 幂等（`CREATE TABLE IF NOT EXISTS`），绝不 ALTER 现有表 —— 与 [MIGRATION_17_18] 同一写法。
         *
         * ⚠️ 列定义必须与 [ImportedPageSr] **逐字对齐**，包括**不写 DEFAULT**：
         * Kotlin 的数据类默认值（`state = 0`）是语言层的，Room 生成的建表语句里**没有** DEFAULT 子句。
         * 多写一个 `DEFAULT 0` 就会与 Entity 的 schema 不符 → 升级用户一打开库即抛
         * `IllegalStateException: Migration didn't properly handle`，而**全新安装的用户完全遇不到**。
         * 守卫：`ImportedPageSrDaoTest`（Robolectric 真建库并跑迁移链）。
         */
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS imported_page_sr (" +
                    "mangaId INTEGER NOT NULL, " +
                    "pageIndex INTEGER NOT NULL, " +
                    "state INTEGER NOT NULL, " +
                    "modelName TEXT, " +
                    "srcWidth INTEGER NOT NULL, " +
                    "srcHeight INTEGER NOT NULL, " +
                    "srcBytes INTEGER NOT NULL, " +
                    "outWidth INTEGER NOT NULL, " +
                    "outHeight INTEGER NOT NULL, " +
                    "outBytes INTEGER NOT NULL, " +
                    "failCode TEXT, " +
                    "failMessage TEXT, " +
                    "startedAtMs INTEGER NOT NULL, " +
                    "finishedAtMs INTEGER NOT NULL, " +
                    "updatedAtMs INTEGER NOT NULL, " +
                    "mangaKey TEXT, " +
                    "PRIMARY KEY(mangaId, pageIndex))"
                )
            }
        }

        /** v19 → v20：截图历史增加显式 OCR/翻译处理状态。 */
        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE translation_history ADD COLUMN processing_state INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE translation_history SET processing_state = 1 WHERE (translatedText IS NULL OR trim(translatedText) = '') AND sourceText IS NOT NULL AND trim(sourceText) <> ''")
            }
        }

        /**
         * v20 → v21：阅读器每页记录增加 **产出原文的 OCR 模型名**（`ocrModel`）。
         *
         * 只 OCR 的页 `translatorName` 是空的，而详情面板要能回答「这段识别文本是哪个模型认出来的」
         * （用户口径 2026-10：详情里要有**时间、模型、识别文本**）。
         *
         * ⚠️ 与 [MIGRATION_18_19] 的「纯新增建表」不同，这是在**已有表上加列**：
         * - 列必须**可空、且不带 DEFAULT**：Kotlin 侧 `ocrModel: String? = null` 只是语言层默认值，
         *   Room 生成的建表语句里没有 DEFAULT 子句；多写一个默认值就会与 Entity schema 不符 →
         *   升级用户一打开库即抛 `IllegalStateException: Migration didn't properly handle`。
         * - 旧行填 NULL（当时的模型名已无从考证），**不能**用"当前设置"糊上去。
         *   ⚠️ 之所以不用 `translatorName` 复用：它会被后续翻译覆盖成译者的名字，
         *   "这一页当初是谁认的字"就永久丢失了。
         * 守卫：`ImportedPageTranslationMigrationTest`（真建库跑迁移 + 逐列比对 schema）。
         */
        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE imported_page_translation ADD COLUMN ocrModel TEXT")
            }
        }

        /**
         * v21 → v22：小说段落译文表增加 **图片翻译载荷**（`imagePayload`）。
         *
         * 小说阅读器现在会翻译 epub 里的插图（OCR → 翻译 → 画回图片）。图片段的一行里：
         * `sourceText` / `translatedText` 存拼接后的原文与译文（导出、进度、三态都靠它们），
         * `imagePayload` 存**文字块 + 矩形 + 原文 + 译文**的 JSON —— 没有它就没法把译文画回图上，
         * 每次重排/重开阅读器都得重跑一次 OCR（几秒）与一次翻译请求（花钱）。
         *
         * ⚠️ 与 [MIGRATION_20_21] 同一条纪律：加列必须**可空且不带 DEFAULT**
         * （Kotlin 侧 `imagePayload: String? = null` 只是语言层默认值，Room 生成的建表语句里
         * 没有 DEFAULT 子句；多写一个就会 `Migration didn't properly handle`）。
         * 旧行填 NULL —— 那时还没翻过图片，"补一个空载荷"与 NULL 同义。
         * 守卫：`NovelParagraphTranslationMigrationTest`（真建库跑迁移 + 逐列比对 schema）。
         */
        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE novel_paragraph_translation ADD COLUMN imagePayload TEXT")
            }
        }
        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE imported_page_sr ADD COLUMN executionJson TEXT")
                db.execSQL("ALTER TABLE imported_page_sr ADD COLUMN sourcePageKey TEXT")
            }
        }

        /**
         * v23 → v24：修复不同开发分支都使用 v23、但 Room schema hash 不同导致的升级崩溃。
         *
         * 这些分支已在数据库 v23 上分别加入 sourcePageKey / executionJson；旧库可能已有其中一个、
         * 两个都有但 identity_hash 来自另一分支，或仍缺列。迁移逐列检查并补齐，保留已有记录，
         * Room 随后会写入当前 schema hash。不要改成 destructive migration。
         */
        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val columns = mutableSetOf<String>()
                db.query("PRAGMA table_info(imported_page_sr)").use { cursor ->
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    while (cursor.moveToNext()) columns += cursor.getString(nameIndex)
                }
                if (columns.isEmpty()) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS imported_page_sr (" +
                            "mangaId INTEGER NOT NULL, pageIndex INTEGER NOT NULL, state INTEGER NOT NULL, " +
                            "modelName TEXT, srcWidth INTEGER NOT NULL, srcHeight INTEGER NOT NULL, " +
                            "srcBytes INTEGER NOT NULL, outWidth INTEGER NOT NULL, outHeight INTEGER NOT NULL, " +
                            "outBytes INTEGER NOT NULL, failCode TEXT, failMessage TEXT, " +
                            "startedAtMs INTEGER NOT NULL, finishedAtMs INTEGER NOT NULL, " +
                            "updatedAtMs INTEGER NOT NULL, mangaKey TEXT, sourcePageKey TEXT, executionJson TEXT, " +
                            "PRIMARY KEY(mangaId, pageIndex))"
                    )
                } else {
                    if ("sourcePageKey" !in columns) {
                        db.execSQL("ALTER TABLE imported_page_sr ADD COLUMN sourcePageKey TEXT")
                    }
                    if ("executionJson" !in columns) {
                        db.execSQL("ALTER TABLE imported_page_sr ADD COLUMN executionJson TEXT")
                    }
                }
            }
        }

        /**
         * v24 → v25：纯新增幂等建表 `pipeline_trace` 与 `pipeline_trace_link`，
         * 用于常开低开销记录全应用 4 大模块的真实执行甘特图，不改动任何已有表结构。
         */
        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pipeline_trace` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`module` TEXT NOT NULL, " +
                        "`mode` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`engine_summary` TEXT NOT NULL, " +
                        "`total_ms` INTEGER NOT NULL, " +
                        "`ttfp_ms` INTEGER NOT NULL, " +
                        "`api_calls` INTEGER NOT NULL, " +
                        "`status` TEXT NOT NULL, " +
                        "`created_at` INTEGER NOT NULL, " +
                        "`trace_json` TEXT NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_pipeline_trace_module_created_at` " +
                        "ON `pipeline_trace` (`module`, `created_at`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_pipeline_trace_created_at` " +
                        "ON `pipeline_trace` (`created_at`)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pipeline_trace_link` (" +
                        "`record_key` TEXT NOT NULL, " +
                        "`trace_id` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`record_key`, `trace_id`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_pipeline_trace_link_trace_id` " +
                        "ON `pipeline_trace_link` (`trace_id`)"
                )
            }
        }

        fun getInstance(context: Context): TranslationHistoryDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    TranslationHistoryDatabase::class.java,
                    "translation_history.db"
                ).addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21, MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25)
                .fallbackToDestructiveMigration()
                .build().also { instance = it }
            }
        }
    }
}
