# InkSpace 持久化层与构建工程事实

> **本文的定位。** M0+M1 的任务报告在 `.superpowers/sdd/2026-08-19-inkspace-m0-m1-reading-loop/`，
> 该目录被 `.gitignore` 覆盖（`*`），且流程要求终审通过后整体删除。本文把 `:data` 模块的
> **持久化契约**与三个 Android 模块的**构建事实**蒸馏成 committed 知识。
>
> **分工（不要在本文里找方法论）：**
> - 「如何证明两个修复各自必要」这个**手法**（2^N 隔离矩阵、失败签名、绝对数值不可外推）
>   归 `verification-methodology.md` §7；本文只写**机理、代码形态、以及那些数字本身**。
> - `Anchor` / `BookIndex.globalOffset` / `Page.endAnchor` 的**上游不变量**归
>   `book-core-contracts.md` §1、§8.4；本文只写它们在**持久化侧的推论**。
> - 设备侧验收命令与模拟器故障处置归 `device-pipeline.md`。
> - 阅读器 UI 与 `AppRoot` 的接线归 `android-layout-and-reader-ui.md`。
>
> **行号会随后续提交漂移，一切引用以符号名为准。**

---

## 0. 一句话总览

| 主题 | 结论 |
|---|---|
| 进度坐标 | 存 `blockIndex` + `charOffset` 两个分量；**从不存页码，也不存 `globalOffset`** |
| 存哪个锚点 | 必须是 `Page.startAnchor`；`endAnchor` 是**排他**语义，存它会"退一页" |
| `flush()` 的竞态 | **两个，互相独立**：A = 快照读必须在锁内；B = 清空必须是 CAS。缺任一条都不为 0 |
| `pending` | **单槽，不按 bookId 分桶** ⇒ 换书前必须 `await flush()` |
| `:data` 变异实验 | 测试 classpath 走 **jar**，陈旧 jar 让变异**检测不到**（两个不同的 Gradle 任务，见 §5.1） |
| `-Xjdk-release=11` | 唯一有效探针是 `java.util.HexFormat`；另两个探针一个无鉴别力、一个是**单向验证陷阱** |
| fork Compose | 包名相同、group 不同 ⇒ androidx 原版**必须** exclude；但 `androidx.compose.foundation.*` / `ui.*` 的 **import 是正常且必需的** |

---

## 1. 进度持久化的坐标契约

### 1.1 存两个分量，不存页码

`ProgressEntity`（`data/src/main/kotlin/tech/illusion/inkspace/data/ProgressEntity.kt`）：

```kotlin
@Entity(tableName = "progress")
data class ProgressEntity(
    @PrimaryKey val bookId: String,
    val blockIndex: Int,
    val charOffset: Int,
    val percent: Float,
    val updatedAt: Long,
)
```

**为什么不存页码**：页码依赖视口尺寸与排版参数（字号、行距、段间距）。换字号、换设备、
甚至同设备上窗口尺寸变一次，同一个页码就指向完全不同的文字。`Anchor` 是全应用唯一的
位置坐标系（见 `book-core-contracts.md` §1），持久化只应该存它。

**为什么也不存 `BookIndex.globalOffset`**（理由与页码不同，是**更硬**的一条）：
`globalOffset` 是**多对一**的 —— 在每一个块边界上，"前块末尾"与"后块开头"映射到**同一个整数**，
而 `Anchor.compareTo` 认为前者**严格小于**后者。存单一整数会把这个区分抹掉，读回来落在哪一侧
**不可判定**。`blockIndex` + `charOffset` 两个分量是 `Anchor` 的**无损**表示。

依据：Task 9 实现者读 `book-core/src/main/kotlin/.../BookIndex.kt` 的 KDoc 与 `globalOffset`
实现（`prefix[bi] + co`）确认；多对一这条的完整论证在 `book-core-contracts.md` §1.1。

> `globalOffset` **唯一允许**的用途是算阅读百分比。见 §1.4。

### 1.2 必须存 `startAnchor`，不能存 `endAnchor`

`Page.endAnchor` 是**排他**（不含）语义：跨块时它等于 `Anchor(b, len_b)`，**严格小于**下一页的
`Anchor(b + 1, 0)`。于是用惯用的 `pages.indexOfLast { it.startAnchor <= anchor }` 定位就会落到
**上一页**，用户症状是"重开 App 退了一页"。

所以 `ProgressRepository.record` 的调用契约第 1 条是：**传进来的必须是当前页的
`Page.startAnchor`**。`ProgressRepository` 自己**无法**检查这一点 —— 它拿到的只是一个 `Anchor`。

> 排他语义本身的论证见 `book-core-contracts.md` §8.4；这里只记持久化侧的推论。
> **本任务未新写测试验证这条** —— 它是 `:book-core` 的性质，由 Task 7 钉住。

### 1.3 两条 record 禁令：持久化侧看不见，必须在调用方做

下面两种情况都**不得**调用 `record`。**两者各自独立成立**（是"或"，不是"且"），
命中任一条就必须跳过本次 record。两者的用户症状相同：重开 App 回到全书开头。

- **(2a) 页面列表退化时** —— `pages.size == 1 && pages[0].lines.isEmpty()`。这种单空页
  "不代表任何位置"，它的 `startAnchor` 退化成 `Anchor.START`。Compose 首帧 0×0 视口走的
  就是这条路径。`coerceAtLeast(0)` 这类兜底对它**完全无效**（它给出貌似合法的 0，不是 -1）。
- **(2b) `restore()` 尚未完成时** —— **这一条不被 (2a) 覆盖**。调用方的当前锚点字段初值就是
  `Anchor.START`；若一次带着**合法**视口的重排（`onLayoutChanged` → `repaginate` → `publish`）
  先于 `restore()` 到达，页面列表**不退化**、(2a) 的守卫放行，record 下去的却是那个尚未被
  还原覆盖的 `Anchor.START`。两个触发源（`LaunchedEffect { restore() }` 与布局回调）
  **互不排序**，所以这不是理论情形。

> **措辞史（保留）**：审查原文写的是"`restore()` 完成前 **且** 页面列表退化时，都不得 record"。
> Task 9 实现者按**或**（两条独立）落地，理由：写成"且"会把 (2b) 削成 (2a) 的子集，
> 而 (2b) 的要害恰恰是**页面列表不退化**时也会中招。实现者读 Task 10 简报确认了这条路径
> 真实存在（`private var anchor: Anchor = Anchor.START` + `LaunchedEffect(vm) { vm.restore() }`
> + `onLayoutChanged` → `repaginate()` → `publish()` → `record`）。

**为什么本仓库两条都不做检查**：`ProgressRepository` 拿到的只是一个 `Anchor`，
既分不出这个 `Anchor(0, 0)` 是真的书首还是退化页，也不知道调用方还原到哪一步了。
**判断必须在还能看见页面列表与还原状态的地方做。**

### 1.4 `percent` 是只写的；`load` 只读数据库

- **`percent` 在 M1 是只写的。** `record` 收下它并存进 `progress.percent`，但本仓库**没有任何
  读出它的接口**（`load` 只还 `Anchor`）。要显示百分比就自己用 `BookIndex.globalOffset` 换算
  —— 那是 `globalOffset` **唯一允许**的用途；要读存量值则直接用 `ProgressDao.byBook`。
- **`load` 只读数据库，不看待写值。** `record` 之后不 `flush` 就 `load`，拿到的是**旧值**。
  当前调用序列（启动时 load 一次 → 之后只 record/flush）不会踩到；但书架若要显示"上次读到哪"，
  必须先 `flush`。

### 1.5 `flush` 不吞异常，但**保留待写值**

数据库出错原样抛给调用方，**待写值保留**，所以下一次 `flush` 仍能把同一个位置落盘 ——
数据库临时故障不会丢阅读位置。由 `a failed flush keeps pending so the next flush still persists it`
钉住（变异 M10 吞异常、M11 在 upsert 前清空，各恰好红这一条）。

> 这条的**调用方推论**：定时 flush 循环必须自己 `runCatching`，否则一次瞬时故障会终止整个
> `LaunchedEffect`、让定时落盘**永久停摆**。Task 11 已按此接线。

### 1.6 `bookId` 是文件内容哈希 —— 全链路上测试最薄的一环

`BookEntity.id` 与 `ProgressEntity.bookId` 的定义是**文件内容的流式 SHA-256**
（`File.contentHash()`，64 KiB 缓冲，位于 `:app` 的 `AppNavigator.kt`）。
"内容而非文件名"是刻意的：改名不丢进度，同内容不同名共享进度。

**它一度是整条进度链上唯一没有测试的环节**：所有 `AppNavigatorTest` 都把 `bookIdOf` 换成
文件名注入，**没有任何一条会走到 `contentHash()`**。它写错的后果是"每本书的进度都对不上"
**且不报错**（`ProgressEntity` 的主键就是它）。加固轮补了 `ContentHashTest`（4 条，
期望值全部由 `python3 -c "hashlib.sha256(...)"` 外部计算，不是"跑一遍看输出再写回去"）：
已知 30 字节文件、200000 字节（3 次满 64 KiB + 1 次 3392 字节短读，专钉缓冲区复用）、
空文件、以及"同内容不同名 → 同 id / 同名不同内容 → 不同 id"。

**顺序约束**（加固轮 H-4）：`bookIdOf(file)` 必须在 `parser.parse(file)` **之后**调用，
让 `parse` 的 32 MiB 大小守卫先跑 —— 否则会对一个必然被拒的超限文件白算 33 MiB 的 SHA-256
（64 KiB 流式不会 OOM，但有可见延迟）。哨兵：`anOversizedFileIsRejectedWithoutHashingIt`
（变异 M6 把哈希挪回 parse 之前 → 恰好红这一条：`超限文件不得被哈希 expected:<[]> but was:<[巨著.txt]>`）
＋反向对照 `aBookWithinTheLimitIsHashedExactlyOnce`（M7 干脆不哈希 → 红 6 条）。
`File.contentHash()` 的 KDoc 明写"本函数没有、也不应该有自己的大小上限 —— 身份计算不该猜多大算太大"。

### 1.7 `BookDao.all()` 的排序契约

```sql
SELECT * FROM books ORDER BY lastReadAt DESC, importedAt DESC
```

三件事同时成立：读过的排在没读过的前面（SQLite `DESC` 把 `NULL` 放最后）、读过的按
`lastReadAt` 倒序、没读过的按 `importedAt` 倒序（第二排序键真生效）。
由 instrumented 用例 `allBooksOrderReadFirstThenNewestImportWithNullsLast` 钉住。

