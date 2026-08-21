package tech.illusion.inkspace.ui.picker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.illusion.inkspace.source.StorageAccess

/**
 * [PermissionGate] 的状态机：**未授权 → 提示 → 跳设置 → 返回复检**，纯 JVM。
 *
 * 四步各自的可测性：
 *
 * | 步 | 怎么测 |
 * | --- | --- |
 * | 未授权 | [theGateStartsDeniedWhenTheProbeSaysNo]（注入 `StorageAccess { false }`） |
 * | 提示 | **只能人工验**（说明屏渲染成什么样），instrumented 只能验"哪一支被组合了" —— `BookPickerDispatchTest` 的 PD1/PD2 |
 * | 跳设置 | [askingToGrantOpensSettingsAndDoesNotChangeTheStateByItself]（注入计数器代替 `Intent`） |
 * | 返回复检 | [recheckingAfterReturningFromSettingsFlipsToGranted] + 反向对照 + 计数条 |
 *
 * ⚠️ **`StorageAccess.real()` 一次都不许在这里调**：它碰 `android.os.Environment`，
 * 在纯 JVM 上会撞 android.jar 的 `RuntimeException("Stub!")`。那正是 `StorageAccess`
 * 把探测做成可注入 `() -> Boolean` 的理由（见它自己的 KDoc）。
 */
class PermissionGateTest {

    /** 可翻面的探针，兼计数器。 */
    private class Probe(var granted: Boolean) {
        var probes = 0
        val access = StorageAccess { probes++; granted }
    }

    private fun gate(probe: Probe, onSettings: () -> Unit = {}) =
        PermissionGate(access = probe.access, openSettings = onSettings)

    // ── 第一步：未授权 ─────────────────────────────────────────────────────────

    /**
     * 构造时就问一次，答案原样反映出来。
     *
     * 两个方向都断：只断 `false` 那一格的话，一个"恒返回 false"的实现也全绿。
     */
    @Test
    fun theGateStartsDeniedWhenTheProbeSaysNo() {
        assertFalse("探针说没给 ⇒ 门必须是关的", gate(Probe(granted = false)).granted)
        assertTrue("反向对照：探针说给了 ⇒ 门必须是开的", gate(Probe(granted = true)).granted)
    }

    // ── 第三步：★ 跳设置**不改状态** ──────────────────────────────────────────

    /**
     * ★ **跳系统设置只是跳，它不许把 [PermissionGate.granted] 乐观地改成 `true`。**
     *
     * 这是本文件最要紧的一条。乐观翻面的症状很难看出来：UI 会直接渲染文件浏览器，
     * 而权限其实还没给 ⇒ 每个目录列出 **0 项**（`m2-preflight.md` §4：未授权时
     * `listFiles()` 返回 `0`，而 `exists()`/`canRead()` 照样说 `true`）。用户看到的是一个
     * **空的**选择器，而不是"你还没授权"——本项目反复出现的那一族：
     * **API 不报错，但答案是错的**。
     *
     * 授权发生在**另一个进程**里，本进程唯一能做的是回来之后再问一次。
     *
     * 变异对照：在 [PermissionGate.requestGrant] 里加一句 `granted = true` ⇒ 本条红，
     * 失败消息「跳设置不得把状态乐观地改成已授权」。
     * ⚠️ 顺带断言**探测次数没变**：若 `requestGrant` 偷偷 `recheck()` 一次，`probes` 会变成 2 ⇒ 红。
     * 那也是要挡的——此刻用户还没到设置页，那次复检必然拿到同一个 `false`，白花一次 binder 调用。
     */
    @Test
    fun askingToGrantOpensSettingsAndDoesNotChangeTheStateByItself() {
        val probe = Probe(granted = false)
        var settingsOpened = 0
        val subject = gate(probe) { settingsOpened++ }
        assertEquals("夹具前提：构造时问过一次", 1, probe.probes)

        subject.requestGrant()

        assertEquals("必须真的把用户送去系统设置，恰好一次", 1, settingsOpened)
        assertFalse("跳设置不得把状态乐观地改成已授权", subject.granted)
        assertEquals("requestGrant 不该顺手复检——此刻用户还没到设置页", 1, probe.probes)
    }

