# InkSpace 真机 / 模拟器验收管线

> 本文蒸馏自 M1 的设备管线预检（`scratchpad/m1-pipeline/PIPELINE.md`，**不在 git 里**）、
> Task 9 的环境事故记录、以及视觉修复轮的真机测量。所有命令行都是**实测通过**的形态，
> 不是从 `--help` 抄的。预检时的工具版本：`pico-cli/0.4.2 (public) darwin-arm64 node-v22.22.0`。
>
> 相关文档：`docs/engineering/verification-methodology.md`（验证纪律，本文 §3 的几条属于那里的
> 「验证工具自己撒谎」族）、`docs/engineering/acceptance-corpus.md`（验收语料与预期结果表）。

---

## 1. 安全约束（硬规则，先读这一节）

### 1.1 绝对不要唤醒或以任何方式操作用户的物理头显

物理头显的序列号形如 **`PB311XKGL4160087B`**，型号 `B3110`。**未获授权，不得对它执行任何操作** ——
不得唤醒、不得安装、不得推文件、不得截图、不得跑 `connectedAndroidTest`。

Task 10 期间在物理头显上曾有 5 条 instrumented 失败，根因是**环境**而非代码：
`mWakefulness=Asleep`（模拟器是 `Awake`），头显休眠后窗口不再布局、后加入组合的 `BasicText`
子树永远排不上；互证是不依赖 `TextLayoutResult` 的那条在 `B3110` 上**通过**。
当时实现者的处置是正确的：**没有擅自唤醒用户设备**，而是把"真机唤醒态验证仍待一次运行"写进已知边界。

### 1.2 每一条**指向设备**的 `pico-cli` 命令都必须显式带 `-d emulator-5554`

> **标题里"指向设备"这四个字是承重的，别读成全称。** `pico-cli device list` **不接受** `-d`，
> 带上会直接失败（实测）：
>
> ```
> pico-cli device list -d emulator-5554   # → Error: Unknown option `-d`
> pico-cli device list                    # → emulator-5554	device
> ```
>
> 这不是任意例外，是结构性的：`device --help` 里其余子命令的说明都是"for the **preferred
> current device**"，也就是它们**作用于一个已选定的目标**，所以需要 `-d` 来指定是哪一台；
> 而 `list` 是**枚举器**——你跑它正是为了搞清楚接了什么，此刻还没有目标可指。
>
> 实测接受 `-d` 的（`--help` 里有 `-d/--device`）：`device info`、`app install`、`files ls`、
> `capture screenshot`、`log`、`shell`。唯一实测**拒绝**的是 `device list`。
>
> 顺带一个后果：§1.2 末尾那条安全前置检查（开工前确认物理头显未接入）**只能**用
> `device list`，而它恰好是唯一不能带 `-d` 的命令。两件事不矛盾，但容易记反。

宿主机上有**两台**模拟器：

| id | model | device | Android | SDK | ABI | 说明 |
|---|---|---|---|---|---|---|
| `emulator-5554` | `swan_arm64` | `pico_spaceos_emulator_arm64` | 16 | 36 | arm64-v8a | **PICO 目标机** |
| `emulator-5556` | `Pixel Tablet` | `emu64a` | 15 | 35 | arm64-v8a | 无关的 Pixel 平板模拟器 |

而 **`ANDROID_SERIAL` 与 `PICO_CLI_DEVICE` 被 pico-cli 静默忽略**（实测，非推测）：

```
pico-cli device info --format json                              # → emulator-5554（自动选择，偏好 PICO 设备）
ANDROID_SERIAL=emulator-5556 pico-cli device info --format json # → emulator-5554（env 被忽略！）
PICO_CLI_DEVICE=emulator-5556 pico-cli device info --format json# → emulator-5554（env 被忽略！）
pico-cli device info -d emulator-5556 --format json             # → emulator-5556（唯一生效方式）
```

交叉验证：

```
pico-cli shell -d emulator-5556 "getprop ro.product.model"   # → Pixel Tablet
pico-cli shell -d emulator-5554 "getprop ro.product.model"   # → swan_arm64
```