**一处如实标注的鉴别力缺口**：变异 I6（丢掉第二排序键）只能影响**并列组内部**，
而并列顺序在 SQL 里是**未指定**的。实测 SQLite 按插入/rowid 顺序给出
`[never-read-old, never-read-new]`（夹具刻意让 `never-read-old` 先入表），于是转红。
**这是"实测如此"，不是标准保证** —— 换 SQLite 版本或加索引可能不再红。
按复审意见保留原形并如实标注，未改写用例。

> **夹具鉴别余量的一课**：初版取值让"读过的两本"拥有**最小**的 `importedAt`，于是
> `ORDER BY importedAt ASC` 的错排序在**前两位仍然蒙对**，只错末尾两位。
> 改成"读过的两本反而拥有**最大** `importedAt`"后，任何只靠 `importedAt` 的排序从
> **第 0 位**就错。

### 1.8 Room 层的选择

| 选择 | 依据 |
|---|---|
| `@PrimaryKey val bookId` + `OnConflictStrategy.REPLACE` | 一次阅读会话里 `flush` 要跑很多次、全都命中同一个 `bookId`。**承重**：变异 I2 换成 `ABORT` → 第二次写同一本书直接抛 `SQLiteConstraintException: UNIQUE constraint failed: progress.bookId (code 1555 SQLITE_CONSTRAINT_PRIMARYKEY)` |
| `exportSchema = false` | version 1、无迁移需求；否则 KSP 会持续报 `Schema export directory was not provided` |
| 单例 `InkSpaceDatabase.get()` 用双检 `@Volatile` + `synchronized` | 标准形态，无争议 |
| DAO 方法全 `suspend` | 配合 `room-ktx`；`flush` 本身是 suspend |

**为什么必须有 instrumented 层**：`@Entity` 到列的映射、Float/Int/Long 的类型转换、
`@PrimaryKey` 的 REPLACE 冲突策略、KSP 生成的 `_Impl` 是否与 `@Database` 声明自洽，
**都只在真实运行时暴露**，而 M1 的验收标准"退出重进位置不丢"正好压在这一层上。
`FakeProgressDao.byBook` 用 `writes.lastOrNull { … }` 只是对 REPLACE 的**近似**
（不会抛约束错误），I2 实测证实两者不等价。

---

## 2. `ProgressRepository.flush()` 的两个独立竞态

**这是本层最贵的一条知识。** 完整代码见
`data/src/main/kotlin/tech/illusion/inkspace/data/ProgressRepository.kt`（`flush` 与 `pending`
的 KDoc 已把机理写在源码里；本节补齐发现过程与数字）。

### 2.0 先说清楚为什么会有"待写值"

翻页可能每秒发生数次，每次都写盘既浪费又拖慢翻页。所以 `record` 只更新内存待写值，
由调用方在定时器与离开阅读器时调用 `flush` 落盘 —— 摘下头显直接断电也最多丢一个 flush 周期。
写入上限：**每个 flush 周期至多 1 行，最坏两个周期写 2 行**。

### 2.1 发现过程：审查说是"探针噪声"，其实是第二个竞态

审查发现了竞态 A 并给出修法（把快照读移入锁内），附的数据是"读移入锁内 0–1/20000，
残余是探针噪声"。Task 9 实现者按"上游措辞不因为是上游给的就免于验证"自搭同构探针
（`TempRaceProbe`，临时文件，已删除），**第一次跑"读在锁内"这一档是 54/20000，不是 0–1**。

修复后本该不可能 ⇒ 说明判据被污染了或还有别的成因。实现者**没有下结论**，
而是把每次失败的**写入序列**打出来分类 —— 立刻分成两种签名：

| 失败签名 | 含义 | 竞态 |
|---|---|---|
| `[新, 旧]` | 先写了新值、又被旧值盖回去 | **A**（快照在锁外读，持旧快照者后拿到锁） |
| `[旧]`（只有一次写） | 新值**从未被写过** | **B**（"比较—清空"非原子，新值被抹掉） |

**⇒ 那 88/20000 的残余不是探针噪声，是真 bug。这一条修正了审查的结论。**

> 这是"分类失败签名，而不是只看失败率"这个手法的**来源实例**。手法本身见
> `verification-methodology.md` §7 可迁移条第 2 条。

### 2.2 竞态 A：快照读必须**在锁内**

```kotlin
suspend fun flush() {
    mutex.withLock {
        val snapshot = pending.get() ?: return   // ← 必须在这里读，不能在 withLock 之前
        dao.upsert(...)
        pending.compareAndSet(snapshot, null)
    }
}
```

**机理**：把读放到 `withLock` **之前**会开一个提交乱序窗口 ——

1. 协程 A 读到旧快照；
2. A 在**拿到锁之前**被抢占；
3. 期间协程 B 读到新快照、拿锁、写入，并因 `pending == 快照` 把 `pending` **清空**；
4. A 再拿到锁，把**旧**锚点覆盖回去 —— 而此时 `pending` 已是 null，**谁都补不回来**。

⇒ 阅读位置**不可恢复地**退回旧值。

**关键认识**：字段的可见性（无论 `@Volatile` 还是 `AtomicReference`）**管不了**
"读快照—取锁"这一整段的原子性。读移入锁内后，取到锁的那一刻才读,
于是**最后写入的一定是最新的待写值**。

**哨兵**：`a flush waiting for the lock reads pending at acquisition time`（确定性、每次必红）。
构造方式：借 `FakeProgressDao.gate` 制造可控挂起点 ——

1. `record(S1)`；
2. 第一个 flush 拿到锁后挂在 `dao.upsert` 里；
3. 第二个 flush 卡在 `mutex.lock()` 上；
4. **此时** `record(S2)`；
5. 放行。等锁的那个 flush 必须写 **S2**。

判据 `dao.writes == [S1, S2]`。读在锁外时它是 `[S1, S1]`。
M9 实测：**这一条每次必红**，失败信息 `expected:<[(5, 0), (6, 12)]> but was:<[(5, 0), (5, 0)]>`。
（⚠️ 早先这里写的是"**恰好只有**这一条转红"——那与 §7.1 的 M9 那格自相矛盾：那里记的红集是
**2 条**，压力网也会跟着红约 50%。按本轮约定改成"红集里有它、且它是确定性的那一条"；
不要用排他量词。）
三条前置断言（第一个 flush 挂住、第二个还活着、都还没写）保证时序真的成立；
M8（改坏 gate 让它不挂起）实测这些守卫是活的。

**它抓不到什么（如实说明）**：它钉住的是"读发生在取锁之后"这个**机制**。它**不复现**
上面那个不可恢复场景（新值已提交且 `pending` 已清空、旧值再盖回去）—— 那需要真正的多线程抢占。
在单线程 `StandardTestDispatcher` 上构造不出"先读、后拿锁"的顺序，因为
`kotlinx.coroutines.Mutex` **无 barging**：复审查了 kotlinx 1.9.0 源码
（`Mutex.kt:56/:100`、`Semaphore.kt:242` —— 有等待者时直接交给队首、`tryAcquire` 仅在许可为正时成功）
以证实这一点，**没有采信实现者"是 FIFO 公平锁"这个断言**。

### 2.3 竞态 B：清空必须是 **CAS**，不是"比较—清空"

`flush` 收尾处有**两件事，别当成一件**：

**(1) 条件本身不是防御性冗余。** `dao.upsert` 是 suspend 的，本协程在它内部挂起的窗口里
`record` 可以进来把待写值换成新值（`record` **不取 mutex**）。无条件清空会把那次新值一起丢掉，
下一次 flush 看到 null 直接 return，**用户最后翻的几页永久不落盘**。
由 `a record arriving while flush is in flight survives to the next flush` 钉住。
实测红集（`4cd0021` 复算的 M1）：**三条** ——
`a record arriving while flush is in flight survives to the next flush`、
`a flush waiting for the lock reads pending at acquisition time`、以及统计压力网（920/2000 轮）。
⚠️ **早先这里写的是"恰好只有那一条转红（首轮矩阵 M1）"，已推翻**：那是 `548c2b4` 的数，
后两条用例在 `7d36143` / `cc9ecc8` 才加进来，**排他量词从此静默变假**。结论（这个条件承重）不变、
证据反而更强；假的只有"恰好只有一条"。成因分析见 §7.1 的 ⚠️ 与
`verification-methodology.md` §4「第四种形态」。

**(2) `if (pending == snapshot) pending = null` 这个写法本身有第二个竞态**，与"读要在锁内"
**互相独立**：它是一次**读—改—写**，`record` 可以正好插在"比较通过"与"执行清空"之间，
于是刚记录的新值被这次清空**抹掉** —— 待写值变 null，**没人会重试**，那个位置永久丢失。

`compareAndSet` 把两步合成一条原子指令：`record` 要么在它之前（比较失败，保留新值），
要么在它之后（新值仍在），**没有中间态**。

### 2.4 CAS 的**无 ABA 不变量**（为什么这里 CAS 是安全的）

`compareAndSet` 的正确性依赖"**同一个 `Pending` 引用只会被 set 进去一次**"。
当前 `record` 每次都 `Pending(...)` **新建对象**，所以引用天然唯一，**不存在 ABA**。

> **不变量（写给未来的修改者）：`record` 必须每次新分配一个 `Pending`。**

破坏它会引出**两类后果，严重程度不同，别混为一谈**（这个拆分本身是复审要求的精确化，
原措辞把两者都记成"位置静默丢失"，对后者**归类过重**）：

| 破坏方式 | 后果 | 严重程度 |
|---|---|---|
| **对象池 / 复用同一个可变实例** | 池化实例被改写字段后又交回来，`pending === snapshot` 仍成立 ⇒ CAS **误判成功**，清空的是一个**已经装着新位置**的待写值。没人会重试，**位置静默丢失** | **真正危险的那一支** |
| **`intern` / 不可变实例缓存** | 不可变 `Pending` 被 intern 意味着"回到 A"的状态与 A **逐字段相同**，所以 CAS 误判成功清掉的待写值，其位置与刚写进库的**完全一致**；真正丢的只是一次 `updatedAt` 刷新。效果等于**退回被 CAS 有意放弃的结构相等语义** | **回归，不是数据损坏** |

两支的**处置相同且都充分**：改用带版本号的快照（例如 `Pending` 里加单调递增 seq）或换成加锁路径。
**不要只是把对象复用加上去。**

### 2.5 顺带的语义变化：引用相等 vs 结构相等

`@Volatile var` → `AtomicReference` 是为了拿到 `compareAndSet`，这带来一个**刻意接受**的语义变化：

- `compareAndSet` 按**引用**相等比较；
- 原先的 `pending == snapshot` 是 `Pending` 作为 data class 的**结构**相等。

于是 flush 在途时收到一次**逐字段相同**的 `record`，现在**不再**被当作"已写过"而丢弃 ——
待写值保留，下一次 flush 会再写一遍（位置相同，只刷新 `updatedAt`）。
**方向是更保守的：宁可多写一次，不冒丢 record 的风险。** 写入上限不变。
（这也顺手消掉了上一轮记为"已接受"的 `updatedAt` 不刷新那条。）

