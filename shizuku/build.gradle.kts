plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.faisel.installkit.shizuku"
    defaultConfig {
        minSdk = 24
    }
}

dependencies {
    api(project(":privileged"))
    api(libs.shizuku.api)
    implementation(libs.shizuku.provider)
}