**只有 `-d/--device` 真正生效。** `--help` 里写的 `overrides PICO_CLI_DEVICE` 属于文档与实现不符。

**风险**：一旦物理头显接入，它同为 PICO 系设备，自动选择会在两台 PICO 设备之间产生歧义，
而 `ANDROID_SERIAL` 提供**零保护**。所以：开工前先 `pico-cli device list`（**不带 `-d`**，见本节开头）
确认物理头显未接入，此后每条**指向设备**的命令都带 `-d emulator-5554`。

> **一个真实的分叉，不要记错**：Gradle 的 `connectedDebugAndroidTest` 走 **AGP/ddmlib**，
> `ANDROID_SERIAL` 对它**是**生效的（Task 10 就是这么把 instrumented 定向到模拟器的）。
> 所以"这个变量有用过"和"它保护不了 pico-cli 命令"同时成立。**不要因为它对 Gradle 有效就以为它能兜底。**

注：`device list` 不接受 `-d` 这件事、以及它为什么不是任意例外，见**本节开头**的引用块——
那里有实测的报错原文与 `-d` 的接受清单。（这条注记原先孤零零挂在节尾，而节标题写的是
"每一条命令都必须带 `-d`"；按标题行事的人会漏掉它。2026-08-21 把例外并到规则旁边。）

### 1.3 恢复模拟器时不要删 AVD、bundle 或用户数据

Task 9 期间两次处置模拟器卡死，全程**未删除任何 AVD / bundle / 用户数据**。这条要保持。
处置流程见 §4。

---

## 2. 实测可用的命令行（逐条抄自预检报告）

```bash
# ---- 设备枚举 ----
pico-cli device list --long --format json
pico-cli device info -d emulator-5554 --format json

# ---- 安装（-r 允许覆盖已装版本）----
pico-cli app install -d emulator-5554 -r /path/to/app-debug.apk

# ---- 启动（实测入口为 .platform.LaunchActivity，无需显式 --activity）----
pico-cli app launch -d emulator-5554 tech.illusion.inkspace

# ---- 查询运行状态 / 取 pid ----
pico-cli app info -d emulator-5554 tech.illusion.inkspace --format json

# ---- 停止 ----
pico-cli app stop -d emulator-5554 tech.illusion.inkspace

# ---- 推送文件（远端目录以 / 结尾即可，自动用同名文件）----
# ⚠️ 推送**前**必须先 install **并且 start 过一次**，见下面「推书顺序」那一小节。
pico-cli files push -d emulator-5554 ./book.txt /sdcard/Android/data/tech.illusion.inkspace/files/

# ---- 校验落位 ----
pico-cli files ls   -d emulator-5554 -l /sdcard/Android/data/tech.illusion.inkspace/files
pico-cli files stat -d emulator-5554 /sdcard/Android/data/tech.illusion.inkspace/files/book.txt --format json
pico-cli shell      -d emulator-5554 "ls -l /sdcard/Android/data/tech.illusion.inkspace/files/"
pico-cli shell      -d emulator-5554 "md5sum /sdcard/Android/data/tech.illusion.inkspace/files/book.txt"

# ---- 截图（注意是 -o / --out）----
pico-cli capture screenshot -d emulator-5554 -o ./shot.png

# ---- 录屏（同样是 -o；-t 为秒，范围 1-180，默认 15）----
pico-cli capture record -d emulator-5554 -o ./rec.mp4 -t 15

# ---- 日志：按 pid 过滤（推荐），-n 0 表示全部可用 ----
pico-cli log -d emulator-5554 --pid <PID> -n 0
# ---- 日志：按 tag 过滤 ----
pico-cli log -d emulator-5554 --tag <TAG> -n 0
# ---- 日志：崩溃缓冲 ----
pico-cli log -d emulator-5554 -b crash -n 0
# ---- 日志：清空缓冲后再读（做干净复现时用）----
pico-cli log -d emulator-5554 -C -n 1
# ---- 等价子命令（选项集完全相同）----
pico-cli app logcat -d emulator-5554 --pid <PID> -n 0

# ---- 删目录（files rm 不能删目录，退回 shell）----
pico-cli shell -d emulator-5554 "rm -rf /sdcard/Android/data/tech.illusion.inkspace/files/<dir>"
```

