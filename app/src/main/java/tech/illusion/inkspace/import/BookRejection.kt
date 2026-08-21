package tech.illusion.inkspace.import

import tech.illusion.inkspace.BlankBookFileException
import tech.illusion.inkspace.BookFileMissingException
import tech.illusion.inkspace.BookFileUnreadableException
import tech.illusion.inkspace.EmptyBookFileException
import tech.illusion.inkspace.book.BookParser
import tech.illusion.inkspace.book.BookTooLargeException
import tech.illusion.inkspace.book.UnsupportedBookFormatException
import java.io.File
import java.io.IOException

/**
 * 「`sniff` 说了不收，那**为什么**不收」的**单一来源**。导入路径与打开路径共用这一份判据。
 *
 * ### 为什么它必须是单一来源（这不是洁癖，是一个已经发生过的 bug）
 *
 * `book-core-contracts.md` §5.1 的调用方契约：`sniff` 因**三个互不相关的成因**返回同一个
 * `false`——**不是常规文件** / **零字节** / **内容不像文本**——而 `Boolean` 携带不了"为什么"。
 * 把它直接映射成"格式不支持"，点开一本刚被 `rm` 掉的书的用户会看到"内容不像文字"，
 * 那是**说错**，不只是不够具体。这就是 `de389cd` 修掉的 bug。
 *
 * M2 的导入通道天然要在**导入侧**再做一次同样的分类。若两边各写一份，§5.1 那句
 * 「两处判据会各自漂移」就会实现，而且**没有任何东西会让它变红**——它是同一个已修 bug 的
 * 第二次发生，只是换了个位置。所以判据抽到这里，两条路径都委托过来：
 *
 * - 打开路径：`AppNavigator.whyItCannotBeOpened` → 转发到 [of]（那个 private 方法只做转发，
 *   `AppNavigator` 的表面积因此没有变化）。
 * - 导入路径：`BookImporter`（Task 4）在遍历候选解析器、全部说"不是我的格式"之后调 [of]。
 *
 * ### 为什么三个异常类留在 `:app`，而这个分类器也留在 `:app`
 *
 * [BookFileMissingException] 的 KDoc 已经论证过：「这不是解析器对格式的裁定，而是导航层对
 * '我这次要打开的那个 `File` 还在不在'的裁定」。抽取**不动摇**这条论证，只是把"导航层"
 * 放宽成"**调用方层**"——`BookParser` 拿到的就是一个 `File`，"这个 `File` 从哪来、还在不在"
 * 始终是调用方的问题，而导入通道与导航一样是调用方、一样住在 `:app`。所以类不搬、判据也不搬；
 * 搬到 `:book-core` 反而会让 `BookParser` 的契约多出一类它不该负责的东西。
 *
 * ### 每个分支都是关于这个文件**独立为真**的事实，不是对 `sniff` 判据的镜像
 *
 * 这是本对象与"前置闸"写法的关键差别，也是**抽取后必须保住**的性质：`!file.isFile` 与
 * `length() == 0L` 在这里被**重新求值**，成立才用。所以即使 `sniff` 的判据将来改了，
 * 那两个**正分支**也说不出假话；最坏的退化是某个新的"非内容"拒收原因落到 `else` 上、
 * 被说成"内容不像文字"，也就是**不够具体**，而不是**说错**。
 *
 * ⚠️ 这条性质的适用范围是「**被 `sniff` 拒收的文件**」。故意反着用（把一个 `sniff` 会放行的
 * 文件传进来）时 `else` 分支给出的答案没有意义——它不崩、不返回 null，但也不为真。
 * 由 `theClassifierIsNotAMirrorOfSniffAndReEvaluatesEachFact` 钉住"不崩"这一半。
 *
 * ### 残余耦合（明知，本轮不修）
 *
 * `else` 分支等价于断言"`sniff` 剩下的那个 `false` 只可能是内容不像文本"。这**建立在约定上，
 * 编译期或构造上排除不了**：要排除只能把 `sniff` 改成三态返回，那要动 `book-core` 的公开契约，
 * 收益不抵成本。退而由哨兵
 * `the sniff gate cannot tell these three apart - hence open classifies first`
 * （在 `AppNavigatorTest`，带一个 `true` 的反向对照，所以它不是空的）把这个重复钉成可执行文档
 * ——它断言这三种输入 `sniff` 全都返回 `false`，也就是"闸门自己分不出来，所以调用方必须分"。
 * 姊妹条 `theSniffGateCannotTellTheseThreeApartButTheClassifierCan` 在 `BookRejectionTest`，
 * 钉住互补的那一半：分类器**确实**把这三者分成三个**互不相同**的类。
 *
 * ⚠️ **谁将来给 `sniff` 加第四个"非内容"的拒收原因（不可读、权限不足……），请同时在那两条
 * 用例里补一行、在 [of] 里补一个分支。**（这句原先挂在 `AppNavigator.whyItCannotBeOpened`
 * 上。判定搬到这里之后它必须跟着搬，否则它会指向一个已经不做判定的函数。）
 *
 * **这句话已经被兑现过一次**（M2 Task 11，审查项）：那第四个原因是「**不可读**」，
 * 分支是 [of] 里的 `!readsAtLeastOneByte`，类是 [BookFileUnreadableException]，
 * 补的那两条用例是 `BookRejectionTest.theSniffGateCannotTellTheseThreeApartButTheClassifierCan`
 * （`distinct().size` 由 3 改成 4）与 `AppNavigatorTest` 的 R5 期望表（多一行）。
 * ⚠️ 但注意那条用例里**只有三格能问 `sniff`**：第四格的 `sniff` **抛异常而不是返回 `false`**
 * （`TxtParser.sniff` 内部 `readBytesUpTo` 直通 `EACCES`）。这不是笔误，正是
 * `BookImporter` 第 ② 步（`probeReadable` 前置）与 `AppNavigator.open` 里那个
 * `catch (io: IOException)` 存在的**全部理由**。
 *
 * ### 分类是可扩展的，不要记成"恰好三类"；而且**三个投放点，别混成一处**
 *
 * | 投放点 | 判据在哪 | 类 |
 * | --- | --- | --- |
 * | `sniff` **之后**（或 `sniff` **抛 IO 异常**时） | [of]（重新求值文件事实） | [BookFileMissingException] / [EmptyBookFileException] / [BookFileUnreadableException] / [UnsupportedBookFormatException] |
 * | `parseMeta` / `parse` **之内** | `TxtParser.requireWithinSizeLimit` | [BookTooLargeException] |
 * | `parse` **之后** | `AppNavigator.open` 里 `if (book.blocks.isEmpty()) throw …` | [BlankBookFileException] |
 *
 * **[of] 不得为 [BlankBookFileException] 加第四个分支。** 那一类的判据是
 * `parse().blocks.isEmpty()`，本对象拿不到 `parse` 的产物；把它塞进来只能靠自己再解一遍全文，
 * 那是把 `parseMeta`（快路径）与 `parse`（慢路径）的分工推倒。见下面那条 KNOWN LIMITATION。
 *
 * ---
 *
 * ## 导入期**可达**的拒收类是五类；`spec §5` 那五类里只有一类已实现
 *
 * ⚠️ **"五类"里那第五类是 M2 Task 11 加的 [BookFileUnreadableException]。**
 * 下面若有段落仍写"四类"，指的是 Task 4 那一刻的状态，已由本段更正——
 * 完整清单见 [Failed.reasonClass][tech.illusion.inkspace.import.ImportOutcome.Failed.reasonClass]。
 *
 * 这份对照表存在的理由：`spec §5「解析失败分类」`列的五类与 M1 实现的那组异常类**不是同一组**，
 * 而且两组**只在一个成员上重合**。把它们记成一组会导致两种错误——以为 spec 的五类已经实现了，
 * 或者以为异常类的数量就是 spec 要求的数量。
 *
 * **spec §5 的五类 → 当前实现**
 *
 * | spec §5 分类 | 当前状态 | 判据在哪 |
 * | --- | --- | --- |
 * | 格式不支持 | ✅ **已实现**，唯一重合的一类 | `sniff` 返回 `false` → [of] 的 `else` → [UnsupportedBookFormatException] |
 * | DRM 保护 | ❌ 未实现 | 判据是 EPUB 的 `META-INF/encryption.xml`（spec §5 EPUB 段），而 EPUB 解析器排期 M4 |
 * | 文件损坏 | ❌ 未实现，且**对 TXT 无从判定** | TXT 没有"损坏"的概念：任何字节序列都能解码（不可解码字节 → U+FFFD）。这一类要等 EPUB/PDF 那种有结构可校验的格式 |
 * | 需要密码 | ❌ 未实现 | 加密 PDF，排期 M4 |
 * | 编码无法识别 | ❌ 未实现，且当前**结构上不可达** | `CharsetDetector.detect` 从不失败：空输入 / 探测器给不出名字 / `Charset.forName` 抛 / 探测成 US-ASCII，四条路径**全部回退 UTF-8**（见其实现与 `book-core-contracts.md` §4）。要有这一类，得先让 `detect` 能返回"不知道" |
 *
 * **反向：M1/M2 实现的那组类 → spec §5**
 *
 * | 异常类 | 对得上 spec §5 的哪一类 |
 * | --- | --- |
 * | [UnsupportedBookFormatException] | 「格式不支持」 |
 * | [BookTooLargeException] | **无对应**。它不是"解析失败"而是**收编策略**（"是文本、但这一版读不下"），见 `book-core-contracts.md` §5.2 |
 * | [BookFileMissingException] | **无对应**。spec §5 讲的是"解析失败"；文件还在不在是调用方层的事 |
 * | [BookFileUnreadableException] | **无对应**，同上——"读不动"是权限/环境的事，不是格式的事 |
 * | [EmptyBookFileException] | **无对应**，同上 |
 * | [BlankBookFileException] | **无对应**，同上 |
 *
 * ---
 *
 * ## ⚠️ KNOWN LIMITATION：[BlankBookFileException] 在**导入期检测不到**
 *
 * **这是本轮明知接受的一条边界，不是待修的 bug，也不要顺手把它修掉。**
 *
 * 导入期可达的恰是五类：[BookFileMissingException] / [EmptyBookFileException] /
 * [BookFileUnreadableException] / [UnsupportedBookFormatException]（四者经 [of]）+
 * [BookTooLargeException]（由 `parseMeta` 的大小守卫抛）。**[BlankBookFileException] 抓不到**：
 *
 * - [BlankBookFileException] 的判据是 `parse().blocks.isEmpty()`；
 * - 而**导入只跑 `parseMeta`**（块流落盘缓存排期 M5，M2 的导入不跑 `parse`——见本计划
 *   「M2 相对 spec 的有意简化」那张表）；
 * - `parseMeta` 只做大小守卫 + 读头部 4096 字节探编码，**对只含空白字符的文件不抛**。
 *
 * 于是一个**只含空白字符**（换行 / 空格 / 制表符任意组合）的 `.txt` 会被**导入成功**，
 * 在书库里变成一张卡片；用户点开它才会撞上 `AppNavigator.open` 里 `parse` 之后那道闸，
 * 拿到"这个文件里没有可读的文字"。也就是：**一张永远打不开的卡片**。
 *
 * ### 这明知违反了一句既有论断的精神，写出来而不是放过
 *
 * `book-core-contracts.md` §5.2 第 3 条（同一句话也写在 [BookParser.parseMeta] 的 KDoc 里）说：
 * 「如果 `parse` 会拒收这本书，导入阶段就该失败，而不是让书库里多出一张**永远打不开的卡片**」
 * ——`BookParser.parseMeta` 的 `@throws` 把它写成「书库里多一张永远打不开的卡片，比当场报错更糟」。
 * 空白文件这一支**正是**它描述的形状：`parse` 之后会被拒，而导入阶段放行了。
 * （⚠️ 那句话的出处是 `book-core-contracts.md` §5.2 与 `BookParser.parseMeta` 的 KDoc，
 * **不是** spec §5.2——spec 那一节讲的是 PDF 双轨，别照错的出处去查。）
 *
 * ### 为什么本轮仍然不修
 *
 * 三条候选修法，每一条都比这条边界贵：
 *
 * 1. **让导入也跑 `parse`**——推倒 `parseMeta`（快路径，读 4096 字节）与 `parse`（慢路径，读全文）
 *    的分工。一次导入 10 本就变成 10 次全文解析，而 M5 才有块流落盘能让这份工作不白做。
 * 2. **给 `parseMeta` 加"解出来有没有字"的判据**——那要求 `parseMeta` 读全文，等价于第 1 条。
 * 3. **给 `sniff` / `looksLikeText` 加判据**——那条判据的方向已被**两次裁掉**
 *    （`book-core-contracts.md` §5.4）；而且 `sniff` 只看前 4096 字节，
 *    "整份解出来还剩不剩内容"它看不见。
 *
 * ⚠️ **动这条边界会牵动 `parseMeta` / `parse` 的分工，那是一次架构决定，不是一个补丁。**
 * 用户可见的代价被压到"卡片打不开时错误文案是具体的（'没有可读的文字'）而不是'打开失败'"。
 *
 * 由 `KNOWN LIMITATION - a whitespace only file imports fine and can never be opened` 钉成
 * 可执行文档：**谁将来修掉它，那条用例会变红，那时请连同这段注释一起改，而不是把断言调宽松。**
 *
 * @see BookParser.sniff `false` 为什么必须留成 `Boolean`
 */
