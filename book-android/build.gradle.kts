plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "tech.illusion.inkspace.book.android"
    compileSdk = 35
    defaultConfig {
        minSdk = 35
        // androidTest 用：ComposeLineBreaker 的契约只能对着真实 TextMeasurer 验证，
        // 见 src/androidTest 下的 ComposeLineBreakerContractTest。
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
    buildFeatures { compose = true }

    // 双平台一致性向量：与 `:book-core` 的 `test` 源集**共用同一份源码**。
    // 这个跨模块 srcDir 是刻意的，不是偷懒——向量的价值全在"两边断的是同一个期望值"，
    // 复制成两份就会各自漂移，而漂移的症状恰好是两套测试都全绿。
    // 详见 ../book-core/src/crossPlatformTest/kotlin/.../PlatformWhitespaceVectors.kt 的 KDoc。
    sourceSets.getByName("androidTest") {
        kotlin.srcDir("../book-core/src/crossPlatformTest/kotlin")
    }
}

configurations.all {
    exclude(group = "androidx.compose.ui", module = "ui")
    exclude(group = "androidx.compose.ui", module = "ui-graphics")
    exclude(group = "androidx.compose.ui", module = "ui-text")
    exclude(group = "androidx.compose.foundation", module = "foundation")
    exclude(group = "androidx.compose.foundation", module = "foundation-android")
    // 全局硬约束：UI 只用 SpatialUI（com.pico.spatial.ui.*）+ PicoTheme。
    // 这两条与 :app 里的同名护栏一致，但**必须在本模块也写一遍**：configurations.all 只作用于
    // 本工程，`:app` 的 exclude 管不到 `:book-android` 自己的编译类路径。
    // 两条都要：`exclude(group = ...)` 是精确匹配，挡了 androidx.compose.material 并不会顺带挡住
    // androidx.compose.material3——它是另一个 group。
    //
    // **本模块这两条与 `:app` 的性质不同：这里是前向护栏，当前空转。** Task 8 双向对照实测：
    // `:book-android` 的 debugCompileClasspath / debugRuntimeClasspath /
    // debugAndroidTestCompileClasspath 在**有/无** exclude 下都是 **0 条** material*——本模块只依赖
    // spatial-ui-foundation / spatial-ui-design，没有 ui-tooling 那条 runtime 传递链。
    // 而 `:app` 的 material exclude 是**承重**的（无它则 922 个 material 类进 APK），详见
    // `:app/build.gradle.kts` 同处注释，不要把两者混为一谈。
    //
    // 有效性正对照：在本模块显式声明 material:1.7.8 + material3:1.4.0，带 exclude 时两者都进不了
    // classpath，去掉 exclude 时立刻出现（含 material-ripple 等传递件）。
    exclude(group = "androidx.compose.material")
    exclude(group = "androidx.compose.material3")
}

dependencies {
    api(project(":book-core"))
    implementation(platform(libs.spatial.bom))
    implementation(libs.spatial.ui.foundation)
    implementation(libs.spatial.ui.design)

    // 本模块的**JVM 单测**（src/test）。这里只能测不碰 Compose 运行时的判据本体：
    // `renderPage` 需要一个真实的 ComposeLineBreaker（TextMeasurer + Density），
    // 纯 JVM 下构造不出来，所以整页渲染仍归 androidTest。
    // 当前唯一的住户是 PageRendererSegmentTest——它钉住 `segmentText` 那层 clamp，
    // 而 ComposeLineBreaker.breakLines "不 clamp 平台返回值"那条论证正压在那层 clamp 上
    // （见两处 KDoc 互相点名的那一段）。放在 JVM 侧是刻意的：这个哨兵必须在**没有设备**时
    // 也会红，否则它就和被它取代的那句"没有哨兵"一样不算护栏。
    testImplementation(libs.junit)

    androidTestImplementation(platform(libs.spatial.bom))
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
