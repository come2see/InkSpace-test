package tech.illusion.inkspace.ui.reader

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首次提示那一位的存取与极性。
 *
 * "这一位真的跨进程重启存活"**只能人工验**（见 [SharedPreferencesReaderHintStore] 的 KDoc）。
 * 这里钉住的是它下面这几件在纯 JVM 下就能钉的事：极性、键名、以及**用 `commit()` 而不是
 * `apply()`**。
 */
class ReaderHintStoreTest {

    /**
     * ★ 从没看过提示的人**会**看到它。
     *
     * [shouldShowTapHint] 少一个 `!` 就变成"只对已经看过的人显示"——对新用户永远不出现。
     * 这条断言与下一条一起把极性两个方向都钉死。
     */
    @Test
    fun aReaderWhoHasNeverSeenTheHintGetsIt() {
        assertTrue(
            "没看过的人必须看到提示——极性写反的表现是新用户永远看不到它",
            shouldShowTapHint(FakeHintStore(shown = false)),
        )
    }

    /** 看过的人不再看到。 */
    @Test
    fun aReaderWhoAlreadySawTheHintDoesNotGetItAgain() {
        assertFalse(
            "看过的人不该再看到——极性写反的表现是老用户每次进阅读页都被挡一层",
            shouldShowTapHint(FakeHintStore(shown = true)),
        )
    }

    /** 记一次之后极性翻面，且再记一次是幂等的。 */
    @Test
    fun markingTheHintShownFlipsItOnceAndStays() {
        val store = FakeHintStore(shown = false)
        store.markTapHintShown()
        assertFalse("记过一次之后就不该再显示", shouldShowTapHint(store))
        store.markTapHintShown()
        assertFalse("再记一次必须是幂等的", shouldShowTapHint(store))
    }

    /**
     * 生产实现读写的是约定的那个键，默认 `false`（也就是"没看过 ⇒ 要显示"）。
     *
     * ⚠️ 这里**写死字面量** `"reader_tap_hint_shown"`，不引用
     * `SharedPreferencesReaderHintStore.KEY_TAP_HINT_SHOWN`。第一版就是引用常量的，
     * 而变异对照证明那样**一点鉴别力都没有**：改掉常量的取值，红集是**空的**。
     * 键名是一条**跨版本的兼容契约**——改了它，已经看过提示的老用户升级后会再被挡一次。
     * 契约必须由字面量钉住。
     */
    @Test
    fun theProductionStoreReadsAndWritesTheAgreedKey() {
        val prefs = FakePrefs()
        val store = SharedPreferencesReaderHintStore(prefs)
        assertFalse("没写过时必须默认 false，否则新用户看不到提示", store.tapHintShown())
        store.markTapHintShown()
        assertEquals(
            "键名是跨版本兼容契约，改了它老用户会再被挡一次",
            mapOf("reader_tap_hint_shown" to true),
            prefs.values,
        )
        assertTrue(store.tapHintShown())
    }

    /**
     * ★ 用 `commit()` 落盘，不是 `apply()`。
     *
     * 遮罩被点掉之后最可能紧接发生的事是用户摘头显——进程被杀。`apply()` 异步落盘，
     * 那一刻可能还没写下去，下次进阅读页提示会再来一次。把实现改成 `apply()` 即变红。
     */
    @Test
    fun theBitIsFlushedSynchronouslySoKillingTheProcessCannotLoseIt() {
        val prefs = FakePrefs()
        SharedPreferencesReaderHintStore(prefs).markTapHintShown()
        assertEquals("必须同步 commit 一次", 1, prefs.commits)
        assertEquals("不许走异步 apply", 0, prefs.applies)
    }
}

/** [ReaderHintStore] 的假件。 */
private class FakeHintStore(private var shown: Boolean) : ReaderHintStore {
    override fun tapHintShown(): Boolean = shown
    override fun markTapHintShown() {
        shown = true
    }
}

/**
 * `SharedPreferences` 的假件：只支持 `getBoolean`/`putBoolean`，并记下 `commit`/`apply` 次数。
 *
 * 为什么能在纯 JVM 里实现它：`SharedPreferences` 是个**接口**，android.jar 的 "Stub!"
 * 只在调用真实实现的方法体时抛。实现接口本身没有运行时代价。
 * 其余方法一律 `TODO()`——本类要是被用到那些方法上，应该立刻炸而不是悄悄返回默认值。
 */
private class FakePrefs : SharedPreferences {

    val values = mutableMapOf<String, Boolean>()
    var commits = 0
    var applies = 0

    override fun getBoolean(key: String?, defValue: Boolean): Boolean =
        values[key] ?: defValue

    override fun edit(): SharedPreferences.Editor = FakeEditor()

    private inner class FakeEditor : SharedPreferences.Editor {
        private val pending = mutableMapOf<String, Boolean>()

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
            pending[key!!] = value
            return this
        }

        override fun commit(): Boolean {
            values.putAll(pending)
            commits++
            return true
        }

        override fun apply() {
            values.putAll(pending)
            applies++
        }

        override fun putString(key: String?, value: String?) = TODO("未使用")
        override fun putStringSet(key: String?, values: MutableSet<String>?) = TODO("未使用")
        override fun putInt(key: String?, value: Int) = TODO("未使用")
        override fun putLong(key: String?, value: Long) = TODO("未使用")
        override fun putFloat(key: String?, value: Float) = TODO("未使用")
        override fun remove(key: String?) = TODO("未使用")
        override fun clear() = TODO("未使用")
    }

    override fun getAll(): MutableMap<String, *> = TODO("未使用")
    override fun getString(key: String?, defValue: String?) = TODO("未使用")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?) = TODO("未使用")
    override fun getInt(key: String?, defValue: Int) = TODO("未使用")
    override fun getLong(key: String?, defValue: Long) = TODO("未使用")
    override fun getFloat(key: String?, defValue: Float) = TODO("未使用")
    override fun contains(key: String?) = TODO("未使用")
    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = TODO("未使用")

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = TODO("未使用")
}