取 pid 的完整写法（`log --filter` 的正确替代，见 §3.2）：

```bash
PID=$(pico-cli app info -d emulator-5554 tech.illusion.inkspace --format json | sed -n 's/.*"pid": \([0-9]*\).*/\1/p')
pico-cli log -d emulator-5554 --pid "$PID" -n 0
```

### ★ 推书顺序：两条会让 `files push` 静默失败 / 让语料整批消失的坑

**(a) `app install` 只建到 `/sdcard/Android/data/<pkg>/`，`files/` 那一层要应用自己跑过一次才有。**
目录不存在时 `files push` 的输出是 `1 file pushed…` **紧跟一行** `Push failed`——前半句会让人以为
成功了。所以顺序必须是：

```bash
pico-cli app install -d emulator-5554 <apk>
pico-cli app start   -d emulator-5554 tech.illusion.inkspace   # ← 这一步不能省，它才建出 files/
pico-cli files push  -d emulator-5554 <本地文件> /sdcard/Android/data/tech.illusion.inkspace/files/
pico-cli files ls    -d emulator-5554 /sdcard/Android/data/tech.illusion.inkspace/files/
```

**(b) Gradle 的 `connectedAndroidTest` 收尾会卸载被测 APK，连带删掉整个
`/sdcard/Android/data/<pkg>/files/` 目录。** Task 12 因此**一次丢掉全部 10 个语料文件**，而且当时
没有任何报错——下一轮取数直接读到空目录。

要在设备上**反复**取数，就不要走 `connectedAndroidTest`，改用 `am instrument` 直接驱动已经装好的
test APK：

```bash
# 装一次（两个 APK 都要）
pico-cli app install -d emulator-5554 app/build/outputs/apk/debug/app-debug.apk
pico-cli app install -d emulator-5554 app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# 之后每轮只跑这一条，APK 不动、语料不动
pico-cli shell -d emulator-5554 "am instrument -w -r \
  -e class tech.illusion.inkspace.CorpusOnDeviceTest \
  tech.illusion.inkspace.test/androidx.test.runner.AndroidJUnitRunner"
```

反过来说：**只在最后一次、或不依赖设备侧语料时才用 `connectedAndroidTest`。** 它适合跑提交进
仓库的测试套（那些用 `cacheDir` / `TemporaryFolder` 自建夹具，不碰 `files/`），不适合当取数工具。

### 端到端管线实测结果（预检时的基线）

| 步骤 | 结果 |
|---|---|
| `app install -r` | Success（Streamed Install） |
| `app info` | `versionName 0.1` / `versionCode 1` |
| `app launch` | `Starting: Intent { cmp=tech.illusion.inkspace/.platform.LaunchActivity }`，进程起来 |
| `files push` 20,812 B txt | Push successful |
| 落位校验 | 设备端 20,812 B、`md5 = 934c91524be8c032d94913198e530600`，与本地**逐字节一致** |
| `capture screenshot -o` | 2,964,812 B，`PNG image data, 2160 x 2158, 8-bit/color RGBA` —— 非空、非黑屏 |
| `log --pid` | 正常返回，全部为该 pid |
| 崩溃检查 | `-b crash` 中 `inkspace`/`FATAL` 命中 **0**；`--pid <pid> -l E` **无输出** |

健康旁证：`SpatialRuntimeService: Watchdog: focus=<pid>(tech.illusion.inkspace) lastRenderTime=…`
持续递增 → 应用在焦点中且正常出帧。

### `getExternalFilesDir` 路径与权限（实测）

路径：`/sdcard/Android/data/tech.illusion.inkspace/files`（即 `getExternalFilesDir(null)`），
**不需要任何存储权限** —— manifest 里只声明了
`tech.illusion.inkspace.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`，
**没有任何** `READ/WRITE/MANAGE_EXTERNAL_STORAGE`，而书架照样读到了推送的文件。