    // ── 第四步：返回复检 ──────────────────────────────────────────────────────

    /**
     * 从设置回来（`ON_RESUME` 或那个「我已授予，重新检查」按钮）⇒ 再问一次 ⇒ 翻面。
     *
     * 变异对照：把 [PermissionGate.recheck] 改成 `return granted`（不再问）⇒ 本条红。
     */
    @Test
    fun recheckingAfterReturningFromSettingsFlipsToGranted() {
        val probe = Probe(granted = false)
        val subject = gate(probe)
        assertFalse(subject.granted)

        // 用户在系统设置里打开了开关（另一个进程干的事，这里用探针翻面代表）。
        probe.granted = true
        val after = subject.recheck()

        assertTrue("recheck 的返回值必须是新答案", after)
        assertTrue("granted 也必须跟着更新", subject.granted)
    }

    /**
     * **反向对照**：还是没给 ⇒ 复检必须仍然说没给。
     *
     * 少了这一格，上一条可以被一个"`recheck()` 永远返回 true"的实现骗过去。
     */
    @Test
    fun recheckingWhileStillDeniedStaysDenied() {
        val probe = Probe(granted = false)
        val subject = gate(probe)

        assertFalse("复检不得凭空放行", subject.recheck())
        assertFalse(subject.granted)

        // 而且**能往回翻**：权限被撤销之后复检必须能变回 false。
        // ⚠️ 这一句原先没有 message，M6 的变异对照里它红成一条裸的 `AssertionError`
        // ——"红了但看不出为什么"。补上（`verification-methodology.md` 的口径：
        // 红的时候要把原因说清楚，那才是多一条红的价值所在）。
        probe.granted = true
        assertTrue("中间那一格：给上权限之后复检必须能翻成 true，否则下一句的对照无意义", subject.recheck())
        probe.granted = false
        assertFalse("权限被撤销之后复检必须能翻回来", subject.recheck())
    }

    /**
     * ★ **每次 [PermissionGate.recheck] 都必须真的再问一次探针，不许缓存第一次的答案。**
     *
     * 断的是**绝对次数**而不是"至少一次"：缓存的实现下 `probes` 会停在 1，
     * 而"至少一次"对它是绿的（构造时那一次就满足了）。
     *
     * 变异对照：在 `recheck` 里加一个 `if (granted) return true` 的快路径 ⇒
     * 第二次 `recheck` 不再探测 ⇒ 计数变成 3 而不是 4 ⇒ 红。
     */
    @Test
    fun theGateAsksTheProbeAgainOnEveryRecheckInsteadOfCachingTheFirstAnswer() {
        val probe = Probe(granted = true)
        val subject = gate(probe)
        assertEquals("构造时 1 次", 1, probe.probes)

        subject.recheck()
        subject.recheck()
        subject.recheck()

        assertEquals("构造 1 次 + 三次 recheck = 4 次探测，一次不多一次不少", 4, probe.probes)
    }

    /**
     * [PermissionGate.granted] 是个**属性读**，不该每读一次就探测一次。
     *
     * 理由是成本与可测性两条：UI 一次重组会读它好几次，而
     * `Environment.isExternalStorageManager()` 是一次 binder 调用；更重要的是
     * "什么时候重新问"必须是**显式**的一步，否则"跳设置之后要复检"这条逻辑没有落点、
     * 也测不出来（正是上一条在钉的东西）。
     *
     * 变异对照：把 `granted` 改成 `get() = access.granted()` ⇒ 计数变成 4 ⇒ 红。
     */
    @Test
    fun readingTheFlagDoesNotProbe() {
        val probe = Probe(granted = false)
        val subject = gate(probe)

        repeat(3) { subject.granted }

        assertEquals("只有构造时那一次", 1, probe.probes)
    }
}
