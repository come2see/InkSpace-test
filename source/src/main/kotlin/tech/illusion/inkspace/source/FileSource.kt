package tech.illusion.inkspace.source

import java.io.File
import java.io.InputStream

/**
 * 选择器与导入流水线看到的**唯一**数据源抽象。
 *
 * [list] 与 [open] 逐字照 spec §6。另外三点是本模块的决定，理由各自写在方法上。
 *
 * ### 为什么加 [copyTo] 而不是让调用方拿 [open] 自己拷
 * "复制到私有目录"是导入流水线的**固定一步**（spec §6 的流水线图）。M6 的 `SmbFileSource`
 * 很可能有更高效的批量读（SMB2 的 read pipelining），若复制逻辑长在调用方，那份优化就没有
 * 落点。把它放进契约，`LocalFileSource` 的实现只是"最朴素的那种"。
 *
 * ### 为什么加 [probeReadable]（★ 超出 M2 计划 Task 2 的接口清单，是本任务的一处有意偏离）
 * `m2-preflight.md` §7 留了一条待办：「P3 的 `exists()`/`canRead()` 骗人这条，应在 Task 2 里
 * 变成一条**可执行哨兵**（现在只是文档里的一条约束）」。而"可执行"要求有一个**能被测试调用的
 * 判定点** —— 三方法契约里没有这样的点（可读性只能由调用方 catch [open] 的异常隐式得知），
 * 于是那条约束就只能停留在散文层面，这正是 `verification-methodology.md` §4 规则 3 说的
 * 「只有散文的护栏不算护栏」。
 *
 * M6 的 `SmbFileSource` 实现它时**同样必须用真实读取尝试**：SMB 的 `ACCESS_DENIED` 也是
 * 读的时候才回来的。
 *
 * ### ★ P3：`exists()` 与 `canRead()` 会骗人（Task 1 设备实测，`m2-preflight.md` §4）
 * 在 PICO OS 6 上，未授予 `MANAGE_EXTERNAL_STORAGE` 时对 `/sdcard/Download` 下的文件：
 *
 * | | `listFiles()` | `readBytes()` | `exists()` | `canRead()` |
 * |---|---|---|---|---|
 * | 未授权 | `0` | 抛 `FileNotFoundException: EACCES` | **`true`** | **`true`** |
 * | 已授权 | `1` | `43 bytes` | `true` | `true` |
 *
 * ⇒ **任何 [FileSource] 实现都不许用 `exists()` / `canRead()` 作可读性判据。** 那会把
 * "权限没给"表现成"文件在、能读"，直到真正读取时才炸，而且炸在离原因很远的地方。
 * 可读性只能由**真实读取尝试**（[probeReadable]）或 [StorageAccess] 判定。
 * 哨兵：`LocalFileSourceTest.readabilityIsDecidedByARealReadAttemptNotByExistsOrCanRead`
 * 与 `canReadIsNotMentionedAnywhereInTheModuleSource`。
 *
 * ### 排序：判据不在这里，注入口在这里
 * [SourceEntry] 的排序由 `LocalFileSource` 的构造器注入（`Comparator<SourceEntry>`）。
 * 判据本体是 M2 Task 6 的产出，且按 Task 6 的裁决 B 落在 `:book-core`（共享源集
 * `crossPlatformTest` 只看得见 `:book-core` 的 main）。
 *
 * **★ 墓碑（Task 6 裁决 A，提前记在这里因为注入口在这里）**：排序判据定为
 * `lowercase(Locale.ROOT)` + **码位序**，明确**不用** `java.text.Collator`。
 * 理由是被规则逼出来的，不是审美：Android 的 `Collator` 走 ICU、JVM 走 JDK 自己的实现
 * ⇒ 中文/日文排序几乎必然不同，而本项目的规则是「凡平台口径敏感处，哨兵必须双平台、同输入、
 * 同期望值」（`verification-methodology.md` §2 第 8 条）—— 那条要求本身就把 `Collator` 排除了。
 * **代价**：中文按码位排（≈ Unicode 顺序），用户在"排序：书名"下看到的是「一、丁、阿」
 * 而不是拼音序。若 M5 真要拼音序，正确做法是**自带一份拼音表**（应用自己的数据，两平台同结果），
 * **不是**换成 `Collator`。
 */
interface FileSource {

    /**
     * 列一层。**不递归**，也不抛"目录不存在"——见 `LocalFileSource.list` 的 KDoc。
     * 返回的顺序是最终顺序（实现已排好），调用方不要再排一次。
     */
    suspend fun list(path: SourcePath): List<SourceEntry>

    /** 打开读流。调用方负责 `close`。不可读时抛 `IOException`（本地是 `FileNotFoundException: EACCES`）。 */
    suspend fun open(path: SourcePath): InputStream

    /**
     * 复制到 [dest]，返回**实际写入的字节数**。
     *
     * 返回字节数而不是 `Unit`，是为了让调用方能拿到一个可断言的绝对值
     * （`verification-methodology.md` §2 第 7 条：只钉"两边相等"的断言对"两边同向一起错"零鉴别力）。
     *
     * ### ★ M6 墓碑：本方法在导入流水线里的**位置**是一次裁决，不是随便定的
     *
     * spec §6 的流水线是「复制 → sniff → parseMeta」，也就是**先复制、后判断**。
     * M2 的 `BookImporter` 有意改成「sniff → parseMeta（含 32MiB 守卫）→ **本方法** →
     * contentHash」，即**先判断、后复制**。理由是 spec 那个顺序会让一个 33 MiB 的超限文件
     * 先落一份完整副本再报错，而 `BookParser.parseMeta` 那道守卫的存在意义正是"导入阶段就该
     * 失败"（`book-core-contracts.md` §5.2 第 3 条）。
     *
     * **这个改动的隐含前提是"源可以直接寻址"** —— [LocalFileSource] 读的是 `java.io.File`，
     * 所以 `sniff` / `parseMeta` 能在**源文件**上跑。spec 那个顺序的前提相反：SAF `content://`
     * 与 SMB 的源"不可寻址、必须先落地"。
     *
     * ⚠️ **M6 加 `SmbFileSource` 时这个顺序必须重新裁决**：SMB 上"只读前 4096 字节"是一次
     * 独立的网络往返，可能反而不如整体下载一次划算。那时正确的做法是让导入器**按数据源分流**
     * （可寻址的先判断、不可寻址的先落地再判断），而不是把两边都改成同一个顺序。
     *
     * 类型上已经拦了一道：`sniff` / `parseMeta` 需要一个 `java.io.File`，而这个能力只由
     * [LocalFileSource.localFile] 提供、**不在本接口上**，所以 `SmbFileSource` 无法悄悄沿用
     * 现在这个顺序——它会在编译期撞上这条缺口。
     */
    suspend fun copyTo(path: SourcePath, dest: File): Long

    /**
     * 这个路径**真的**读得动吗。判据必须是一次真实读取尝试，见接口 KDoc 的 P3 段。
     *
     * 返回 `false` 的两种情形（本方法**不区分**它们，区分是 Task 3 `BookRejection` 的事）：
     * 不存在、以及存在但没权限。
     */
    suspend fun probeReadable(path: SourcePath): Boolean
}

/**
 * 列目录得到的一项。**不含 `java.io.File`** —— 否则 M6 的 `SmbFileSource` 无处安放。
 *
 * @param path 这一项自己的 [SourcePath]，好让调用方无需再拼一次（拼路径是出错点）。
 */
data class SourceEntry(
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModified: Long,
    val path: SourcePath,
)