属主链：

```
drwxrws--x media_rw ext_data_rw  /sdcard/Android/data
drwxrws--- u0_a223  ext_data_rw  /sdcard/Android/data/tech.illusion.inkspace
drwxrws--- u0_a223  ext_data_rw  /sdcard/Android/data/tech.illusion.inkspace/files
-rw-rw-rw- shell    ext_data_rw  .../pipeline-probe.txt      ← 属主是 shell，不是 app
```

应用 uid = `u0_a223` (10223)。推送进来的文件属主是 `shell` 而非应用，但 mode 为 `666`，应用可读。

> **uid 会随重装漂移，别把它当常量。** Task 12 实测同一台 emulator-5554 上属主已经是
> `u0_a227`（不是这里记的 `u0_a223`）。漂移无害——判据是"mode 666、应用读得到"，不是"uid 等于
> 某个数"。留着这条注记是为了下次看到不一样的 uid 时不要误判成环境坏了。

---

## 3. 三处命令行更正（其中一处会静默返回错结果）

### 3.1 `capture screenshot` 用 `-o`，不是 `--output` —— 硬报错

计划写 `pico-cli capture screenshot --output <path>`；实测 `Error: Unknown option --output`。
正确：`pico-cli capture screenshot -d emulator-5554 -o <path>`。（`capture record` 同理，也是 `-o/--out`。）

**这一条无害**，因为它响亮地失败。

### 3.2 ★ `log --filter <包名>` 不报错但返回整机日志 —— 最危险的一条

计划写 `pico-cli log --filter tech.illusion.inkspace`。两个问题叠加：

1. `--filter` 的格式是 `tag:priority`，**不是包名**。包名不是 tag。
2. 更糟的是它**不报错、也不过滤**。实测 `-F 'HWUI:I' -n 4000` 返回 **4007 行**，
   里面混着 `MRService`、`PxrConfigurationService`、`PxrCompositor` 等完全无关的系统日志
   —— `-F` 实际上等于没加。

**后果**：照计划那行命令跑，验收者会拿到**整机日志**却以为是应用日志，
然后在里面找不到自己的崩溃、于是宣布"无异常"。**不修正就会拿着假日志通过验收。**

**正确做法**：用 `--pid`（配合 `app info --format json` 取 pid，见 §2），或 `--tag <TAG>`。
`--tag` 经实测**确实生效**（`--tag PxrConfigurationService -n 200` 返回的 200 行 tag 全部一致），
可用于过滤应用自定义 tag。

`-e/--regex` 只匹配**消息正文**、不匹配 tag/pid，按包名过滤不可靠：
`-e inkspace` 只捞到 7 行，且多数是别的进程（`SpatialRuntimeService` 的 watchdog）打出的、
正文里含包名的行。另外应用默认 tag 会被 Android 的 **23 字符上限**截断成 `lusion.inkspace`，
按 `inkspace` 搜也容易漏。

### 3.3 `ANDROID_SERIAL` / `PICO_CLI_DEVICE` 无效 —— 见 §1.2

这一条也是**静默**的：命令照常成功，只是作用在了另一台设备上。

### 3.4 附带的三个坑（同样会造成误判）

**(a) `-n` 是「过滤前的原始窗口」，不是「返回条数」。**
`-n` 先在原始缓冲里回溯 N 条，**然后**才套用过滤器。实测：

- `--tag HWUI -n 4` → **0 行**（会被误以为没日志）
- `--tag HWUI -n 4000` → 55 行
- `--tag HWUI -n 0` → 81 行

⇒ **任何带过滤的读取一律用 `-n 0`**（help 里写明 0 = all available），否则很容易得到假空结果。

**(b) `files push` 必须在 `app install` 之后**，且**要看最后一行**。
`/sdcard/Android/data/<pkg>/` 目录由安装动作创建。向未安装的包推送：

```
pico-cli files push -d emulator-5554 x.txt /sdcard/Android/data/tech.illusion.doesnotexist/files/
→ adb: error: ... remote couldn't create file: Is a directory
→ Error: Push failed
```

