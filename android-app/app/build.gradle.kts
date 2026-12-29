plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.0.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
    id("com.google.gms.google-services") version "4.4.2" apply false
}

if (file("google-services.json").exists()) apply(plugin = "com.google.gms.google-services")

val apiBase = providers.gradleProperty("apiBase").orElse("http://10.0.2.2:8787").get().trimEnd('/')
require(apiBase.matches(Regex("https://[a-zA-Z0-9.-]+(:[0-9]+)?(/brief)?|http://(10\\.0\\.2\\.2|127\\.0\\.0\\.1):[0-9]+")))

android {
    namespace = "cn.newsanalysis.brief"
    compileSdk = 35
    defaultConfig {
        applicationId = "cn.newsanalysis.brief"
        minSdk = 26
        targetSdk = 35
        versionCode = 19
        versionName = "0.9.10-dev"
        buildConfigField("String", "API_BASE", "\"$apiBase\"")
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.google.firebase:firebase-messaging:24.1.1")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
