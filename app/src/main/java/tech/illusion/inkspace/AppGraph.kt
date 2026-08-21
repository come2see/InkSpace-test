package tech.illusion.inkspace

import android.content.Context
import android.os.Environment
import tech.illusion.inkspace.book.TxtParser
import tech.illusion.inkspace.data.BookRepository
import tech.illusion.inkspace.data.InkSpaceDatabase
import tech.illusion.inkspace.data.ProgressRepository
import tech.illusion.inkspace.import.BookImporter
import tech.illusion.inkspace.import.ImportOutcome
import tech.illusion.inkspace.import.ImportSink
import tech.illusion.inkspace.source.LocalFileSource
import tech.illusion.inkspace.source.SourceEntry
import tech.illusion.inkspace.source.SourcePath
import tech.illusion.inkspace.source.StorageAccess
import tech.illusion.inkspace.ui.library.LibraryTitleOrder
import tech.illusion.inkspace.ui.picker.ROOT_ALL
import tech.illusion.inkspace.ui.picker.ROOT_DOCUMENTS
import tech.illusion.inkspace.ui.picker.ROOT_DOWNLOADS
import tech.illusion.inkspace.ui.picker.SourceEntryOrder
import java.io.File

/**
 * 手写依赖装配。不引 Hilt，避免与分叉版 Compose 的注解处理器冲突。
 *
 * ## ★ 进程级单例，构造器私有（Task 13 改）
 *
 * 早先它是普通类，靠调用方"把它当单例用"（`AppRoot` 里 `remember(context)`）。那条约定
 * **只覆盖了组合期内的重建**，而它要防的东西比那更宽：
 *
 * - [InkSpaceDatabase.get] 自己是进程级单例（双检锁），所以本类被多构造一次不会开出第二个
 *   Room 实例；
 * - **但 [progressRepository] 会** —— 而它持有那**一格**待写值（`ProgressRepository` 契约
 *   第 3 条）。**两个 Repository 实例意味着两格互不可见的待写值**，一个的 flush 不会落另一个
 *   的位置。症状是"进度偶尔丢一段"，没有任何异常。
 * - 组合之外的入口是**真实存在**的：一个 `ImportWorker`（WorkManager，已在
 *   `app/build.gradle.kts` 里备好依赖）或任何 `Service` / `BroadcastReceiver` 都拿不到
 *   `AppRoot` 的那个 `remember`，照着旧写法它会 `AppGraph(context)` 开出第二份。
 *
 * ⇒ 构造器 `private`，唯一入口是 [get]。**"靠调用方记住"换成了构造上的约束**，与
 * `BookRepository.titleOrder` 删掉默认值是同一种手法。
 *
 * ⚠️ 单例意味着它活到进程结束：本类**不许**持有 Activity / View / composition 作用域的东西。
 * 现在的成员全是无状态服务或进程级资源（Room、解析器、比较器），[appContext] 也已经是
 * application context。
 *
 * ## 生产接线的三处取值，写下来因为它们只在这里出现
 *
 * 1. **副本目录 = `filesDir/books`**（内部存储）。**不是** `getExternalFilesDir` ——
 *    那是 M1 的推书目录，`adb` 与用户都能改，而且 `connectedAndroidTest` 收尾会把它整个删掉
 *    （M1 因此丢过全部 10 个语料文件）。见 `BookImporter.destDirOf` 的 KDoc。
 * 2. **[storageGranted] 显式传** `StorageAccess.real()::granted`。`BookImporter` 那个参数的
 *    默认值是 `{ true }`，它会让"未授权"的文件拿到"已授权但读不动"那句话，也就是**说错**。
 *    默认值只是为了不迫使每个既有测试都改一行；生产必须显式传（那条 KDoc 就是这么写的）。
 * 3. **[roots] 与 `defaultBookCategories` 用同一批 rootId**。不一致的后果是
 *    `LocalFileSource.resolve` 抛 `IllegalArgumentException("未知 rootId …")`，被
 *    `BookImporter.importOne` 的兜底记成一条失败卡 —— 一个"点了导入却只多一条看不懂的错误"
 *    的静默失败。所以两处都用 [ROOT_DOWNLOADS] / [ROOT_DOCUMENTS] / [ROOT_ALL] 这三个常量，
 *    没有字面量。
 */