这个报错**很有迷惑性**：它**先打印 `1 file pushed, 0 skipped`，紧接着才报 `Push failed`**。
不要看到 "1 file pushed" 就认为成功了。

反之，往**已安装**应用目录下的不存在子目录推送会自动建目录并成功：

```
pico-cli files push -d emulator-5554 x.txt /sdcard/Android/data/tech.illusion.inkspace/files/nosuchdir/x.txt
→ Push successful!
```

校验落位建议用 `md5sum` 对比，而非只看 `ls`。

**(c) 不要用 `run-as` 验证 `getExternalFilesDir` —— 那是假阴性。**

```
pico-cli shell -d emulator-5554 "run-as tech.illusion.inkspace sh -c 'cat .../pipeline-probe.txt'"
→ Permission denied
# 连自己拥有的目录都列不了：
→ ls: /sdcard/Android/data/tech.illusion.inkspace/: Permission denied
```

即使该目录 DAC 属主就是 `u0_a223` 且 owner 有 rwx。成因是 **mount namespace 不同**：
`run-as` 只切 uid，仍留在 shell 的 namespace 里，FUSE 守护进程不认。
对比两者的 mount 视图可见差异 —— 应用进程有 `/mnt/pass_through/0/emulated`（ext4 直通，绕过 FUSE），
shell 走的是 `/storage/emulated` 的 fuse 挂载。

**权威证据是应用自己读到了文件**（书架列出了推送的文件），而不是 `run-as` 的结果。
看到 `run-as` 拒绝，不要据此判定路径有问题。

### 3.5 `files rm` 不能删目录

`pico-cli files rm` 无递归参数，删目录报 `rm: ...: Is a directory`。清理目录退回 shell（见 §2 最后一条）。

---

## 4. 模拟器挂死的根因与恢复

Task 9 期间宿主机的 PICO 模拟器**两次卡死**：`pico-cli emulator status --format json` 报
`processRunning: true` 但 `adbOnline: false`，`adb shell` 挂起，
`:data:connectedDebugAndroidTest` 因此报 `No compatible devices connected`。

处置流程（按 `pico-env-doctor` 只读检查 → `spatial-emulator-usage` 生命周期流程）：

1. `pico-env-doctor` 只读检查：node v22.22.0、`pico-cli/0.4.2 (public)`、
   `emulator`/`device` 命令族存在 ⇒ **环境层健康，故障仅在模拟器 VM**。
2. `pico-cli emulator status --format json` 确认 `processRunning: true` / `adbOnline: false`。
3. `pico-cli emulator stop` 无法确认停止（VM 卡死）→ SIGTERM 无效 → 对 qemu 进程 SIGKILL
   → `adb kill-server` → `pico-cli emulator start --avd PICO_6.0`。
   **未删除任何 AVD、bundle 或用户数据。**
4. **第一次重启后仍报 `No compatible devices connected`，但设备属性证明它是兼容的**
   （`ro.build.version.sdk = 36` ≥ `minSdk 35`、`ro.product.cpu.abi = arm64-v8a`）。
   **真因是长驻 Gradle daemon 缓存了模拟器离线时的 ddmlib 连接** —— `./gradlew --stop` 后即恢复。

> **记住这条**：重启模拟器后 Gradle 仍说"没有兼容设备"时，**不要去改 minSdk、不要重建 AVD、不要删用户数据**。
> 先 `./gradlew --stop`。
>
> 顺带更正一个易误读的字段：`- 16` 是 `ro.build.version.release`，**API level 是 36**。

---

## 5. 已知不可自动化：翻页热区只能人工验收

**`pico-cli shell input tap` 对空间容器一个事件都没送到** —— 点击前后两张截图 **ImageChops 逐位相同**。

⇒ **翻页热区的验收无法用命令行自动点击。** 两条可行路径：

1. **临时钩子**（视觉修复轮用过的做法）：加一个 `TEMP-SCREENSHOT-HOOK` 自动打开第一本 txt，
   **修复前后两个 APK 带同一段钩子**做受控对照；取完 after 截图后**删除钩子**
   （当时的收尾核对是 `grep -c` = 0），并**重新构建、重跑全部单测、重装验证无崩溃**。
