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
    // 有效性与"当前是否真有东西被挡掉"的实测结论见 :app/build.gradle.kts 同处的注释。
    exclude(group = "androidx.compose.material")
    exclude(group = "androidx.compose.material3")
}

dependencies {
    api(project(":book-core"))
    implementation(platform(libs.spatial.bom))
    implementation(libs.spatial.ui.foundation)
    implementation(libs.spatial.ui.design)

    androidTestImplementation(platform(libs.spatial.bom))
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
