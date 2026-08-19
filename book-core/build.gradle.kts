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
        // `jvmTarget` only caps the BYTECODE version; on a JDK 21 host the compiler
        // would still resolve JDK 12+ APIs (e.g. SequencedCollection.reversed()),
        // which compile fine here and then crash on Android at runtime.
        // `-Xjdk-release` uses the host JDK's ct.sym to also cap the visible API
        // surface at 11 — no JDK 11 install required. :book-core is pure JVM, so
        // it needs this; the Android modules compile against android.jar instead.
        freeCompilerArgs.add("-Xjdk-release=11")
    }
}

dependencies {
    implementation("com.github.albfernandez:juniversalchardet:2.4.0")
    testImplementation("junit:junit:4.13.2")
}
