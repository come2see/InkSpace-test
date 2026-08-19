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
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    debugImplementation(libs.androidx.ui.tooling.preview)
}

configurations.all {
    exclude(group = "androidx.compose.ui", module = "ui")
    exclude(group = "androidx.compose.ui", module = "ui-graphics")
    exclude(group = "androidx.compose.ui", module = "ui-text")
    exclude(group = "androidx.compose.foundation", module = "foundation")
    exclude(group = "androidx.compose.foundation", module = "foundation-android")
    // 全局硬约束：UI 只用 SpatialUI（com.pico.spatial.ui.*）+ PicoTheme。
    //
    // **Task 8 实测更正（Task 2 的因果写错了）**：Task 2 说"该 material 由
    // androidx.compose.ui:ui-tooling 传递引入"。在 Compose 1.10.4 上**不成立**——把下面两条
    // exclude 全部删掉，`:app` 与 `:book-android` 的 compile/runtime classpath 上依然一个
    // androidx.compose.material* 都没有。ui-tooling 的 `PreviewActivity_androidKt` 确实**引用**
    // `material/ScaffoldKt`、`TextKt`、`FloatingActionButtonKt`（app-debug.apk 的 dex 里留着这 5 个
    // 悬空 type 引用、**0 个 class 定义**），但 ui-tooling 1.10.4 已不再**声明**对 material 的依赖，
    // 所以它本来就解析不进来。
    //
    // 因此这两条是**当前不起作用、但正确的前向护栏**。有效性由正对照实测：在 :book-android 显式写
    // implementation("androidx.compose.material:material") + material3，带 exclude 时两者都进不了
    // classpath，去掉 exclude 时两者立刻出现（含 material-ripple 等传递件）。
    exclude(group = "androidx.compose.material")
    // material3 是**另一个 group**，上面那条精确匹配挡不住它。补齐（Task 2 复审遗留缺口）。
    exclude(group = "androidx.compose.material3")
}
