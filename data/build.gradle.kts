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
}
