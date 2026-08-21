package tech.illusion.inkspace.data

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/**
 * ★ v1 → v2 迁移：**M1 存下来的进度在 M2 之后还在。**
 *
 * 这是**唯一**能证明那件事的断言，也正是 M1 验收标准第 6 条（"退出重进位置不丢"）的延续。
 * 所以本任务选了手写 `Migration(1, 2)` 而不是 `fallbackToDestructiveMigration()` ——
 * 后者会让这条断言变成不可写。
 *
 * ### ⚠️ 与计划的一处偏差，如实记下
 *
 * 计划写"打开 `exportSchema = true` …… 用 `MigrationTestHelper` 写 T8"，但 **v1 是以
 * `exportSchema = false` 发出去的，仓库里没有 `1.json`** —— 没有它 `MigrationTestHelper`
 * 建不出 v1 库。解法不是手写 `1.json`（那会变成"我以为 v1 长这样"），而是**先在未改动的
 * v1 代码上把 `exportSchema` 翻成 `true` 跑一次 KSP，把导出的 `1.json` 提交进仓库**，
 * 再做 v2 改动。所以 `schemas/…/1.json` 是**真跑出来的**，`identityHash`
 * (`233b85592147729df42b4c7b0f3f0fed`) 就是 v1 那个 schema 的哈希。
 *
 * ### `runMigrationsAndValidate` 到底验了什么
 *
 * 它跑完 [MIGRATION_1_2] 之后，把**迁移结果的实际 schema** 与 `2.json` 逐列比对
 * （列名、affinity、notNull、主键），不一致就抛
 * `IllegalStateException: Migration didn't properly handle: …`。
 * 所以"迁移 SQL 写错一个列名/类型/NOT NULL"这类错**不需要**额外断言，它自己会炸。
 * 本文件的断言负责另一半：**数据有没有活下来**。
 */
class MigrationV1ToV2Test {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        InkSpaceDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun theMigrationFromV1ToV2KeepsExistingBooksAndProgress() {
        // 1. 用**真实的 v1 schema** 建库，并用 v1 的列写入一本书 + 一条进度。
        //    这里刻意走裸 SQL 而不是 DAO：DAO 已经是 v2 的形状了，用它写就测不到 v1。
        helper.createDatabase(DB, 1).use { v1 ->
            v1.execSQL(
                "INSERT INTO books (id, title, author, format, filePath, importedAt, lastReadAt) " +
                    "VALUES ('hash-abc', '围城', '钱钟书', 'txt', '/sdcard/Books/w.txt', 10, 99)",
            )
            v1.execSQL(
                "INSERT INTO progress (bookId, blockIndex, charOffset, percent, updatedAt) " +
                    "VALUES ('hash-abc', 137, 42, 0.375, 1700000000123)",
            )
        }

        // 2. 迁移 + Room 自己的 schema 校验。
        helper.runMigrationsAndValidate(DB, 2, true, MIGRATION_1_2).close()

        // 3. 用 v2 的 Room 打开同一个文件，断言数据逐字活着。
        val db = Room.databaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            InkSpaceDatabase::class.java,
            DB,
        ).addMigrations(MIGRATION_1_2).build()

        try {
            runBlocking {
                // 用具名断言而不是 `!!`：`!!` 抛的是**裸 NullPointerException**，读失败消息时
                // 分不出"书丢了"还是"进度丢了"——两者的变异会给出一模一样的红。
                val bookRow = db.bookDao().byId("hash-abc")
                assertNotNull("迁移把 books 里那本书弄丢了（v1 的行没有活过来）", bookRow)
                val book = bookRow!!
                assertEquals("围城", book.title)
                assertEquals("钱钟书", book.author)
                assertEquals(10L, book.importedAt)
                assertEquals(99L, book.lastReadAt)
                // 三个新列必须是**默认值**，而且要与 BookEntity 的 Kotlin 默认值一致。
                assertEquals(0L, book.sizeBytes)
                assertNull(book.coverPath)
                assertNull(book.addedAtSourcePath)

                // ★ 进度的两个分量**逐字未变**。这是整条迁移的目的。
                val progressRow = db.progressDao().byBook("hash-abc")
                assertNotNull(
                    "迁移把 progress 那一行弄丢了 —— M1 验收标准第 6 条在 M2 之后不成立",
                    progressRow,
                )
                val row = progressRow!!
                assertEquals(137, row.blockIndex)
                assertEquals(42, row.charOffset)
                assertEquals(0.375f, row.percent, 0f)
                assertEquals(1_700_000_000_123L, row.updatedAt)

                // 新表建出来了，且可写（迁移里的 CREATE TABLE 真的跑了）。
                db.importFailureDao().upsert(
                    ImportFailureEntity("/sdcard/x.pdf", "x.pdf", "不支持", "UnsupportedFormat", 5L),
                )
                assertEquals(listOf("/sdcard/x.pdf"), db.importFailureDao().all().map { it.sourcePath })
            }
        } finally {
            db.close()
        }
    }

    private companion object {
        const val DB = "migration-v1-v2-test.db"
    }
}
