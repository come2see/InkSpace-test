package tech.illusion.inkspace.ui.reader

import android.content.Context
import android.content.SharedPreferences

/**
 * "首次进入阅读页的热区提示遮罩放过了没有"这一位状态的存取。
 *
 * ## 为什么是一个接口而不是直接用 `SharedPreferences`
 *
 * `SharedPreferences` 是 `android.content` 里的接口，在纯 JVM 下调它会撞 android.jar 的
 * `RuntimeException("Stub!")`（与 `PermissionGate` 不许直接调 `StorageAccess.real()` 是同一
 * 件事）。而"遮罩该不该显示"是要用纯 JVM 用例钉住的判定之一，所以读写这一位必须能替换。
 *
 * 实现只有两个：[SharedPreferencesReaderHintStore]（生产）与用例里的假件。
 */
interface ReaderHintStore {

    /** 热区提示是否**已经**给过了。`true` ⇒ 不再显示遮罩。 */
    fun tapHintShown(): Boolean

    /** 记下"已经给过了"。**必须立即持久化**，理由见 [SharedPreferencesReaderHintStore]。 */
    fun markTapHintShown()
}

/**
 * 遮罩这一次进入阅读页该不该显示。
 *
 * 只是一次取反，抽出来的理由是**极性写反是静默的**：`store.tapHintShown()` 少一个 `!`，
 * 遮罩就只对**已经看过**的人显示——也就是对新用户永远不出现，而对老用户每次都出现。
 * 两种表现都不像"逻辑写反了"，更像"这个功能没做"或"没存上"，排查方向会整个跑偏。
 * 留在 composable 里就只能戴头显发现它。
 *
 * 哨兵：`aReaderWhoHasNeverSeenTheHintGetsIt`。
 */
fun shouldShowTapHint(store: ReaderHintStore): Boolean = !store.tapHintShown()

/**
 * `SharedPreferences` 实现。**整个安装期只显示一次**由这一位保证。
 *
 * ## "整个安装期一次"的确切含义与边界
 *
 * `SharedPreferences` 落在应用私有目录（`/data/data/<pkg>/shared_prefs/`）里。所以：
 *
 * - 杀进程、重启头显、升级应用 ⇒ 这一位**保留**，遮罩不再出现。这就是"整个安装期一次"。
 * - **卸载重装、或用户清除应用数据 ⇒ 这一位没了，遮罩会再出现一次。** 这是刻意接受的：
 *   清了数据的用户连书库都空了，等于第一次用，再给一次提示是对的。
 * - 走系统备份恢复到新设备 ⇒ 取决于 `backup_rules.xml`（本项目未显式排除 prefs，
 *   所以大概率会被恢复 ⇒ 不再显示）。**未在设备上验证。**
 *
 * ## 为什么是 `commit()` 而不是 `apply()`
 *
 * `apply()` 异步落盘。遮罩被点掉之后紧接着最可能发生的事就是用户摘头显——进程被杀。
 * 若那一刻还没落盘，下次进阅读页遮罩会再来一次。这一位一辈子只写一次，同步写的那几毫秒
 * 换掉"提示重复出现"这个可见缺陷是值得的。
 *
 * ⚠️ `commit()` 做的是磁盘 I/O。这里在主线程上调它，因为它一辈子只发生一次、
 * 而且是在一次用户点击的响应里（那一帧本来也要做别的事）。**不要**把这个模式复制到会
 * 反复写的地方去。
 *
 * ## 哨兵状态
 *
 * "这一位真的跨进程重启存活"**只能人工验**（纯 JVM 下 `SharedPreferences` 是 stub，
 * instrumented 下也需要真的杀进程再起）。纯 JVM 用例钉住的是**判定**——给定这一位是
 * `true`/`false`，遮罩显不显示、点击消不消费。见 `ReaderInputTest` 与 `ReaderHintStoreTest`。
 */
class SharedPreferencesReaderHintStore(private val prefs: SharedPreferences) : ReaderHintStore {

    override fun tapHintShown(): Boolean = prefs.getBoolean(KEY_TAP_HINT_SHOWN, false)

    override fun markTapHintShown() {
        prefs.edit().putBoolean(KEY_TAP_HINT_SHOWN, true).commit()
    }

    companion object {
        /** prefs 文件名。阅读页的一次性引导都归这里，将来加"长按选区提示"不用再开一个文件。 */
        const val PREFS_NAME: String = "inkspace_reader_hints"

        /** 那一位的键名。 */
        const val KEY_TAP_HINT_SHOWN: String = "reader_tap_hint_shown"

        /** 生产入口。 */
        fun of(context: Context): SharedPreferencesReaderHintStore =
            SharedPreferencesReaderHintStore(
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            )
    }
}
