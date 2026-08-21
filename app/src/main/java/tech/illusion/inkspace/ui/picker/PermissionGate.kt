package tech.illusion.inkspace.ui.picker

import tech.illusion.inkspace.source.StorageAccess

/**
 * 权限门的**状态机**：未授权 → 提示 → 跳系统设置 → 返回复检。**不认识 Compose、不起 Intent。**
 *
 * ## 交互就这四步，用户明确裁决过不要更复杂的引导
 *
 * 「没授权 → 弹提示说需要授权 → 跳转系统设置」。**不做**多步向导、不做权限教育页、
 * 不做"稍后再说"的分支。所以本类只有三个成员：[granted]、[recheck]、[requestGrant]。
 *
 * ## ★ [requestGrant] **不改状态**，这一条是承重的
 *
 * 最容易写出来的错法是"跳了设置就乐观地认为给上了"。那之后 UI 会直接渲染文件浏览器，
 * 而 `Environment.isExternalStorageManager()` 仍是 `false` ⇒ 每个目录都列出**0 项**
 * （`m2-preflight.md` §4 的表：未授权时 `listFiles()` 返回 `0`，而 `exists()`/`canRead()`
 * 照样说 `true`）。用户看到的是一个**空的**选择器，而不是"你还没授权"——
 * 那是本项目反复出现的那一族缺陷：**API 不报错，但答案是错的**。
 *
 * 授权真正发生在**另一个进程**（系统设置）里，本进程唯一能做的事是**回来之后再问一次**。
 * 哨兵：`askingToGrantOpensSettingsAndDoesNotChangeTheStateByItself`。
 *
 * ## 复检的两个触发口，为什么要两个
 *
 * 1. **`ON_RESUME`**（`BookPickerSheet` 里的 `LifecycleEventObserver`）——StoryPico 的做法，
 *    spec §6 明说"返回时自动重检（同 StoryPico 的 `NoPermissionHint`）"。
 * 2. **「我已授予，重新检查」按钮**——不依赖任何生命周期回调。
 *
 * ⚠️ 为什么第 2 个不是冗余：选择器是一个 `BasicSheet`（对话框），它内部走
 * `SpatialDialogDelegate`，**弹层内容不在主 composition 的节点树里**（Task 1 的 P4 就是为此
 * 才要验的）。"跳去系统设置再回来时这个 sheet 所在的 Activity 一定会走 `ON_RESUME`"
 * 是一条**未在设备上验证过的假设**。第 2 个入口的成本是 5 行，而它把一个"待确认的平台行为"
 * 变成"用户可自救"。**哨兵状态：无**（`ON_RESUME` 到底触发不触发只能在头显上人工验，
 * 见 `BookPickerSheet` 的人工核对清单）。
 *
 * ## 它**不**回答"这个文件读得动吗"
 *
 * [granted] 为 `true` 不保证某个具体路径读得动（`/sdcard/Android/data/<别的应用>/` 依旧不可读）。
 * 那个问题只能由一次真实读取尝试回答——`FileSource.probeReadable`（导入侧）与
 * `BookRejection.of` 的第三支（分类侧）。见 [StorageAccess] 自己的 KDoc。
 *
 * @param access 权限探测。`StorageAccess` 背后是一个可注入的 `() -> Boolean`，
 *   所以本类整个可以纯 JVM 测：`StorageAccess { false }`，**不要**调 `StorageAccess.real()`
 *   （那会碰 `android.os.Environment`，在 JVM 上撞 android.jar 的 `RuntimeException("Stub!")`）。
 * @param openSettings 跳系统设置。真实实现（`Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, …)`）
 *   由 UI 侧注入，所以本类不认识 `Intent`，用例里注入一个计数器就能断言"请求了几次"。
 */
class PermissionGate(
    private val access: StorageAccess,
    private val openSettings: () -> Unit,
) {

    /**
     * 当前是否已授权。**每次读都不重新探测**——它是上一次 [recheck]（或构造时那一次）的答案。
     *
     * 为什么不是每次读都探测：UI 会在一次重组里读它好几次，而 `isExternalStorageManager()`
     * 是一次 binder 调用。更重要的是"什么时候重新问"必须是**显式**的一步，
     * 否则"跳设置之后要复检"这条逻辑就没有落点、也测不出来。
     */
    var granted: Boolean = access.granted()
        private set

    /**
     * 再问一次，并返回新答案。`ON_RESUME` 与「我已授予，重新检查」按钮都打到这里。
     *
     * ⚠️ 它必须**真的再问**，不许缓存第一次的答案——那样"去设置里打开再回来"就永远不生效。
     * 哨兵：`theGateAsksTheProbeAgainOnEveryRecheckInsteadOfCachingTheFirstAnswer`
     * （数探测次数）与 `recheckingAfterReturningFromSettingsFlipsToGranted`（探针翻面）。
     */
    fun recheck(): Boolean {
        granted = access.granted()
        return granted
    }

    /**
     * 请求授权：跳系统设置。**不改 [granted]**，理由见类 KDoc 的"★"段。
     *
     * 也**不**自己 `recheck()`：跳转是异步的，此刻用户还没到设置页，
     * 立刻复检只会拿到同一个 `false`，白花一次 binder 调用，还会让人误以为这里已经处理了复检。
     */
    fun requestGrant() {
        openSettings()
    }
}