**未改单格设计** —— 仍然只有一格、不按 bookId 分桶（见 §3）。
`return` 在 `withLock` 内是非局部返回，`withLock` 是 `inline` 且 `finally { unlock() }`，
锁会正常释放。

### 2.6 隔离矩阵：数字与写入序列签名

判据："两个并发 flush 中间穿插 record，**补一次收尾 flush 后最终值仍是旧值**"。
各 **20000** 次。`+yield` = 在对应窗口里插一个 `yield()` 人为加宽。
签名里 `1` = 旧锚点的 blockIndex，`2` = 新锚点的。

```
PROBE V1 read-in-lock,   plain-clear         stale=88/20000    signatures={[1]=88}
PROBE V2 read-out-lock,  plain-clear         stale=42/20000    signatures={[1]=13, [2, 1]=29}
PROBE V3 read-out-lock,  plain-clear, +yield stale=386/20000   signatures={[2, 1]=386}
PROBE V4 read-in-lock,   CAS-clear           stale=0/20000     signatures={}
PROBE V5 read-out-lock,  CAS-clear,   +yield stale=353/20000   signatures={[2, 1]=353}
PROBE V6 read-in-lock,   plain-clear, +yield stale=1565/20000  signatures={[1]=1565}
```

| 读位置 | 清空方式 | 加宽 | 陈旧率 | 签名 | 判读 |
|---|---|---|---:|---|---|
| 锁内 | 非原子 | — | 88/20000 | `[旧]` | 只剩竞态 B（**上一轮审查判为"探针噪声"的那一档**） |
| 锁外 | 非原子 | — | 42/20000 | 两者都有 | |
| 锁外 | 非原子 | `+yield` | 386/20000 | `[新, 旧]` | 竞态 A 加宽 |
| **锁内** | **CAS** | — | **0/20000** | — | **本实现** |
| 锁外 | CAS | `+yield` | 353/20000 | `[新, 旧]` | **CAS 挡不住 A** |
| 锁内 | 非原子 | `+yield` | 1565/20000 | `[旧]` | **锁内读挡不住 B；CAS 是 B 的唯一解** |

**⇒ 两条修复各挡一个竞态，缺一不可；只有"锁内读 + CAS"是 0。**
即审查那条修复**必要但不充分**。

> **⚠️ 这张表只主张"哪一格是 0"，不要引用它的绝对量级。** 陈旧率取决于机器核数、调度与
> 探针本身（探针的假 DAO 里有 `yield()`，与真实 Room I/O **不同构**）。
> 复审用**独立自写的同构探针**复现时：锁内 CAS = 0、锁外 CAS `+yield` = 37、
> 锁内非原子 `+yield` = 6046、真实实现 0/20000；它自己那档"锁内非原子"测到 **138/20000**，
> 签名全 `[旧]` 且尾随 flush 无写入 → **独立证实上一轮审查把真 bug 判成了探针噪声**。
> 各格量级与实现者差 **1.5~4 倍**，`+yield` 两档（V5/V6）的**相对大小甚至反了**。
> 唯一稳定复现的结论是"锁内读 + CAS = 0，缺任一条不为 0"。

### 2.7 现实可达性（读代码确认，非推测）

**按 M1 计划接线时两个窗口都打不开**：`record` 在 `ReaderViewModel.publish()` 里、
`flush` 在 Task 11 的 `LaunchedEffect` 与 `LifecycleEventObserver` 里，**都在 Main 单线程上**，
`record` 与 flush 的读/清之间没有挂起点。

**一旦有人把 flush 挪到 `Dispatchers.IO`** —— 对数据库写入是**极自然**的动作 ——
两个窗口**同时**打开。这句已写进 KDoc。

### 2.8 哨兵覆盖表：谁守什么、谁**不**守什么

| 竞态 / 性质 | 守它的用例 | 类型 | 诚实说明 |
|---|---|---|---|
| A（机制：读在取锁之后） | `a flush waiting for the lock reads pending at acquisition time` | **确定性，每次必红** | 不复现 A 的不可恢复终局 |
| A（不可恢复终局） | 无常规哨兵 | 仅加宽窗口的统计实验 | 需真实多线程抢占，测不稳 |
| B（原版写法整体） | `no concurrent record is lost by the compare and clear -- statistical stress net` | **统计性回归网** | 会**假绿**；见下 |
| "条件要不要判" | `a record arriving while flush is in flight survives to the next flush` | 确定性 | 验的是条件，**不是**原子性 |
| "要不要清" | `second flush without a new record does not write again` | 确定性 | |
| 失败保留待写值 | `a failed flush keeps pending so the next flush still persists it` | 确定性 | |

**关于统计压力网（`:data` 唯一守 CAS 原子性的网），三条必须一起记住：**

1. **它没有假红模式，但那是两条修复共同的产物，不是 CAS 单独的。** 构造性论证有两环：
   ① 记录者按程序顺序写完最后一个锚点才结束，所以 join 之后 `pending` 只可能是最新锚点、
   或已被 CAS 成功清空（CAS 成功 ⇒ 刚写进库的就是它比较的那个值）；
   ② **且其后没有任何 flush 能写进更旧的值** —— 这一环靠的是**读在锁内**（读写同处一个临界区
   ⇒ 写入顺序必然等于读取顺序）。第 2 环若断（读移回锁外），"无假红"这个性质本身就不再成立
   —— 这也正好解释了为什么 M9 会让本用例转红。**别把"无假红"记成 CAS 的功劳。**
   实证：实现者本机正确实现下连续 **20 次全绿**；复审独立验到 **32/32**
   （20 次常态 + 12 次在 12 个 CPU 忙循环下，单轮从 200 ms 拉到约 430 ms）。

2. **它真的会假绿。** 实现者本轮重跑 M13 时先拿到一次 **0/11（假绿）** ——
   当时机器上正跑着模拟器与 instrumented 测试，load average 84–135。
   等负载降下来后连跑 5 次：`3/2000`、`2/2000`、`1/2000`（余量只有 1 轮）、`2/2000`、
   **`0/11 failed`（又一次漏抓）**。
   累计（上一轮 8 次 + 本轮 6 次）：**14 次运行 12 次转红，约 86%，命中 0–5 轮 / 2000**。
   > **上一轮 KDoc 里"本机 8 次运行 8 次转红"是乐观采样，已更正。** 实现者的自评：
   > "上一轮我刚因为复审的『M9 3/3 绿』是采样假象而推翻它，结果自己在同一个位置犯了同类错误。"
   > 成因推断（机器越忙、命中越少 ⇒ CPU 竞争压掉真并行、两个 flush 协程更多地顺序执行）
   > **只有相关性证据，未做受控实验验证**，KDoc 里照此措辞标注。
   对回归网而言假绿是**良性**失败，假红才有害 —— 所以接受它。

3. **它守的是"修复前的原版写法整体"，不是"原子性"单项。**
   | 变异体 | 实现者本机 | 复审（12 核另一台机） |
   |---|---|---|
   | 回退到原版写法（**结构相等 + 非原子**，`if (pending.get() == snapshot) pending.set(null)`） | 14 次 12 红（86%），0–5 轮 / 2000 | 10/10 红，6–10 轮 / 2000 |
   | **只回退原子性、保留引用相等**（`if (pending.get() === snapshot) pending.set(null)`） | **14 次运行只有 1 次转红**，且那次只命中 **1 轮 / 2000**（12 核，测时 load average ≈ **235**） | **8 次里只有 2 次转红**，每次仅丢 1 轮 / 2000 |

   ⇒ **这张网对"只回退原子性"这一项，在实现者本机上多数运行是假绿的**（14 次里 13 次绿）。
   这比第 2 条那种"忙的时候会漏抓"**严重得多**（源码注释里早先的措辞是"单核 runner 上可能假绿"，
   `4cd0021` 已改）：那里说的是 86% 命中率的良性抖动，
   这里是**约 7% 命中率**——把它当"原子性还在"的证据，等于把一次抛硬币当证明。
   两台机器的口径一致（都只丢 1 轮 / 2000），差的是**命中频率**；`4cd0021` 已把这条余量写进
   `ProgressRepository.flush` 的注释旁边。
   > ⚠️ **不要把这两格读成"余量 2/2000 与 2/2000 轮"。** 最终审查者曾这样转述复审那一格，
   > 那是**对"8 次运行里 2 次红、每次 1 轮 / 2000"的误读**——`2` 是运行次数，不是轮数。
   > 本文（含蒸馏时）从未采纳那个读法，别在下一轮把它引进来。

   典型失败签名 `final=1 expected=4 writes=1` —— 只写了一次、写的是最旧锚点，正是竞态 B 的 `[旧]` 签名。

   **倍数差的成因**（复审分析、实现者核对 fixture 确认）：`record(anchors.first())` 在循环外
   先记过一次、记录者随后又记同一锚点，于是存在一对**逐字段相同但引用不同**的 `Pending`；
   **结构相等把"比较通过"的机会从"记录者尚未启动"（极窄）扩大到"记录者停在 #1 与 #2 之间"
   （一个真实的调度停留点）。**

   > **⇒ 将来若要重构 `flush` 的原子性，不要以为这张网在守着它。**

4. **它顺带也盖到竞态 A，但不可靠，别拿它当 A 的哨兵。** 实测（读移回锁外、CAS 保留）：
   实现者本机 **13 次运行 8 次转红**；复审在 12 核机上 **15/15 全红**。
   **理由不是"概率低"，而是它对 A 的检测是"终局巧合"而非机制针对**：读在锁外时 A 恰好留下
   与 B 相同的终局（旧值落盘 + `pending` 已被 CAS 清空 ⇒ 收尾 flush 无可写），本用例只看终局，
   所以顺带撞上。换一种同样破坏 A 的写法，终局可能不同，它就不撞了。

---

## 3. `pending` 是单槽 —— 以及它推出的硬性调用规则

### 3.1 已知边界（不是期望行为）

`pending` 只有**一格**，**不按 bookId 分桶**。所以 `record(A, …)` 后紧接 `record(B, …)`
会让 **A 的位置永久丢失**。由用例
`pending holds only one book so switching books without flushing drops the first` 钉住 ——
这条用例的作用是把**当前契约**钉住并提醒调用方，不是主张这个设计是对的。

### 3.2 硬性规则：**换书之前必须先 `await flush()`**

**这不只是"换书"这一个动作的事，M1 自己的验收路径就会踩到它。** 完整因果链
（每一环都由 Task 9 实现者读 Task 10/11 简报确认，Task 11 落地时逐条复核）：

