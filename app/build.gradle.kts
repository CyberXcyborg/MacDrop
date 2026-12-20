import org.jetbrains.kotlin.gradle.dsl.JvmTarget
plugins { id("com.android.application"); kotlin("android") }
android {
    namespace = "local.macdrop"
    compileSdk = 36
    defaultConfig { applicationId = "local.macdrop"; minSdk = 29; targetSdk = 36; versionCode = 1; versionName = "1.0" }
    // shortcut: signed with this computer's debug key, make a real key before publishing to a store
    buildTypes { release { signingConfig = signingConfigs["debug"] } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }
dependencies { implementation(project(":core")) }
