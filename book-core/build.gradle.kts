import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

// NOTE: intentionally NOT `jvmToolchain(11)`. The repo has no JDK 11 installed and
// `:app` already targets 11 bytecode from the host JDK via `kotlinOptions.jvmTarget`.
// This keeps every module on the same "build with host JDK, emit 11 bytecode" model.
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    implementation("com.github.albfernandez:juniversalchardet:2.4.0")
    testImplementation("junit:junit:4.13.2")
}