1. `AppRoot` 是**单 Activity 内的 Compose 分支切换**（`if (opened == null) DevShelfScreen(...) else ReaderScreen(...)`）；
2. 计划里 `flush` 只挂在 `LaunchedEffect(reader) { while(true){ delay(10_000); reader.flush() } }`
   与 `LifecycleEventObserver { if (event == ON_PAUSE) … }` 上；
3. 离开阅读器只让阅读器分支**退出组合** → 取消那个 `LaunchedEffect`、dispose 观察者，
   **`ON_PAUSE` 不触发**（Activity 一直 resumed）→ **离开时一次 flush 都不会发生**；
4. 随后打开另一本书：`ReaderViewModel` 是新的，但 `graph.progressRepository` 是**同一个**，
   于是新书的 `record` 直接冲掉上一本的待写值；
5. 症状正是 M1 验收标准"退出重进位置不丢"**反过来**：位置陈旧达一个定时周期。

**⇒ 调用方必须在离开阅读器时显式 `flush()`，不能指望 `ON_PAUSE`。**

### 3.3 调用方怎么满足它（摘要，细节见 `android-layout-and-reader-ui.md`）

Task 11 把导航状态机抽成不认识 Compose 的 `AppNavigator`，理由不是分层美观，
而是"换书前 await flush"这条**时序**在 composable 内部**纯 JVM 下没法断言**。要点：

- flush 是 **suspend 调用、同一个协程里顺序执行**，不是 `launch`。返回时前一本必已落盘。
- flush 放在**解析之前**，所以"坏书打不开"与"上一本位置保不保得住"**解耦**。
- `back()` 也 flush 一次（先清状态让 UI 立刻响应，再 flush）。这是**第二个入口，不是替代品**。
- `gate: Mutex` 串行化 `open`/`back`：`back()` 清状态在前、flush 在后，若一次 `open` 并发挤进来
  会看到 `reader == null` 而跳过自己那次 flush。这个窗口在生产里**窄但真实**。
- `flushBestEffort` **吞数据库异常、重抛 `CancellationException`**。吞是因为"数据库出一次错
  ⇒ 换不了书/退不回书架"比丢一次进度更糟，而待写值仍保留；重抛是因为 `flush` 会在 `Mutex` 上
  挂起，把取消当普通失败吞掉会让协程在已取消状态下继续解析。

主哨兵 `switchingBooksFlushesTheFirstBookBeforeTheSecondViewModelIsConstructed`
断言事件序列**恰好**是 `[flushed:A, created:B]`（两个探针：假 DAO 每次 `upsert` 写
`flushed:<bookId>`，注入的 `readerFactory` 每次构造写 `created:<bookId>`）。
双向对照：删掉那行 flush → `[created:B]`；把 flush 挪到 `readerFactory` 之后 → `[created:B, flushed:A]`，
各恰好红这一条。**M1/M2 只打红 T2、M3（去掉 `gate`）只打红 T3 ⇒ "换书前 flush"与"导航串行化"
是两条互相独立的保障，各有自己的哨兵。**

---

## 4. 构建 / 验证工具链陷阱

### 4.1 ⚠️ `:data` 的测试 classpath 取自 **jar** —— 而且是**两个不同的 Gradle 任务**

这是本仓库累积的**第一条**"验证工具自己撒谎"的教训，且它有**两个形状相同的实例**：

| 观测位置 | `:data` 的类从哪来 | 是否踩到过 |
|---|---|---|
| **`:data` 自己的单测**（`:data:test` / `:data:testDebugUnitTest`） | **`bundleLibRuntimeToJarDebug`** 产出的 `classes.jar` | **踩过**：一次复审因此拿到 **15/15 假绿** |
| **`:app:testDebugUnitTest`** 看到的 `:data` | **`bundleLibCompileToJarDebug`** 的产物 | Task 11 **没踩到**，只因为它的变异全改在 `:app` 自己的源里 |

**两者都不是 `compileDebugKotlin` 的 classes 目录。** 于是只要变异实验没有重打对应的 jar，
测试 JVM 加载的就是**改动前**的类 —— 变异明明编译过了，却**稳定全绿**。

**实测复现**（Task 9 实现者自验，把 CAS 改回非原子清空，只排除打包任务）：

```
$ ./gradlew :data:testDebugUnitTest --dry-run
:data:compileDebugKotlin SKIPPED
:data:bundleLibRuntimeToJarDebug SKIPPED     ← 打包任务确实在测试任务图里
:data:testDebugUnitTest SKIPPED

$ ./gradlew :data:testDebugUnitTest -x :data:bundleLibRuntimeToJarDebug
> Task :data:compileDebugKotlin        ← 变异确实被编译了
BUILD SUCCESSFUL                        ← 却是假绿
jar mtime 前后不变：12:12:21 → 12:12:21

$ ./gradlew :data:testDebugUnitTest    ← 不排除，jar 重打
BUILD FAILED                            ← 立刻抓到
```

**如何识别你正在被它骗**：变异编译成功（`compileDebugKotlin` 有输出）却 `BUILD SUCCESSFUL`；
**比对 jar 的 mtime，不变就是骗你。**

**正确姿势**（已写进 `ProgressRepositoryTest.kt` 压力用例 KDoc 首节，标 ⚠️）：
跑 `:data:test` / `:data:testDebugUnitTest`（默认就依赖打包任务），或显式带上
`:data:bundleLibRuntimeToJarDebug`。**不要只跑 `:data:compileDebugUnitTestKotlin`
之类的单编译任务就下结论。** 跨模块变异一律加 `--rerun-tasks`，并优先在**被变异模块自己的**
测试任务上观测（`:data:test` 而不是 `:app:test`）。

**危害不是"少测一次"**，而是它会让人得出"这条用例是装饰品"的**错误结论，进而删掉一张真的网**。
本项目已有一次复审因此拿到 15/15 假绿 —— 很可能也是更早一轮复审报出"M9 3/3 绿"的成因。

> **一条重要的免责**：Task 9 上一轮所有变异实验都走 `mut2.py`，它跑的是完整的
> `:data:testDebugUnitTest` 任务、**不带任何 `-x`**，Gradle 会检测到 `ProgressRepository.kt`
> 变化并重打 jar。所以**上一轮的 8/8、13 次 M9 等数据不受这个陷阱影响**。
> （⚠️ 这里提到的"8/8"只是说它**不是 jar 陷阱的产物**；那个数字本身已被后续重跑推翻，
> 见 §2.8 第 2 条与 §7.1 的 ⚠️。两件事别混：**排除了一种假绿成因 ≠ 那个数字是对的**。）
> 识别方法与代价的方法论版本见 `verification-methodology.md` §3.1。

### 4.2 `-Xjdk-release=11` 的三个探针 —— 含一个**单向验证陷阱**

**背景**：`jvmTarget = "11"` 只封住**字节码版本**；在 JDK 21 宿主上，编译器仍能解析 JDK 12+ 的
API，那些代码在这里编得过、到 Android 运行时才崩。`-Xjdk-release=11` 用宿主 JDK 的 `ct.sym`
把**可见 API 面**也压到 11，**不需要装 JDK 11**。
只加在 `:book-core`（纯 JVM）—— Android 模块编译的是 `android.jar`，不需要。

要证明开关生效，必须找一个"加了开关编不过、去掉开关编得过"的 API。**前两个探针都不成立**：

| 探针 | 结果 | 为什么无效 |
|---|---|---|
| **1** `java.util.List.of(1, 2, 3).reversed()` | 加了开关**照样编译通过** | `java.util.List` 是 `Iterable`，`.reversed()` 被 **kotlin-stdlib 的 `Iterable<T>.reversed()` 扩展函数**解析掉了，根本没走到 Java 21 的 `SequencedCollection#reversed()`。协调者预判"`listOf(...).reversed()` 是 Kotlin 的"，实际上换成 `java.util.List.of(...)` **一样**会被遮蔽 |
| **2** `"hello".indent(4)`（`String.indent`，Java 12） | 加开关时 `BUILD FAILED`，**"看起来"验证成功** | **去掉开关依然失败**：`kotlin.String` 是 Kotlin 的**映射类型**，只暴露一组固定的成员，`java.lang.String` 上的 `indent` 无论 JDK 版本如何都不可见 |
| **3** `java.util.HexFormat`（Java 17 新增的**类**） | **有效** | 非映射类型、无 Kotlin 等价物。宿主是 JDK 21，该类客观存在；加上开关后编译器**看不见它** |

探针 2 是**单向验证陷阱的教科书例子**：只看到"期望的失败"就收工，**没做阴性对照**。
它比探针 1 更值得记 —— 探针 1 至少会当场表现为"没验到"，探针 2 会给你一个**错误的成功结论**。

探针 3 的双向对照（同一份代码，唯一变量是那一行 `freeCompilerArgs`）：

```
=== A) WITH -Xjdk-release=11 (expect FAIL) ===
e: file:///.../book-core/src/main/kotlin/tech/illusion/inkspace/book/JdkReleaseProbe.kt:8:37 Unresolved reference 'HexFormat'.
BUILD FAILED in 801ms

=== B) WITHOUT the flag (expect SUCCESS) ===
BUILD SUCCESSFUL in 770ms
```

字节码版本未受影响（两项现在同时成立）：

```
$ javap -v -cp book-core/build/classes/kotlin/test tech.illusion.inkspace.book.SmokeTest | grep -E "major|minor"
  minor version: 0
  major version: 55          # 55 = Java 11
```

探针文件（`book-core/src/main/kotlin/tech/illusion/inkspace/book/JdkReleaseProbe.kt`）验证后已删除。

**归属更正**：Task 8 报告在总结时把 `indent` 探针事故记成"**Task 4 的**"
（`task-8-report.md:2053`），按 `task-2-report.md:629` 原文**实为 Task 2**。
本文按原始报告归属为 Task 2。

**可迁移规则**：在 Kotlin 里探测 Java API 可见性时，**用类型，别用方法** ——
避开任何可能被 kotlin-stdlib 扩展函数遮蔽、或落在 Kotlin 映射类型上的调用形式。
（"一个探针没有报错永远不等于开关生效"这条方法论见 `verification-methodology.md` §3.5。）

---

## 5. 工具链版本矩阵 —— 哪些是被逼出来的，哪些是自由选择

`gradle/libs.versions.toml` + 各模块 `build.gradle.kts`。

