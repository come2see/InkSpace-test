plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "tech.illusion.inkspace"
    compileSdk = 35

    defaultConfig {
        applicationId = "tech.illusion.inkspace"
        minSdk = 35
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters.add("arm64-v8a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":book-core"))
    implementation(project(":book-android"))
    implementation(project(":data"))
    // M2 Task 4：BookImporter 消费 FileSource / SourceEntry / SourcePath，生产接线要
    // LocalFileSource.localFile。用 implementation 而不是 api——:source 的类型只出现在
    // :app 内部（BookImporter 的构造参数），没有别的模块依赖 :app。
    implementation(project(":source"))
    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.spatial.bom))
    implementation(libs.spatial.core)
    implementation(libs.spatial.ui.platform)
    implementation(libs.spatial.ui.foundation)
    implementation(libs.spatial.ui.design)
    implementation(libs.spatial.ui.sense)
    implementation(libs.spatial.ui.tracking)
    debugImplementation(libs.androidx.ui.tooling)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    // ReaderViewModel 的 state 是 StateFlow、flush 是 suspend，所以直接用 coroutines。
    // 虽然 spatial-ui 的传递依赖里已经有它，仍显式声明：传递依赖的版本随 SDK 升级漂移，
    // 不该由它决定我们直接用的 API（与 :data 里同样的处理）。
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // AppRoot 的 ON_PAUSE 落盘用 androidx.lifecycle.compose.LocalLifecycleOwner。
    // 与上面同理：spatial-ui 的传递依赖里已经有它（实测解析到 2.10.0），仍显式声明。
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    // AppGraph 调 InkSpaceDatabase.get()，而它的返回类型继承 RoomDatabase。:data 把
    // room-runtime 声明为 implementation（不是 api），于是那个**父类型**不在这里的编译
    // classpath 上，Kotlin 报 "Cannot access 'RoomDatabase' which is a supertype of
    // 'InkSpaceDatabase'"。选择在这里补一份而不是把 :data 那条改成 api：改 api 会把整个
    // Room 表面积暴露给所有依赖 :data 的模块，而这里真正需要的只是能看见那个父类型。
    implementation("androidx.room:room-runtime:2.6.1")
    // M2 导入队列。选型论证见 docs/superpowers/plans/2026-08-21-inkspace-m2-import-loop.md
    // 「WorkManager 选型论证」；版本禁令（不许 2.11+，它会把 Room 顶到 2.7.0）见
    // gradle/libs.versions.toml 的 workManager 注释与 m2-preflight.md 的双向对照。
    implementation(libs.androidx.work.runtime.ktx)

    testImplementation(libs.junit)
    // ReaderViewModel 的状态机是纯逻辑（翻页边界、跨章、锚点定位、重排后保位），
    // 用假断行器 + 假 DAO 就能在纯 JVM 下确定性地测。
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    // 假 DAO 要实现 :data 的 ProgressDao（@Dao/@Insert/@Query 注解在接口上）并构造
    // ProgressEntity（@Entity）。:data 把 room-runtime 声明为 implementation，不传递到这里，
    // 所以测试类路径要自己拿一份，否则编译时解析不到那些注解类型。
    testImplementation("androidx.room:room-runtime:2.6.1")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    debugImplementation(libs.androidx.ui.tooling.preview)

    // PageSurface / ReaderScreen 的三件事只有 Compose 运行时才知道：`BasicText` 实收的
    // 约束宽是多少、排了几行、多高。靠推理会出错（本任务的 Critical-1 就是把一个条件句
    // 当成了事实），所以这一层必须有 instrumented 用例。
    //
    // 上面 configurations.all 里那些 exclude **不会**打断它：ui-test 链上的
    // androidx.compose.ui:ui 被 exclude 掉之后，同名包由 PICO 分叉版
    // com.pico.spatial.ui:ui-android 提供，`createComposeRule()` 正常工作（已在 PICO
    // 模拟器上实跑通过）。
    androidTestImplementation("androidx.compose.ui:ui-test-junit4-android:1.10.4")
    // createComposeRule() 需要一个 ComponentActivity，它在这个 manifest-only 产物里。
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.10.4")
    // 与 testImplementation 同理：instrumented 用例要实现 ProgressDao、构造 ProgressEntity。
    androidTestImplementation("androidx.room:room-runtime:2.6.1")
    // TestListenableWorkerBuilder / WorkManagerTestInitHelper：Task 10 用它在设备上驱动
    // ImportWorker 而不依赖真实调度。
    androidTestImplementation(libs.androidx.work.testing)
}

configurations.all {
    exclude(group = "androidx.compose.ui", module = "ui")
    exclude(group = "androidx.compose.ui", module = "ui-graphics")
    exclude(group = "androidx.compose.ui", module = "ui-text")
    exclude(group = "androidx.compose.foundation", module = "foundation")
    exclude(group = "androidx.compose.foundation", module = "foundation-android")
    // 全局硬约束：UI 只用 SpatialUI（com.pico.spatial.ui.*）+ PicoTheme。
    //
    // ⚠️ 下面这条 material exclude 是**承重护栏，删掉它 922 个 material 类立刻回到 APK**。
    // Task 8 实测（双向对照，`:app:dependencies` 不加 -q、变量加引号）：
    //
    //   配置                                    有 exclude   无 exclude
    //   :app  debugRuntimeClasspath                 0            3     ← material、
    //                                                                    material-icons-core、
    //                                                                    material-ripple（均 1.0.0）
    //   :app  debugCompileClasspath                 0            0
    //   :book-android debugCompileClasspath         0            0
    //   :book-android debugRuntimeClasspath         0            0
    //
    // 产物层面（解析 app-debug.apk 的 dex class_defs，不是 grep 压缩包）：
    //   无 exclude → androidx/compose/material/ 有 **922 个 class 定义**（AlertDialogKt、
    //                ScaffoldKt、TextKt …）；有 exclude → **0 个**。
    //
    // 来源链由 `:app:dependencyInsight --configuration debugRuntimeClasspath
    // --dependency androidx.compose.material:material` 指名，与 Task 2 记录的因果逐字一致：
    //   androidx.compose.material:material:1.0.0
    //   \--- androidx.compose.ui:ui-tooling-android:1.10.4
    //        \--- androidx.compose.ui:ui-tooling:1.10.4
    //             \--- debugRuntimeClasspath (requested androidx.compose.ui:ui-tooling)
    //
    // **但 Task 2 的"理由"有一处要更正**：material 只出现在 **runtime** classpath，
    // compileClasspath 上是 0（而 ui-tooling 本身在 compileClasspath 上有 28 处）。所以
    // "IDE 会把 MaterialTheme 当可用符号自动补全"**不成立**——它编译期根本不可见，
    // 真正的危害是 922 个类白占 APK 体积，且这批类是对 androidx Compose 1.0.0 编译的，
    // 运行时会链到 PICO 的分叉版（NoSuchMethodError 风险）。
    exclude(group = "androidx.compose.material")
    // material3 是**另一个 group**，上面那条精确匹配挡不住它。补齐（Task 2 复审遗留缺口）。
    // 与上面那条不同：material3 当前**没有任何传递来源**（有/无 exclude 都是 0），
    // 属于**前向护栏**——一旦将来有人直接依赖 material3 或某个传递件带进它，这条立刻生效。
    // 有效性由正对照实测：在 :book-android 显式声明 material3:1.4.0，带 exclude 时进不了
    // classpath，去掉 exclude 时立刻出现。
    exclude(group = "androidx.compose.material3")
}