object BookRejection {

    /**
     * `sniff` 拒收之后，回答"为什么"。返回的异常自带面向用户的中文 `message`，可直接展示。
     *
     * **调用约定**：只在 `sniff`（导入路径：**所有**候选解析器的 `sniff`）都说 `false` 之后调用。
     * 分类**必须在 `sniff` 之后**，不是之前——放在之前就成了复制 `sniff` 的前置条件，
     * `sniff` 哪天改了第一行，那道前置闸就静默过期，那正是本对象要修的形状
     * （另外它还会打红 `AppNavigatorTest` 里那几条**不落盘**的时序用例：那些用例的 `File`
     * 只当"名字 + 身份"用，前置闸会去摸磁盘）。
     *
     * 判据顺序承重：`!isFile` 必须排在 `length() == 0L` 之前——一个不存在的文件
     * `length()` 也返回 `0`，反过来排会把"文件不在了"说成"这个文件是空的（0 字节）"。
     *
     * ### 第三分支（不可读）为什么排在这个位置、判据为什么必须是真实读取
     *
     * 它必须排在前两条**之后**：前两条问的是"这个文件在不在 / 有没有字节"，那是比"读得动吗"
     * 更基本的事实；一个真的 0 字节文件说"这个文件是空的"是**真话**，没必要升级成"读不到"。
     * 它必须排在 `else` **之前**：`else` 那句"内容不像文字"对一个只是没权限的文件是**假话**。
     *
     * 判据只能是 [readsAtLeastOneByte] 那次**真实读取**。不许用 `canRead()` / `exists()`
     * ——`m2-preflight.md` §4 的设备实测：未授权时它们**都返回 `true`**。
     * 这也是为什么本对象自己再读一次，而不是接受调用方传进来的"我刚探过它读不动"：
     * 那会让本对象退化成"复制调用方前置条件"的形状，正是类 KDoc 里
     * 「每个分支都是关于这个文件**独立为真**的事实」那条性质要排除的东西。
     * 代价是 `BookImporter` 的 ② 与本分支各读一个字节（两次 `open`），那是一次 `open` 的成本。
     *
     * @param storageGranted `MANAGE_EXTERNAL_STORAGE` 给了吗。**只用于挑文案的哪一支**
     *   （见 [BookFileUnreadableException] 的表），不参与"收不收"的判定。
     *
     *   默认 `{ true }` 的理由是**打开路径**：`AppNavigator.open` 读的是应用自己目录下的书
     *   （M1 的 `getExternalFilesDir`、M2 之后的 `filesDir`），那些路径**从不需要**
     *   `MANAGE_EXTERNAL_STORAGE`，所以"已授权"在那一侧字面为真。
     *   ⚠️ **导入路径必须显式传**（`BookImporter` 的同名构造参数）——它读的是用户挑的任意路径，
     *   默认值在那里会挑错文案。
     */
    fun of(file: File, storageGranted: () -> Boolean = { true }): IOException = when {
        !file.isFile -> BookFileMissingException(file.name)
        file.length() == 0L -> EmptyBookFileException(file.name)
        !readsAtLeastOneByte(file) ->
            BookFileUnreadableException(file.name, storagePermissionMissing = !storageGranted())
        else -> UnsupportedBookFormatException(file.name)
    }

    /**
     * 一次真实读取尝试：读**一个字节**就够。
     *
     * `EACCES` 在 `FileInputStream` 的构造期就抛，权限问题不需要读完整个文件
     * （与 `LocalFileSource.probeReadable` 同一口径、同一理由）。
     *
     * 读回 `-1`（空文件）**算可读**——但这条分支实际到不了那里，因为
     * `length() == 0L` 已经在上一格把 0 字节文件领走了。留着这个语义是为了让本函数
     * 单独看也说得通。
     */
    private fun readsAtLeastOneByte(file: File): Boolean =
        try {
            file.inputStream().use { it.read() }
            true
        } catch (unreadable: IOException) {
            false
        }
}