| 项 | 值 | 性质 | 理由 |
|---|---|---|---|
| Kotlin | `2.1.20` | **模板既定**（Task 1 的 planar 模板自带） | 未改。简报假设的 KSP `2.0.0-1.0.24` 因此**不存在** |
| AGP | `8.13.2` | **模板既定** | 未改 |
| Spatial BOM | `6.0.0` | **模板既定** | 已是目标版本，`libs.versions.toml` **未做任何改动**（key 名是 `spatialBom` 而非简报写的 `bom`） |
| KSP | `2.1.20-1.0.32` | **被约束逼出来的** | 见下 |
| Room | `2.6.1` | **简报硬约束** | 实测与 KSP1/Kotlin 2.1.20 **无冲突**，保持不升级 |
| compileSdk / minSdk / targetSdk | `35` / `35` / `35` | **模板既定** | 模板原样命中，未改 |
| jvmTarget + source/targetCompatibility | `11` | **简报硬约束** | 逐字达成 |
| JVM toolchain | **不用** `jvmToolchain(11)` | **被环境逼出来的** | 见下 |
| `-Xjdk-release=11` | 仅 `:book-core` | **审查裁决** | 见 §4.2；foojay-resolver + 真 toolchain 方案**未采纳** |
| abi | `arm64-v8a`（`ndk { abiFilters.add(...) }`） | **模板既定** | 目标设备是 PICO 头显，只有 arm64 |
| kotlinx-coroutines | `1.9.0`（`:data` 与 `:app` 各**显式**声明） | **自由选择** | 见下 |
| versionName | `1.0` → `0.1` | **自由选择** | Task 1 唯一的 versionName 改动 |

### 5.1 KSP：**为了保住 Room 2.6.1 才选 KSP1**

Maven Central 实查（**非记忆**）`com.google.devtools.ksp:com.google.devtools.ksp.gradle.plugin`
的 `2.1.20` 前缀候选：

```
2.1.20-2.0.1, 2.1.20-2.0.0, 2.1.20-1.0.32, 2.1.20-1.0.31,
2.1.20-RC3-1.0.31, 2.1.20-RC2-1.0.31, 2.1.20-RC-1.0.31, 2.1.20-RC-1.0.30,
2.1.20-Beta2-1.0.30, 2.1.20-Beta2-1.0.29, 2.1.20-Beta1-1.0.29
```

**不取最新的 `2.1.20-2.0.1`**：`2.1.20-2.0.x` 系列默认启用 **KSP2** 实现，而 Room **2.6.1** 的
`room-compiler` 是针对 **KSP1 API** 构建的，与 KSP2 组合存在已知风险。
选 `2.1.20-1.0.32`（**KSP1 系列在 Kotlin 2.1.20 下的最高稳定版**）让 Room 2.6.1 保持在其
原生支持的处理器实现上，**因此得以不升级 Room、严格遵守简报的 `2.6.1`**。

**验证依据不是"能解析"，是"处理器真的跑了"** —— 这一步值得单独记：

```
$ ./gradlew :data:dependencies --configuration ksp
\--- androidx.room:room-compiler:2.6.1 (n)      # (n) = not resolved，从未真正下载/执行
```

`:data` 当时无源码，`assembleDebug` 成功**不足以**证明任何事。于是临时写入探针
（`@Entity` + `@Dao` + `@Database`）强制 KSP 真实执行：

```
> Task :data:kspDebugKotlin
w: [ksp] .../KspProbe.kt:20: Schema export directory was not provided to the annotation
   processor so Room cannot export the schema. ...
BUILD SUCCESSFUL in 15s
```

这条警告由 **Room 自己的处理器**发出 ⇒ `room-compiler` 在 KSP 下被真正加载并执行。
生成产物 `data/build/generated/ksp/debug/java/.../KspProbeDao_Impl.java` + `KspProbeDb_Impl.java`。
探针文件验证后已删除。

### 5.2 为什么**不用** `jvmToolchain(11)`

按简报原文写入 `kotlin { jvmToolchain(11) }` 后构建**直接失败**：

```
Could not determine the dependencies of task ':book-core:compileKotlin'.
> Cannot find a Java installation on your machine (Mac OS X 26.5.2 aarch64) matching:
  {languageVersion=11, vendor=any vendor, implementation=vendor-specific}.
  Toolchain download repositories have not been configured.
```

本机只有 Homebrew JDK 17.0.15 与 Android Studio JBR 21（当前 `JAVA_HOME`），**没有 JDK 11**。

**决策：不安装 JDK 11，改用 `compilerOptions.jvmTarget = JVM_11`。** 三条理由：

1. **与现有模块一致。** `:app`（Task 1 模板）用的就是 `kotlinOptions { jvmTarget = "11" }` +
   `compileOptions { VERSION_11 }`，**不带 toolchain** —— 即"用宿主 JDK 编译、产出 11 字节码"。
   让 `:book-core` 独自引入 toolchain 会与全工程模型不一致。
2. **不给 CI / 其他开发者增加环境前置条件。** `jvmToolchain(11)` 会让每台机器和 CI 都必须装
   JDK 11（或配 toolchain 下载仓库），而现在整个工程在 JDK 17/21 上即可构建。
3. **全局约束仍然逐字满足**：`jvmTarget = "11"` 与 `JavaVersion.VERSION_11` 两项都达成。

**留给将来的判断依据**：如后续确实需要严格的 toolchain 隔离，应统一给**所有**模块加 toolchain
并在 CI 固定 JDK 11，而**不是只改一个模块** —— 那属于独立决策。

### 5.3 为什么把传递依赖**显式**声明一遍

`:data` 与 `:app` 都显式声明了 `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0`，
即便它已经能从 `room-ktx` / `spatial-ui` 传递进来。**理由一致**：
**传递依赖的版本随上游升级漂移，不该由它决定我们直接用的 API。**
`ProgressRepository` 直接 `import kotlinx.coroutines.sync.Mutex`；
`ReaderViewModel` 的 state 是 `StateFlow`、`flush` 是 suspend。
`:app` 的 `androidx.lifecycle:lifecycle-runtime-compose:2.10.0` 同理（实测传递依赖也解析到 2.10.0）。

版本选 `1.9.0` 的具体理由是 `~/.gradle/caches` 里已有 `kotlinx-coroutines-core-jvm/1.9.0`
与 `kotlinx-coroutines-test-jvm/1.9.0`，**无需新解析主要构件** —— 这是自由选择，不是约束。

### 5.4 `:data` 的一条硬约束及其实测

**本模块禁止引入任何 Compose 依赖。** 已验证四条 classpath 均为 0 条 `androidx.compose`：

```
debugCompileClasspath: androidx.compose entries = 0
debugRuntimeClasspath: androidx.compose entries = 0
debugUnitTestCompileClasspath: androidx.compose entries = 0
debugAndroidTestCompileClasspath: androidx.compose entries = 0
```

### 5.5 一条 `:app` 里容易被"优化掉"的依赖

`:app` 显式声明 `androidx.room:room-runtime:2.6.1` **三次**（main / test / androidTest）。
原因不是重复：

- **main**：`AppGraph` 调 `InkSpaceDatabase.get()`，其返回类型继承 `RoomDatabase`。
  `:data` 把 `room-runtime` 声明为 `implementation`（不是 `api`），于是那个**父类型**不在 `:app`
  的编译 classpath 上，Kotlin 报
  `Cannot access 'RoomDatabase' which is a supertype of 'InkSpaceDatabase'`。
  **选择在 `:app` 补一份而不是把 `:data` 那条改成 `api`**：改 `api` 会把整个 Room 表面积暴露给
  所有依赖 `:data` 的模块，而这里真正需要的只是能看见那个父类型。
- **test / androidTest**：假 DAO 要实现 `ProgressDao`（`@Dao`/`@Insert`/`@Query` 注解在接口上）
  并构造 `ProgressEntity`（`@Entity`），而 `implementation` 不传递到这里。

---

## 6. fork 版 Compose 的依赖替换规则

### 6.1 替换表：**包名相同、group 不同**

PICO Spatial SDK 提供了 Compose 的**分叉版**，**沿用 androidx 的包名**：

| 被替换的 androidx 构件 | PICO 分叉版（提供同名包） | 实测解析版本 |
|---|---|---|
| `androidx.compose.ui:ui` | `com.pico.spatial.ui:ui`（+ `ui-android`） | `1.0.5` |
| `androidx.compose.ui:ui-graphics` | `com.pico.spatial.ui:ui-graphics` | `1.0.5` |
| `androidx.compose.ui:ui-text` | `com.pico.spatial.ui:ui-text` | `1.0.5` |
| `androidx.compose.foundation:foundation` / `foundation-android` | `com.pico.spatial.ui.foundation:foundation-android` | `1.0.5` |

**⇒ 因为包名相同、group 不同，androidx 原版必须被 exclude**，否则同包名重复类冲突。
这就是四个模块里 `configurations.all` 前五条 exclude 的**全部理由**：

```kotlin
exclude(group = "androidx.compose.ui", module = "ui")
exclude(group = "androidx.compose.ui", module = "ui-graphics")
exclude(group = "androidx.compose.ui", module = "ui-text")
exclude(group = "androidx.compose.foundation", module = "foundation")
exclude(group = "androidx.compose.foundation", module = "foundation-android")
```

> **模板只排除 4 个模块、缺 `foundation-android`，且用 `resolutionStrategy { }` 包裹。**
> Task 1 改成了不带 `resolutionStrategy` 的 5 条形式。

### 6.2 **容易搞错的推论**：那些 import 是正常且必需的

**`androidx.compose.foundation.*` / `androidx.compose.ui.*` 的 import 是正常的，也是必需的**
—— fork 提供这些包。**被禁的只有 `androidx.compose.material` / `androidx.compose.material3` /
`MaterialTheme`。**

这条曾被当作"Material 违规"提出过，裁决是：**不是违规**，理由是分叉版沿用 androidx 包名
（已在本机**解包核实**：`com.pico.spatial.ui:ui` 提供 `androidx/compose/ui`，
`com.pico.spatial.ui.foundation:foundation-android` 提供 `androidx/compose/foundation`）。
裁决还附了"判断错误的代价"：**无**。

> ⚠️ **但那条裁决附带的机理推理曾被写成一个过强的全称命题，这里更正。** 原话是"exclude 会让真正的
> androidx 版本根本不在 classpath 上，所以这些 import 解析到的**只能**是分叉版"。
> **这只对被 exclude 的那五个构件成立**（`ui` / `ui-graphics` / `ui-text` / `foundation` /
> `foundation-android`，见 §6.1 的代码块）。**exclude 列表之外的 androidx compose 构件照常在
> classpath 上**，实测（`40325d2`，`./gradlew :app:dependencies --configuration debugRuntimeClasspath`，
> 766 行输出）：
>
> - `androidx.compose.foundation:foundation-layout:1.10.4`（及 `foundation-layout-android:1.10.4`）—— **存在**
> - `androidx.compose.ui:ui-unit:1.10.4` / `ui-geometry:1.10.4` / `ui-util:1.10.4` —— **均存在**
> - `com.pico.spatial.ui.foundation:foundation-android` → 解析为 **1.0.5**（印证 §6.1 那张表；
>   **不是** BOM 里的 `6.0.0`）
> - `grep -c 'androidx.compose.material'` → **0**（`:app` 的 exclude 生效，与 §6.3 的 0-vs-3 表一致）
>
> **所以正确的表述是**：`androidx.compose.foundation.layout.*` 与
> `androidx.compose.ui.unit` / `.geometry` / `.util` 这几个 import **实测来自官方 androidx 1.10.4**，
> 而不是分叉版。它们**照样是允许的**——分叉版与官方版在这几个包上**没有包名冲突**（分叉版根本不提供
> 它们），这也正是它们不需要被 exclude 的原因。结论（"这些 import 不是 Material 违规"）不变，
> **变的是理由**：从"只能是分叉版"改成"两侧包名不冲突"。这一段的机理关系到 §8 第 1 条那个矛盾，
> 见那里。

