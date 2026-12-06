plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.faisel.installkit"
}

dependencies {
    api(libs.coroutines.android)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20250517")
}