2. **用户手动在头显里点**。

同样属于"设备上才能定"的一组（无法从代码或 KDoc 推断，见
`docs/engineering/acceptance-corpus.md` §5 的"静态不可判定"清单）：

- Android 上 `Charset.forName("GB18030")` 是否可解析；
- 两个二进制语料的精确块数/字符数（取决于 Android 的 U+FFFD 发射策略）；
- `oversize.txt` 从点击到报错的延迟（SHA-256 读 33 MiB 的实际 I/O 速度）。

### 视觉相关的验收也没有可执行断言

视觉修复轮的结论如实记录为「**本轮无可执行断言**」：把 `Modifier.backgroundMaterial()` 加回 chrome
不会让任何测试变红。原因是 `backgroundMaterial` **不走 Compose 绘制** ——
SDK 的 `foundation/material/BackgroundMaterial.kt` 在 `placeWithLayer` 中设
`SpatialGraphicsLayerScope.backgroundMaterial`，由**合成器**按该节点的**矩形边界**渲染、**无 shape 参数**，
于是逃出窗口容器的圆角裁剪，把本该圆的下角盖成直角（普通 `Modifier.background(...)` 是 Compose 绘制，**会**被裁圆）。

裁决是**接受"无哨兵"，不要求补像素级截图基线**（设备几何/主题一变就失效），
真正的护栏是人工视觉核对 + 已归档的参考截图，并在四处 KDoc（`ReaderChrome` / `PageSurface` /
`InkPaper` / `InkTheme`）与 spec 7.2 写明为什么不能加回去。
**`PaperSepia` / `PaperNight` 至今无真机截图** —— 深色纸上跟随 `PicoTheme` 的"‹ 书架"药丸最可能还需再调一次。

另一条克制值得保留：**没有自加 `clip(RoundedCornerShape(r))`** —— 圆角本由容器给，
且系统半径**不可获取**（`dumpsys` 该窗口 `cornerRadius = -1.0`，`ContainerProperties` 未暴露），
自己猜半径会在一台设备上看着对、在另一台上错。

---

## 6. 验收语料

8 个验收语料文件、它们各自想触发什么、**44/44 转录断言的预期结果表**、以及**回归签名表**，
见 **`docs/engineering/acceptance-corpus.md`**。

一句话摘要：那 8 个文件不是"随便找的小说"，而是**逐条对着前 10 个任务记下的已知边界**造出来的；
预期值由一份独立的 Python 端口（`inkport.py`）复算，该端口用**逐条抄自 Kotlin 单测的 44 条断言**做了自校验。

---

## 7. 两个待验的 instrumented 哨兵 —— **已做（Task 12），第 3 条被否证**

`createComposeRule()` 已在 PICO 模拟器上跑通，边际成本低。以下两条是 Task 11 明确留给设备验收轮的，
**Task 12 已实现并提交为 `AppRootWiringInstrumentedTest`（5 条，设备上全绿）**。逐条结论：

| 原计划 | 结果 | 变异对照（设备实测） |
|---|---|---|
| (a) 定时落盘的 `runCatching` | ✅ 成为 `theFlushTimerSurvivesOneTransientDatabaseFailure` | 删 `AppRoot` 那句 `runCatching` ⇒ **恰好 1 条红**，`IllegalStateException: transient database failure (test)`，栈经 `ProgressRepository.flush` → `ReaderViewModel.flush` → `AppRoot` 的 `LaunchedEffect`（证明整个协程死掉） |
| (b) 1. 分支接对 | ✅ `shelfAndReaderBranchesAreWiredToNavigatorState` | 与下一条合计 **3 条红**，均 `ComposeTimeoutException: Condition still not satisfied` |
| (b) 2. "‹ 书架"调 `navigator.back()` | ✅ `theBackPillCallsNavigatorBackRatherThanLocalState` | 同上 |
| (b) 3. `flushScope` 取自哪一层 | ❌ **否证** | 把 `rememberCoroutineScope()` 挪进阅读器分支 ⇒ **五条全绿，未红**。为此把假 DAO 改成写入前真挂起（`delay(50)`）再试，**仍全绿** |