**一个具体的推论实例**：`BasicText` 的正确 import 是
**`androidx.compose.foundation.text.BasicText`**，不是
`com.pico.spatial.ui.foundation.text.BasicText`（**后者不存在**，`com/pico/spatial/ui/foundation/`
下**没有 `text` 子包**）。三步核实：(a) 解包 `com.pico.spatial.ui:foundation:6.0.0` 与
`design:6.0.0` 的 `classes.jar` 列包名；(b) `javap`
`com.pico.spatial.ui.foundation:foundation-android:1.0.5` 确认 `androidx.compose.foundation.text.BasicTextKt`
存在 `BasicText(AnnotatedString, Modifier, TextStyle, …)` 重载；
(c) **决定性证据**：`design-6.0.0-sources.jar` 里 `com/pico/spatial/ui/design/Text.kt` 自己
第一行 import 的就是 `androidx.compose.foundation.text.BasicText` —— SDK 的设计系统 `Text`
正是建在它上面。

### 6.3 material exclude：实测证据链，以及它**曾被什么掩盖过**

`:app` 的 `exclude(group = "androidx.compose.material")` 是**承重护栏**。双向对照
（不加 `-q`、变量加引号）：

| 配置 | 有 exclude | 无 exclude |
|---|---|---|
| **`:app` `debugRuntimeClasspath`** | **0** | **3** |
| `:app` `debugCompileClasspath` | 0 | 0 |
| `:book-android` `debugCompileClasspath` | 0 | 0 |
| `:book-android` `debugRuntimeClasspath` | 0 | 0 |
| `:book-android` `debugAndroidTestCompileClasspath` | 0 | 0 |

那 3 条（`grep -in material` 的原始行号）：

```
357:|         +--- androidx.compose.material:material:1.0.0
359:|         |    +--- androidx.compose.material:material-icons-core:1.0.0
361:|         |    +--- androidx.compose.material:material-ripple:1.0.0
```

`dependencyInsight` 指名来源，与 Task 2 记录的因果**逐字一致**：

```
$ ./gradlew :app:dependencyInsight --configuration debugRuntimeClasspath \
    --dependency androidx.compose.material:material

androidx.compose.material:material:1.0.0
\--- androidx.compose.ui:ui-tooling-android:1.10.4
     \--- androidx.compose.ui:ui-tooling:1.10.4
          +--- debugRuntimeClasspath (requested androidx.compose.ui:ui-tooling)
```

**产物层面**（解析 `app-debug.apk` 的 dex `class_defs`，**不是** grep 压缩包）：

| APK 状态 | `androidx/compose/material/` class 定义数 | `material3` |
|---|---|---|
| 删掉 `:app` 的 material exclude 后重新 `assembleDebug` | **922** | 0 |
| 恢复 exclude 后重新 `assembleDebug` | **0** | 0 |

Task 2 首次测得的同一组数字：APK 内总类数 **18,592 → 17,670**（−922），
`androidx/compose/material/**` **922 → 0**。总类数减少量与 material 类减少量**精确相等**，
说明这条 exclude 没有连带移除任何其他东西。

> **计数口径**：审查者报的"约 143 个类"对应**顶层类**口径（实测 139）。
> 把内部类（`$` 匿名/嵌套）和 `icons`/`ripple` 子包一并计入，实际打进包的是 **922** 个。

#### 这条证据链一度被一个**假阴性**掩盖过

Task 8 §8.3 曾报出"把两条 exclude 全部删掉，结果一样是 0"，并据此得出
**"这两条 exclude 目前不起作用、Task 2 的因果在 Compose 1.10.4 上不成立"** ——
甚至把"当前不起作用"写进了已提交的注释（**会诱使后人删掉它**）。

审查 Critical-1 用正确的双向对照推翻了它。真实成因（实现者自己的再更正）：
**zsh 不对未加引号的变量做词分割**。`cfg="app debugRuntimeClasspath"; set -- $cfg` 让
`$1` 吞掉整个字符串 → Gradle 收到非法 task 名
（`Cannot locate tasks that match ':app debugRuntimeClasspath:dependencies'`）。
**三重掩盖**：① 错误走 stderr、被 `grep -oE` 滤掉，stdout 只剩空；
② 退出码来自管道尾的 `sort -u`（`exit=0`），不是 Gradle；
③ 循环里的 `echo "--- :$1 $2"` 打出来恰好是 `--- :app debugRuntimeClasspath `
（`$2` 为空，但视觉上与正确的一模一样）—— **连"参数拆错了"都看不出来**。

> **⚠️ 特别注意：那次的成因不是 `gradlew -q` 抑制输出。** 那个解释本身是一个**已被实测推翻的
> 中间版本**：带 `-q` **759 行** vs 不带 `-q` **764 行**（只少 5 行 Task 头/空行），
> **material 命中照样是 3**。识别方法与"用管道判定某物不存在必须先做阳性对照"这条纪律见
> `verification-methodology.md` §3.2。

#### `:app` 与 `:book-android` 的 exclude **性质不同，不要混为一谈**

| 位置 | material | material3 |
|---|---|---|
| `:app` | **承重**（无它则 922 个类回到 APK） | **前向护栏**（有/无 exclude 都是 0，当前无任何传递来源） |
| `:book-android` | **前向护栏，当前空转**（三个配置在有/无 exclude 下都是 0 —— 本模块只依赖 `spatial-ui-foundation` / `spatial-ui-design`，**没有 ui-tooling 那条 runtime 传递链**） | 同左 |

**两条都要写、且必须在每个模块各写一遍**：`configurations.all` 只作用于本工程，
`:app` 的 exclude **管不到** `:book-android` 自己的编译类路径。
且 `exclude(group = ...)` 是**精确匹配** —— 挡了 `androidx.compose.material` 并**不会**顺带挡住
`androidx.compose.material3`，它是另一个 group。

**前向护栏的有效性由正对照证明**（不是"声称有效"）：在 `:book-android` 显式声明
`material:1.7.8` + `material3:1.4.0` —— 带 exclude 时两者都进不了 classpath；去掉 exclude 时
`material`、`material-android`、`material-ripple`、`material-ripple-android`、`material3`、
`material3-android` **六项立刻出现**。

#### Task 2 的**理由**要更正（因果链是对的，危害说错了）

Task 2 原注释说"没有它 `MaterialTheme` 会正常补全、编译、打包"。
**"补全/编译"这半不成立**：material 只出现在 **runtime** classpath，
`:app debugCompileClasspath` 上是 **0**（而 `ui-tooling` 本身在 compileClasspath 上有 **28** 处）
—— 那些符号编译期根本不可见，`MaterialTheme` 写下去是红的。

**真正的危害只有"打包"这半**：922 个类白占 APK 体积，且这批类是对 **androidx Compose 1.0.0**
编译的，运行时会链到 PICO 的**分叉版**（`NoSuchMethodError` 风险）。

#### 一处 exclude 挡不掉的残留（如实记录）

有 exclude 时 dex 里 material 是 **0 个 class 定义**，但残留 **5 个悬空 type 引用**：
`FloatingActionButtonElevation`、`FloatingActionButtonKt`、`ScaffoldKt`、`ScaffoldState`、`TextKt`。
来源已定位（把 jar 逐个**解压后**在 `.class` 字节里查到）：`androidx.compose.ui:ui-tooling` 的
`androidx/compose/ui/tooling/ComposableSingletons$PreviewActivity_androidKt`，
即 **debug-only 的 `PreviewActivity` 预览宿主**。设备上不会执行到它，只有真去启动那个 Activity
才会 `NoClassDefFoundError`。**exclude 挡的是 artifact，挡不掉别人字节码里的引用。**
`:book-android-debug.aar` 的 `classes.jar` 里 material 类数为 **0**。

> **顺带**：`ui-tooling` 已由 Task 2 降为 `debugImplementation`，release 变体不受影响
> （实测 release 仍可构建）。

#### exclude **不会**打断 Compose instrumented 测试

`:app` 的 `androidTestImplementation("androidx.compose.ui:ui-test-junit4-android:1.10.4")` +
`debugImplementation("androidx.compose.ui:ui-test-manifest:1.10.4")` 正常工作：
ui-test 链上的 `androidx.compose.ui:ui` 被 exclude 掉之后，同名包由分叉版
`com.pico.spatial.ui:ui-android` 提供，`createComposeRule()` 已在 **PICO 模拟器上实跑通过**。
（`ui-test-manifest` 提供 `createComposeRule()` 需要的 `ComponentActivity`。）

---

## 7. 变异对照矩阵（**只保留真正做过、有测量证据的条目**）

方法：一次只改一处、跑全套、解析 JUnit XML、改回，每次都用 `git status --porcelain`
确认工作区已复原。基线在每次变异后复原并复跑。

### 7.1 `:data` JVM 单测（末态 11 条，基线 11/11 PASS）

`flush` 的锁结构改过两次，所以矩阵**全量重跑过两次**。下表是**末态**（S3 轮）：

