import org.jetbrains.kotlin.gradle.dsl.JvmTarget
plugins { kotlin("jvm") }
kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
dependencies {
    implementation("com.googlecode.plist:dd-plist:1.28")
    testImplementation(kotlin("test"))
}
tasks.test { useJUnitPlatform() }
// Runs the phone's real code on this Mac: ./gw :core:devPhone --args="CODE [file to send]"
tasks.register<JavaExec>("devPhone") {
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "macdrop.DevPhoneKt"
    standardInput = System.`in`
}
