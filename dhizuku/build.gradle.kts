plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.faisel.installkit.dhizuku"
    defaultConfig {
        minSdk = 23
    }
}

dependencies {
    api(project(":privileged"))
    api(libs.dhizuku.api)
}