| 变异 | 改动 | 转红条数 | 关键判读 / 失败消息 |
|---|---|---:|---|
| **M1** | `compareAndSet(snapshot, null)` → `set(null)` | **3** | 红集（`4cd0021` 复算，逐条）：`a record arriving while flush is in flight survives to the next flush`（`expected:<[(5, 0), (6, 12)]> but was:<[(5, 0)]>`）、`a flush waiting for the lock reads pending at acquisition time`（同样的期望值）、`no concurrent record is lost by the compare and clear -- statistical stress net`（**920/2000 轮**）。首轮记的"1 条"是那两条用例还不存在时的数 —— 见下方 ⚠️ |
| **M2** | 删掉整条清空 | **1** | `second flush without a new record…`：`expected:<1> but was:<3>` |
| **M3** | `record` 改成只保留**首个**值 | **5** | 含 `consecutive records collapse…`（`expected:<3> but was:<1>`）、`pending holds only one book…`（`expected:<[book-b]> but was:<[book-a]>`） |
| **M4** | `?: return` 改成写一个默认值 | **3** | `flush without any record…`（`expected:<0> but was:<1>`）、`second flush…`（`expected:<1> but was:<3>`） |
| **M5** | `load` 交换两个分量 | **1** | `load restores both anchor components`：`expected:<Anchor(7, 13)> but was:<Anchor(13, 7)>` |
| **M6** | `load` 无记录时返回 `Anchor.START` 而非 null | **2** | `expected null, but was:<Anchor(blockIndex=0, charOffset=0)>` |
| **M7** | `flush` 把 `charOffset` 写死成 0 | **6** | `expected:<13> but was:<0>` |
| **M8** | **改坏脚手架**：`FakeProgressDao` 忽略 gate、不挂起 | **2**，且都失败在**前置守卫**上 | `flush 应挂在 dao.upsert 内部` ⇒ 两条 gate 用例**不会静默退化** |
| **M9** | **读移回锁外** | **2**（确定性哨兵每次必红；压力网约 50%） | `a flush waiting for the lock…`：`but was:<[(5, 0), (5, 0)]>` —— **唯一钉死"锁内读"的哨兵** |
| **M10** | 用 try/catch 吞掉 `dao.upsert` 的异常 | **1** | `flush 必须原样抛出 DAO 的异常，实际：null` |
| **M11** | 在 `upsert` **之前**就清空 `pending` | **2** | `expected:<[(9, 4)]> but was:<[]>` |
| **M12** | **改坏脚手架**：`failNextUpsert` 不抛 | **1**，失败在同一条断言上 | 注入器是活的 |
| **M13** | **CAS → 非原子清空** | **1** | 转红的是统计压力网 ⇒ 它是 `:data` 里唯一守 CAS 原子性的网。签名 `final=1 expected=4 writes=1`。⚠️ **这张网对"只回退原子性"这一项多数运行假绿**（本机 14 次仅 1 次红），别把它的绿当证据——余量表见 §2.8 第 3 条 |

**三处分工，互不重合地覆盖 `flush` 的三处决策**：
M1 验"要不要判条件"、M2 验"要不要清"、M9 验"快照在哪读"。M13 验"清得原子不原子"。

> ⚠️ **本表的"红集合"数字有过期通道，读法要跟着改。** M1 那格从"1 条"变成"3 条"**不是实现变了，
> 是测试集变了**：原来的记录写于 `548c2b4`，而 `a flush waiting for the lock…` 与统计压力网分别是
> `7d36143` / `cc9ecc8` 才加的，那个"恰好只有那一条"从此静默变成假话，**且没有任何机制会让它变红**
> （`4cd0021` 复算才发现）。同一段注释里还有第二处同形状的：「把 CAS 改回非原子清空则 **8/8 次运行
> 转红**」——那个比例既对不上原版写法的实测区间（14 次 12 红），也远高于只回退原子性时的实际命中率
> （14 次 1 红），已改成指向用例 KDoc 的实测区间并注明旧说法不复现。
> ⇒ **本表的每一格都按"至少这些会红"读**；要写进注释就写红集，**不要写排他量词**。
> 规则见 `verification-methodology.md` §4「测过，但前提变了」。

**加新用例（压力网）后没有任何既有落点丢失鉴别力** —— 每个变异下原先会红的用例仍然全红。
压力网在 M1/M3/M4/M7/M9/M11 下也红，这些都是真的丢更新或写错值，属**真红**，
说明它是一张较宽的正确性网，不是只认一种 bug。M8 不会让压力网变红（压力网不用 gate），两者独立。

### 7.2 `:data` instrumented（末态 5 条，基线 5/5 PASS，真实 PICO 模拟器）

| 变异 | 改动 | 转红 | 失败消息 |
|---|---|---:|---|
| **I1** | `ProgressRepository` 把 `charOffset` 写死成 0 | **1** | `expected:<Anchor(137, 42)> but was:<Anchor(137, 0)>` |
| **I2** | `ProgressDao` 的 `REPLACE` → `ABORT` | **1** | `SQLiteConstraintException: UNIQUE constraint failed: progress.bookId (code 1555 SQLITE_CONSTRAINT_PRIMARYKEY)` |
| **I3** | `byBook` 查询收窄成 `AND blockIndex = 0` | **3** | `进度行没读回来`；`expected:<Anchor(137, 42)> but was:<null>`；`NullPointerException` |
| **I4** | `BookDao.all()` 查询收窄成 `WHERE title = ''` | **2**（首轮 1） | `expected:<[hash-abc]> but was:<[]>` |
| **I5** | `ORDER BY importedAt ASC` | **1** | `[never-read-old, never-read-new, read-recently, read-long-ago]` |
| **I6** | `lastReadAt DESC`（丢掉第二排序键） | **1** | `[read-recently, read-long-ago, never-read-old, never-read-new]`（鉴别力来自**未指定**的并列顺序，见 §1.7） |
| **I7** | `lastReadAt ASC, importedAt DESC` | **1** | `[never-read-new, never-read-old, read-long-ago, read-recently]` —— 顺带反证 `ASC` 下 NULL 跑到最前面 |

**I2 正是把 instrumented 层加进来的理由，且它证实了上游的担心**：`REPLACE` 是承重的，
而**纯 JVM 的假 DAO 完全测不到它**。

### 7.3 构建侧的双向对照（不是单测变异，但同样是测量记录）

| 对照 | 结果 |
|---|---|
| `:app` 删/留 material exclude → `debugRuntimeClasspath` | 3 → 0；dex class_defs 922 → 0 |
| `:app` 删/留 material exclude → `debugCompileClasspath` | 0 → 0（compileClasspath 上从来没有） |
| `:book-android` 删/留 material+material3 exclude（无正对照） | 0 → 0（当前空转） |
| `:book-android` 显式声明 `material:1.7.8` + `material3:1.4.0`，删/留 exclude | 6 项出现 → 0 项（**证明护栏有效**） |
| `-Xjdk-release=11` 加/去 + `java.util.HexFormat` 探针 | `BUILD FAILED`（`Unresolved reference 'HexFormat'`）→ `BUILD SUCCESSFUL` |
| `:data` 变异 + `-x :data:bundleLibRuntimeToJarDebug` 与不加 `-x` | `BUILD SUCCESSFUL`（假绿，jar mtime 不变）→ `BUILD FAILED` |
| `gradlew -q` 是否抑制 `dependencies` 报告 | 759 行 vs 764 行，material 命中都是 3 ⇒ **不抑制** |

### 7.4 末态测试计数

```
$ ./gradlew :data:test :book-core:test assembleDebug --rerun-tasks --console=plain
BUILD SUCCESSFUL
$ ./gradlew :data:connectedDebugAndroidTest --console=plain
Starting 5 tests on PICO_6.0(AVD) / Finished 5 tests on PICO_6.0(AVD)
BUILD SUCCESSFUL

unit(:data): 11 tests, 0 failed
bookcore:    99 tests, 0 failed
android(:data): 5 tests, 0 failed
```

**JVM 单测计数的时间轴**（上面那段是 Task 9 当时的快照，不是末态；这是本组文档里**唯一**写出末态
计数的地方，所以把三个时点都列出来，避免读者拿其中任一个去 diff）：

| 时点 | `:book-core` | `:book-android` | `:app` | `:data` | 合计 |
| --- | --- | --- | --- | --- | --- |
| Task 9 当时（上面那段输出） | 99 | 0 | 25 | 11 | 135 |
| 加固轮 `bd45f96` | 101 | 5 | 29 | 11 | 146 |
| 文档提交时 `40325d2` | 104 | 5 | 32 | 11 | 152 |
| `4cd0021` | 106 | 5 | 35 | 11 | 157 |
| **末态（实测于本轮工作树，`54bca03` + 文档提交）** | **111** | **5** | **35** | **11** | **162** |

差额的归属：`de389cd`（`sniff` 三成因分开报错）给 `:app` **+3**（全在 `AppNavigatorTest`）；
`8aa843f`（认下「第N集」卷标记）给 `:book-core` **+3**；
`4cd0021` 给 `:book-core` **+2**（`book-core-contracts.md` §5.7 那两条 `KNOWN LIMITATION`）、
`:app` **+3**（空白文件哨兵 1 条 + `ReaderViewModelTest` 的两条退化路径，见
`android-layout-and-reader-ui.md` §3.10），合计 **+5 ⇒ 157 全绿**。
`:app` 那 35 条的按类拆分（`AppNavigatorTest` 14 + `ContentHashTest` 4 + `ReaderViewModelTest` 17）
见 `android-layout-and-reader-ui.md` §7.4 的黄框——**那里的 `x/25` 分母也是整个 `:app` 套件**，
不是标题点名的那两个类。

`54bca03` 给 `:book-core` **+5**（`PlatformWhitespaceContractTest`：3 条"同输入同期望"的双平台
一致性哨兵 + 2 条只钉本平台语义的"口径快照"），并在 instrumented 侧给 `:book-android` **+5**
（`PlatformWhitespaceInstrumentedTest`，与 JVM 侧一一对称）。修的是 `\s` 的 JDK/ICU 平台分歧，
见 `acceptance-corpus.md` §4.4 与 `verification-methodology.md` §2 第 8 条。

> ⚠️⚠️ **注意这个巧合：JVM 末态真值现在是 162，而 162 恰好是下面第 2 条计数陷阱里点名的那个
> "虚高数"**（`4cd0021` 那轮 `106+5+5+11+35` 的重复求和）。两个 162 毫无关系。
> 这正是那条陷阱说的"同一个数既可能是真值也可能是虚高数"——**只认"实测于哪个提交、用哪个口径"**，
> 不要靠数字本身认路。

**instrumented 计数（这张表不数它，单列在此）**：

| 时点 | `:book-android` | `:app` | `:data` | 合计 |
| --- | --- | --- | --- | --- |
| `4cd0021` + Task 12 的未跟踪哨兵 | 16 | 11 | 5 | 32 |
| **末态（实测于本轮）** | **21** | **11** | **5** | **37** |

`:app` 那 11 条里有 5 条来自 `AppRootWiringInstrumentedTest`（Task 12 做出来、`140ec55` 才提交）。

