package tech.illusion.inkspace

import android.content.Context
import tech.illusion.inkspace.book.TxtParser
import tech.illusion.inkspace.data.InkSpaceDatabase
import tech.illusion.inkspace.data.ProgressRepository

/**
 * 手写依赖装配。不引 Hilt，避免与分叉版 Compose 的注解处理器冲突。
 *
 * [InkSpaceDatabase.get] 自己就是进程级单例（双检锁），所以本类被多构造一次不会开出第二个
 * Room 实例；但 [progressRepository] 会——而它持有那**一格**待写值
 * （`ProgressRepository` 契约第 3 条）。**两个 Repository 实例意味着两格互不可见的待写值**，
 * 一个的 flush 不会落另一个的位置。因此调用方必须把本类当单例用：`AppRoot` 里是
 * `remember(context) { AppGraph(...) }`，键是 application context，组合期内不会重建。
 *
 * @param context 传 application context。这里不自己调 `applicationContext`，是为了让
 *   "谁在决定生命周期"留在调用方；[InkSpaceDatabase.get] 内部仍会取一次。
 */
class AppGraph(context: Context) {
    private val db = InkSpaceDatabase.get(context)
    val progressRepository = ProgressRepository(db.progressDao())
    val txtParser = TxtParser()
}
