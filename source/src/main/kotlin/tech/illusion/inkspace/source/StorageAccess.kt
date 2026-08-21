package tech.illusion.inkspace.source

import android.os.Environment

/**
 * `MANAGE_EXTERNAL_STORAGE` 是否已授予。**本模块唯一碰 [Environment] 的地方。**
 *
 * 背后是一个可注入的 `() -> Boolean`，所以上层（权限门、选择器空态、导入前的拒收分类）
 * 全都能在纯 JVM 下确定性地测，不需要设备也不需要 Robolectric。
 *
 * ### 为什么没有 `Build.VERSION.SDK_INT >= R` 的分支
 * [Environment.isExternalStorageManager] 是 API 30（R）加的，在更低的 SDK 上没有意义。
 * StoryPico 里那个版本分支在本项目**可以删掉，依据是 `minSdk = 35`**（见
 * `app/build.gradle.kts` 与 `source/build.gradle.kts` 的 `defaultConfig`）。
 *
 * ⚠️ **依据写下来是承重的**：这个删除的正确性完全挂在 minSdk 上。将来若有人把 minSdk 降到
 * 30 以下，这里会**静默**返回一个无意义的答案（`NoSuchMethodError` 或恒 false），
 * 而不是编译失败。降 minSdk 时必须回头看这一条。
 *
 * ### 它不替代 [FileSource.probeReadable]
 * `granted() == true` 不保证某个具体路径读得动（路径可能根本不存在，或落在别的应用的
 * `Android/data/` 下）。反过来 `granted() == false` 时**几乎**什么都读不动，但 P3 那张表说明
 * `exists()`/`canRead()` 在这种状态下照样返回 `true` —— 所以"这个文件能不能读"永远由
 * [FileSource.probeReadable] 的真实读取尝试回答，[StorageAccess] 只回答"要不要先去要权限"。
 */
class StorageAccess(private val probe: () -> Boolean) {

    fun granted(): Boolean = probe()

    companion object {
        /**
         * 真实实现。**只在有 Android 运行时的地方调用** —— 纯 JVM 单测里请直接
         * `StorageAccess { false }`，否则会撞上 android.jar 的 `RuntimeException("Stub!")`。
         */
        fun real(): StorageAccess = StorageAccess { Environment.isExternalStorageManager() }
    }
}