class AppGraph private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val db = InkSpaceDatabase.get(appContext)

    val progressRepository = ProgressRepository(db.progressDao())
    val txtParser = TxtParser()

    /**
     * 书库页的数据源。`titleOrder` 在这里注入 —— 那个参数**没有默认值**（Task 12 删了），
     * 所以这是唯一的注入点，漏掉它是编译错误。
     *
     * `progress` 同理（本轮加的，删除功能要它）：传的是**上面那个进程级唯一的**
     * [progressRepository]，不是新建一个。新建一个会开出第二格待写值 —— 那正是本类
     * KDoc 第二条列的症状，而删除路径要清的恰好是**阅读器在用的那一格**。
     * 见 `ProgressRepository.forget` 的 KDoc。
     */
    val library = BookRepository(
        bookDao = db.bookDao(),
        failureDao = db.importFailureDao(),
        titleOrder = LibraryTitleOrder,
        progress = progressRepository,
    )

    val storageAccess: StorageAccess = StorageAccess.real()

    /**
     * 选择器与导入器共用的源。`roots` 的三个 key 与 `defaultBookCategories` 对齐，见类 KDoc 第 3 条。
     *
     * `getExternalStorageDirectory()` 已被标记 deprecated，但在 `MANAGE_EXTERNAL_STORAGE`
     * 下它就是那块存储的根，而 `Environment.DIRECTORY_*` 只是子目录名的常量。
     * 用 `File(external, DIRECTORY_DOWNLOADS)` 而不是 `getExternalStoragePublicDirectory()`：
     * 后者同样 deprecated，而且多一层 API 去拼同一条路径。
     */
    val fileSource: LocalFileSource = run {
        @Suppress("DEPRECATION")
        val external = Environment.getExternalStorageDirectory()
        LocalFileSource(
            roots = mapOf(
                ROOT_DOWNLOADS to File(external, Environment.DIRECTORY_DOWNLOADS),
                ROOT_DOCUMENTS to File(external, Environment.DIRECTORY_DOCUMENTS),
                ROOT_ALL to external,
            ),
            order = SourceEntryOrder,
        )
    }

    private val importer = BookImporter(
        fileSource = fileSource,
        // 当前只有 TXT 一个解析器。M4 加 EPUB/PDF 时**同时**改这里与
        // `PickerState.DEFAULT_WHITELIST`（后者的 KDoc 写明了这条配对）。
        parsers = listOf(txtParser),
        destDirOf = { File(appContext.filesDir, BOOKS_DIR).also { it.mkdirs() } },
        localFileOf = fileSource::localFile,
        storageGranted = storageAccess::granted,
        isAlreadyImported = { bookId -> db.bookDao().byId(bookId) != null },
    )

    private val sink = ImportSink(db.bookDao(), db.importFailureDao())

    /**
     * 导一个用户刚选中的文件，并把结果落库。**闭环的那一步**：返回之后书库的 `Flow` 会自己
     * 发一次新列表，卡片就出现了 —— 没有任何"刷新"的调用。
     *
     * ### 为什么这里要自己拼一个 [SourceEntry]
     *
     * 选择器交出来的是 [SourcePath]（`PickerState.confirm` 的签名），而 `BookImporter.importOne`
     * 要一个 [SourceEntry]。两者的差是 `name` / `sizeBytes` / `lastModified` 三个字段，而它们
     * 在导入流水线里**只喂给 ① 预判去重**（`wasAlreadySeen`，零 I/O、只省成本不改结论）
     * 与失败卡的显示名。
     *
     * 所以这里用 `localFile(path)` 就地量一次，而**不是**回头 `list(parent)` 找那一项：
     * 后者多一次目录 I/O，换来的只是"这三个字段来自列目录那一刻"——而那个值反而更旧。
     *
     * ⚠️ `length()` / `lastModified()` 在未授权时会说谎（`m2-preflight.md` §4：`isFile` 与
     * `length()` 都返回真值而 `open` 抛 `EACCES`）。这里**不受影响**：可读性由第 ② 步的
     * `probeReadable`（一次真实读取）判定，这三个字段一个都不参与"收不收"。
     */
    suspend fun importOne(path: SourcePath): ImportOutcome {
        val file = fileSource.localFile(path)
        val entry = SourceEntry(
            name = file.name,
            isDirectory = false,
            sizeBytes = file.length(),
            lastModified = file.lastModified(),
            path = path,
        )
        return sink.record(importer.importOne(entry))
    }

    companion object {
        /** 副本目录名。见类 KDoc 第 1 条。 */
        private const val BOOKS_DIR = "books"

        @Volatile private var instance: AppGraph? = null

        /**
         * 进程级唯一的那一份。双检锁，形状与 [InkSpaceDatabase.get] 一致。
         *
         * @param context 传什么都行（内部取 `applicationContext`），但**别传会被泄漏的东西**
         *   ——本类活到进程结束。
         */
        fun get(context: Context): AppGraph =
            instance ?: synchronized(this) {
                instance ?: AppGraph(context).also { instance = it }
            }
    }
}