> ⚠️ **162 是本轮工作树的实测数**（JVM 单测，直数 `@Test`；instrumented 是 37）。若你数出来更多，先假设是新增用例，别当成计数错误；
> 要核实就**直接数 `@Test`**，不要拿这张表当权威。`:data` 的 11 从头到尾没被动过，可以当校准基准。
>
> **两个计数陷阱（都咬过人，`4cd0021` 这轮各咬一次）：**
>
> 1. **`grep -rho "@Test" <module>/src/test | wc -l` 不可靠**——本机 `grep` 是 `ugrep` 的别名，
>    这个口径至少出过一次与工作树不符、且与 `grep -c` 互相矛盾的计数。**改用
>    `grep -rnE "^[[:space:]]*@Test" <module>/src/test | wc -l`**（只数注解行，不数注释里提到的
>    `@Test`）。详见 `verification-methodology.md` §3.9。
> 2. **`:book-android:test` 会同时跑 debug 与 release 两个变体，各 5 条。** 直接把四个模块的
>    JUnit XML 加起来会**重复计一遍**：`4cd0021` 那轮本机 `build/test-results/` 下的实测和是
>    `106 + 5 + 5 + 11 + 35 = 162`，而真值是 **157**。**去重后才是真值。**
>    ⚠️ **那一轮"只有 `:book-android` 有两个变体、`:data` 与 `:app` 只有前者"这半句已过期。**
>    `54bca03` 上实测 `./gradlew test` 之后，**`:book-android`、`:app`、`:data` 三个模块都有**
>    `testDebugUnitTest` 与 `testReleaseUnitTest` 两个目录，只有 `:book-core` 走单个 `test`。
>    直接求和是 `111+5+5+35+35+11+11 = 213`，真值 **162**——虚高幅度比原来那个 162 vs 157 大得多。
>    **机制不变，倍数变了，别照抄 162。**
>    ⚠️ **而且这里有一个恶性巧合**：`40325d2` 那一档真值 152、带重复的 XML 和恰好是 **157**
>    ——正好等于今天的真值。也就是说"157"既可能是**今天的真值**，也可能是**上一档的虚高数**，
>    两者长得一样。引用任何计数都必须写清"实测于哪个提交、用哪个口径数的"。
>    这条属于"验证工具撒谎"一族（撒的谎是**计数**），见 `verification-methodology.md` §3.9。
>
> 另：`:data` 的 5 条 androidTest 与 `:book-android` 的 androidTest 都**不在**上面这些数里
> ——这张表只数 JVM 单测。

---

## 8. 已知矛盾与未验证项（**不挑一个，两边都写出来**）

> **关于本文里 `task-N-report.md:NNN` 这类引用**（本节与 §4.2 各有几处）：那些文件在
> `.superpowers/sdd/`，**该目录不在 git 里，且会随工作区一起删除**。所以这些 `file:line`
> **不是可以去核对的指针，只是保留出处以作溯源**——每一处被引的实质内容都已经**内联在紧邻的
> 文字里**（构件清单、冲突的两种说法、归属的两种记法），删掉那些报告不会让本文缺信息。
> 后来者不必去找那些行号。

1. **`androidx.compose.foundation.layout.*` 究竟来自 fork 还是 androidx？两份报告冲突。**
   - `task-1-report.md:359`：exclude 生效后"仍保留的 androidx compose 构件"包括
     `ui-tooling`、`ui-tooling-preview`、`ui-tooling-data`、`ui-util`、`ui-unit`、`ui-geometry`、
     **`foundation-layout`**（均 **1.10.4**）。
   - `task-10-report.md:126`：`androidx.compose.foundation.*`（含 `layout.Box/Column/Row`）
     与 `androidx.compose.ui.*`（含 `unit`、`geometry`）**"全部来自 PICO 分叉版"**。
   - **机制上支持第一份**：exclude 列表里只有 `foundation` 与 `foundation-android`，
     **没有 `foundation-layout`**；`ui-unit` / `ui-geometry` 同样没被 exclude。
     所以 `Box/Column/Row`（在 `foundation-layout` 里）与 `Dp/sp`（在 `ui-unit` 里）
     很可能来自**官方 androidx 1.10.4**，而 `Modifier`（在 `androidx.compose.ui:ui` 里）
     来自分叉版。`task-8-report.md:8.6` 也把 `ui-unit` 明确记为"**官方** `ui-unit` 提供"。
   - **⇒ 这个矛盾已被判定，方向与上面的机理推理一致：`task-1-report` 的清单是对的，
     `task-10-report.md` 那句"全部来自分叉版"是过度概括。**
     **已实测确认（`40325d2`）**，`./gradlew :app:dependencies --configuration debugRuntimeClasspath`
     （**变量加引号、不加 `-q`**，766 行输出）：
     - `androidx.compose.foundation:foundation-layout:1.10.4`（及 `-android:1.10.4`）—— **存在**
     - `androidx.compose.ui:ui-unit:1.10.4` / `ui-geometry:1.10.4` / `ui-util:1.10.4` —— **均存在**
     - `com.pico.spatial.ui.foundation:foundation-android` → **1.0.5**（不是 BOM 的 `6.0.0`，
       与 §6.1 的表一致）
     - `grep -c 'androidx.compose.material'` → **0**（exclude 生效，与 §6.3 的 0-vs-3 表一致）
   - **实践影响很小**：无论来自哪一侧，这些 import 都是允许的；被禁的只有 material/material3。
     但 §6.2 那句"解析到的**只能**是分叉版"因此是错的，已在那里更正为"两侧包名不冲突"。

2. **`indent` 探针事故的归属**：`task-8-report.md:2053` 记为"Task 4"，
   `task-2-report.md:629` 原文实为 **Task 2**。本文按原始报告（Task 2）。
   `task-3-report.md:316` 只是提到 `:book-core` 的源码没触及 `String.indent` 等 JDK 12+ 面，
   与探针事故无关。

3. **压力网的假绿频率数字不可外推**：实现者本机 14 次 12 红（86%）vs 复审 10/10；
   "只回退原子性"档实现者**本轮已补测**——本机 **14 次仅 1 次红**（1 轮 / 2000），复审 2/8，
   两台机器差一个数量级，**结论是这张网对该项多数运行假绿**（§2.8 第 3 条）。
   量级随机器核数、负载与探针实现变化。**唯一可外推的是"哪一格是 0"。**

4. **`+yield` 两档（V5/V6）的相对大小在复审复现中反了。** 两份数据都保留在 §2.6。

5. **无常规回归哨兵的两处**（如实记录，不写恒绿的装饰用例）：
   竞态 A 的**不可恢复终局**、以及 CAS 原子性的**确定性**验证。前者需真实多线程抢占；
   后者原子性由 JDK 原语保证、不由测试保证，只有统计压力网这一张**会假绿**的网。

6. **定时 flush 周期 10s** 取自简报，**未做断电实测**。

7. **`:data` 的 `percent` 字段目前无任何读取路径**（§1.4）。它是刻意的只写字段，
   不是漏了接口 —— 但如果 M2 加了百分比显示而有人直接读 `progress.percent`，
   要先确认那一行是不是当前 flush 周期的。

---

## 9. 给"要改 `:data` 或构建配置的人"的检查清单

**改 `ProgressRepository` 时**
- [ ] 没有把快照读移出 `withLock`（竞态 A）
- [ ] 收尾清空仍是 `compareAndSet`，不是"比较—清空"（竞态 B）
- [ ] `record` 仍**每次新分配** `Pending` —— 没有引入对象池 / `intern` / 可变实例复用（§2.4）
- [ ] 若真要引入复用：改成带版本号的快照（`Pending` 加单调递增 seq）或加锁路径，
      **不要只是把对象复用加上去**
- [ ] `flush` 仍不吞异常、且失败后保留待写值（§1.5）
- [ ] 若把 flush 挪到 `Dispatchers.IO`：**两个竞态窗口同时打开**，先读 §2.7

**改进度实体或 DAO 时**
- [ ] 仍存 `blockIndex` + `charOffset` 两个分量，**没有**换成页码或 `globalOffset`（§1.1）
- [ ] `@PrimaryKey` + `OnConflictStrategy.REPLACE` 没被改掉（I2 会红，但只在**有设备**时）
- [ ] 加了列/改了类型 ⇒ 必须动 `version` 与迁移（当前 `version = 1`、`exportSchema = false`）
- [ ] 新增 DAO 查询 ⇒ instrumented 层加一条（`@Entity` 映射与 SQL 只在真实 SQLite 暴露）

**改 WorkManager 版本时（M2 引入，2026-08-21）**
- [ ] **禁止 2.11+。** `work-runtime` 自己用 Room 存 `androidx.work.workdb`，所以它的 POM
      带一条 `androidx.room`；Gradle 默认取高版本 ⇒ 选错版本会把 Room 顶上去，而本项目选
      KSP1（`2.1.20-1.0.32`）的唯一目的就是**保住 Room 2.6.1**（§5.1）
- [ ] 升级前**先读它 POM 里的 `androidx.room` 那一条**（POM 声明值见 `libs.versions.toml`
      的 `[versions]` 注释：2.9.1→2.5.0 · **2.10.5→2.6.1（零漂移，本项目所钉）** · 2.11.2→**2.7.0**）
- [ ] 跑 `:app:dependencies` 比对**解析结果**，确认 room 仍全部落在 2.6.1 ——
      POM 是**声明值**，不是解析结果，这一步是把"论证"升级成"事实"的唯一途径
- [ ] **不要加 `-q`**（它会吞掉 `dependencies` 任务的输出，§4.2 同族陷阱）
- [ ] 双向对照：把会坏的那一格也跑一次（2.11.2 实测确实把 room 顶到 2.7.0）。
      只验"选对的版本没事"是单向验证，本项目在 `-Xjdk-release=11` 的探针上栽过（§4.2）
- [ ] 实测记录见 `m2-preflight.md` §2/§3

**跑变异实验时**
- [ ] 在**被变异模块自己的**测试任务上观测（`:data:test`，不是 `:app:test`）
- [ ] 加 `--rerun-tasks`；不要用 `-x` 排除 `bundleLib*ToJar*` 任务
- [ ] **比对 jar 的 mtime** —— 不变就是假绿（§4.1）
- [ ] 压力网那条结果**不能只跑一次**就下结论（原版写法 86% 命中率会假绿；
      **只回退原子性时本机约 7%——多数运行假绿**，见 §2.8 第 3 条）
- [ ] 读 JUnit XML 前查文件 mtime 是本轮的；脚本带 `--continue`（见 `verification-methodology.md` §3.3/§3.4）
- [ ] 汇总测试数时**先去重 `:book-android` 的 debug/release 两个变体**，并用
      `grep -rnE "^[[:space:]]*@Test"` 复核（§7.4 的两个计数陷阱）
- [ ] 往注释里写变异结果时**写红集、不写"恰好只有一条"**（§7.1 的 ⚠️）

**改构建配置时**
- [ ] 五条 Compose exclude 一条都没少（缺 `foundation-android` 是模板的原始缺陷）
- [ ] material **和** material3 两条都在，且**每个 Android 模块各写一遍**
      （`configurations.all` 不跨工程；`exclude(group=)` 精确匹配）
- [ ] 动了 exclude ⇒ 跑**双向**对照 + 解析 dex `class_defs`（不要 grep 压缩包）
- [ ] 用管道判定"某物不存在"时先做**阳性对照**；变量加引号；`set -o pipefail`
- [ ] 升 Room ⇒ 先确认目标版本支持 KSP1 还是 KSP2，再决定 KSP 版本（§5.1）
- [ ] 加 JDK API 探针 ⇒ **用类型，别用方法**；必须做"去掉开关"的反向对照（§4.2）
