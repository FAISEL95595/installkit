plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.faisel.installkit.root"
}

dependencies {
    api(project(":privileged"))
    implementation(libs.libsu.core)
    implementation(libs.libsu.service)
}
