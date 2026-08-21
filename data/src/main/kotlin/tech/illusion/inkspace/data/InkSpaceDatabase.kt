package tech.illusion.inkspace.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * ### version 1 → 2（M2）
 *
 * `persistence-and-build.md` §9 的检查清单把「加了列/改了类型 ⇒ 必须动 `version` 与迁移」
 * 写成硬项，所以这里走**手写迁移**，而不是 `fallbackToDestructiveMigration()`。
 *
 * 被否掉的那条路（如实记下代价）：`fallbackToDestructiveMigration()` 只会清掉开发机上
 * 那几本书的进度，M2 前无外部用户，代价确实小 —— 但 M3 要加划线表时同样的问题会再来一次，
 * 而**那时用户数据是真的**。而且 `theMigrationFromV1ToV2KeepsExistingBooksAndProgress`
 * 是**唯一**能证明"M1 存下来的进度在 M2 之后还在"的断言，正好是 M1 验收标准第 6 条的延续；
 * 破坏性迁移会让这条断言变成不可写。
 *
 * `exportSchema` 同时从 `false` 翻成 `true`，并在 `data/build.gradle.kts` 里配了
 * `room.schemaLocation` —— ⚠️ **两者必须成对**，只开 `exportSchema` 会复现 §1.8 记的那条
 * 持续警告 `Schema export directory was not provided`。schema JSON 进 git，
 * `1.json` 是从 v1 代码上**真跑 KSP 导出**的（不是手写的），`MigrationTestHelper` 靠它建 v1 库。
 *
 * ### `import_failures` 的 DDL 为什么逐字抄导出的 schema
 *
 * Room 在迁移跑完后会调 `validateMigration`，把**迁移结果**与编译进来的 v2 期望 schema
 * 逐列比对，不一致就抛 `IllegalStateException: Migration didn't properly handle …`。
 * 所以这条 `CREATE TABLE` 里的反引号、`NOT NULL`、`PRIMARY KEY(...)` 写法必须与
 * `schemas/…/2.json` 的 `createSql` 一致 —— 那不是风格问题，是这条迁移能不能通过验证。
 */
val MIGRATION_1_2: Migration = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // 三个新列。默认值必须与 BookEntity 的 Kotlin 默认值对齐（0 / null / null），
        // 否则"迁移后新列是默认值"这条断言与新装用户看到的值会不一致。
        db.execSQL("ALTER TABLE `books` ADD COLUMN `sizeBytes` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `books` ADD COLUMN `coverPath` TEXT")
        db.execSQL("ALTER TABLE `books` ADD COLUMN `addedAtSourcePath` TEXT")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `import_failures` (" +
                "`sourcePath` TEXT NOT NULL, " +
                "`fileName` TEXT NOT NULL, " +
                "`reason` TEXT NOT NULL, " +
                "`reasonClass` TEXT NOT NULL, " +
                "`failedAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`sourcePath`))",
        )
        // `progress` 表**一个字都没动** —— blockIndex / charOffset 两个分量原样留着。
        // 这是 M1 验收标准第 6 条("退出重进位置不丢")能跨越 M2 的全部理由。
    }
}

@Database(
    entities = [BookEntity::class, ProgressEntity::class, ImportFailureEntity::class],
    version = 2,
    exportSchema = true,
)
abstract class InkSpaceDatabase : RoomDatabase() {

    abstract fun bookDao(): BookDao
    abstract fun progressDao(): ProgressDao
    abstract fun importFailureDao(): ImportFailureDao

    companion object {
        @Volatile private var instance: InkSpaceDatabase? = null

        fun get(context: Context): InkSpaceDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    InkSpaceDatabase::class.java,
                    "inkspace.db",
                ).addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
    }
}
