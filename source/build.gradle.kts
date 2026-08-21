plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "tech.illusion.inkspace.source"
    compileSdk = 35
    defaultConfig {
        minSdk = 35
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
}

dependencies {
    // `StorageAccess.real()` 是本模块唯一碰 `android.os.Environment` 的地方，由 android.jar
    // 提供（compileOnly 语义，AGP 自带）。除此之外 :source 的 main 源码不用任何 Android API,
    // 所以整个模块可以纯 JVM 测（TemporaryFolder + 注入的 opener），不需要设备。

    testImplementation(libs.junit)
    // `LocalFileSource` 的 list/open/copyTo/probeReadable 都是 `suspend`（照 spec §6 的原文），
    // 测试用 `runTest` 驱动，所以直接声明 coroutines-test 而不是靠传递依赖。
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

// 七条 exclude（五条 Compose 分叉件 + material + material3）。
//
// ⚠️ `configurations.all` **不跨工程**，所以每个 Android 模块都得自己写一遍；`exclude(group=)`
// 是精确匹配，material 与 material3 是两个 group，一条挡不住另一条。完整的因果链、
// 双向对照数据（922 个 material class 定义 vs 0）与 dependencyInsight 输出记在
// app/build.gradle.kts 的同一段注释里，不在这里重复。
//
// ★ 本模块的口径与 :app 不同的一点：:source **当前一个 Compose 构件都不引**
// （`debugRuntimeClasspath` 实测只有 `kotlin-stdlib:2.1.20 -> annotations:13.0`，两行），
// 所以这七条全部是**前向护栏**，不是"现在拦住了什么"。
//
// 于是"有 exclude → 0"这个观测**本身零鉴别力**（无 exclude 也是 0，因为根本没有来源）。
// 护栏有效性由**阳性对照**证明：临时在本文件加一条
// `implementation("androidx.compose.material3:material3:1.4.0")`，再跑
// `:source:dependencies --configuration debugRuntimeClasspath`：
//
//   有 exclude → 含 "androidx.compose" 的行 **0**
//   无 exclude → **119** 行（material3 + material3-android + runtime/animation/ui 全套传递件）
//
// 实测于 M2 Task 2，探针与 `if (false)` 包裹都已还原（本文件不含 MUTATION 残留）。
//
// 对照 :data：它同样不引 Compose，但**没有**写这七条。那是既有状态，本任务不动它
// （改它属于 :data 的范围，且 M2 计划 Global Constraint 2 只要求"新建的 :source 补齐全部七条"）。
configurations.all {
    exclude(group = "androidx.compose.ui", module = "ui")
    exclude(group = "androidx.compose.ui", module = "ui-graphics")
    exclude(group = "androidx.compose.ui", module = "ui-text")
    exclude(group = "androidx.compose.foundation", module = "foundation")
    exclude(group = "androidx.compose.foundation", module = "foundation-android")
    exclude(group = "androidx.compose.material")
    exclude(group = "androidx.compose.material3")
}
