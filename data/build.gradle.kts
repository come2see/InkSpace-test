plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

android {
    namespace = "tech.illusion.inkspace.data"
    compileSdk = 35
    defaultConfig {
        minSdk = 35
        // androidTest 用：Room 的 schema、类型映射与 @PrimaryKey REPLACE 只在真实 SQLite
        // 运行时才暴露，见 src/androidTest 下的 ProgressRoomRoundTripTest。
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }

    // MigrationTestHelper 从 **androidTest 的 assets** 里读导出的 schema JSON。
    // 不加这一条，helper 只会报 "Cannot find the schema file in the assets folder"。
    sourceSets {
        getByName("androidTest") { assets.srcDirs(files("$projectDir/schemas")) }
    }
}

// ⚠️ `exportSchema = true` 而**不配** `room.schemaLocation` 会让 KSP 持续报
// `Schema export directory was not provided to the annotation processor so we cannot
// export the schema.`（persistence-and-build.md §1.8 记过这条）。两者必须成对出现。
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    api(project(":book-core"))
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    // ProgressRepository 直接 import kotlinx.coroutines.sync.Mutex，所以显式声明而不是
    // 靠 room-ktx 传递进来——传递依赖的版本随 Room 升级漂移，不该由它决定我们直接用的 API。
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // ProgressRepository 的 record/flush 合并语义是纯逻辑，且 ProgressDao 是接口，
    // 用假 DAO 就能在纯 JVM 下确定性地测。
    testImplementation(libs.junit)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")

    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    // MigrationTestHelper（v1→v2 迁移用例）。只在 androidTest 上 —— 迁移只能在真实 SQLite 上测。
    androidTestImplementation("androidx.room:room-testing:2.6.1")
}