**第 3 条的结论是"instrumented 侧也做不出来"**，正是原文要求的"试不出来就如实记为仍无哨兵"。
机理：`ReaderScreen` 用 `CoroutineStart.UNDISPATCHED` 启动那次落盘 —— DAO 一路不挂起时整个 `flush`
在 `onDispose` 内**同步跑完**，作用域是否已取消根本观测不到；让它真挂起一次也不行，挂起点之后的
恢复跑在作用域取消生效之前。⇒ **Task 11 判定的"`flushScope` 位置无可执行断言"仍然成立。**
那条测试因此改名为 `leavingTheReaderPersistsThePendingAnchor`（它真正守的是"离开阅读器确实落盘"），
否证过程写进了它的 KDoc。谁要再试，请先让它在那个变异下变红，再改名字。

另外 Task 12 顺带补了第 5 条 `leavingAndReopeningABookKeepsItsPosition`：M1 验收准则 6 的设备哨兵，
走真实 `TxtParser` + 真实 `ProgressRepository` + 真实书架点击，跑完"打开 A → 翻页 → 回书架 →
打开 B → 回书架 → 再打开 A"整条回路。此前这条回路只有 JVM 哨兵。

以下保留原计划的描述，作为"当时怎么设计的"记录：

### (a) 定时落盘的 `runCatching` 哨兵（约 15 行）—— 目前唯一"静默且可测"的缺口

假 DAO 让**第一次** `upsert` 抛异常、之后正常；组合 `AppRoot`（或直接复制那段 `LaunchedEffect` 的循环形状）后
`mainClock.advanceTimeBy(25_000)`，断言 `upsert` 被**尝试了 2 次**。

- 期望：有 `runCatching` → 2 次（第一次失败不终止循环，10s 后再来一次）；
- 删掉 `runCatching` → 第一次异常终止整个 `LaunchedEffect`，只有 1 次 → **变红**。

它守的是"一次瞬时数据库故障不得让定时落盘永久停摆"，是 `ProgressRepository` 契约第 4 条
在**调用侧**的唯一可执行断言。（对应的缺陷 Task 10 I-2 已记录：定时 flush 首次异常即**永久停摆**，
而 `flush` 按契约故意不吞异常，所以 KDoc 说的"下一次 flush 仍能落盘"在这个接线下**没有下一次**。）

### (b) `AppRoot` 接线哨兵（约 25 行）

关掉"`AppNavigator` 测得再好、调用它的那几行写错就全绿"这个缺口。至少覆盖：

1. `state.reader == null` 时组合的是书架、非空时组合的是阅读器（**分支接对**）；
2. 点"‹ 书架"真的调到了 `navigator.back()`（而不是只改了本地状态）；
3. `flushScope` 取自 `AppRoot` 层 —— 可用"离开阅读器后 `onDispose` 那次 flush 是否真的执行"间接观测
   （把 `rememberCoroutineScope()` 挪进阅读器分支内部即应变红）。
   第 3 条是 Task 11 判定"无可执行断言"的那条，**instrumented 侧可能有办法，值得试；
   试不出来就如实记为仍无哨兵**。

### 另外两条设备侧待办

- **真机（唤醒态）instrumented 验证仍待一次运行**（Task 10 park 项）。
  另记录：13 次会话中出现 **1 次 `AppNotIdleException` flake**，(E) 是唯一依赖 Espresso idling 的断言。
- **窗口默认尺寸 `1080x640` 与正文字号 `20.dp` 是校准项，不是禁改项**（spec 7.6 要求真机校准）。
  校准结论要写进验收报告。

### 写 Compose instrumented 测试时踩过的两个坑

- 只 `waitForIdle()` **等不到正文布局** —— 改用 `waitUntil`。
- 多 density 循环里**不清 `probe.layout` 会反复比对同一组数**；
  清了之后又暴露"第一档 density 与初值相同 ⇒ 无新布局 pass ⇒ `ComposeTimeoutException`"。
