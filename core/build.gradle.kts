plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")

    testImplementation("junit:junit:4.13.2")
}

tasks.register<JavaExec>("devServer") {
    group = "application"
    description = "Runs the real local game server with APK web assets for browser smoke tests"
    mainClass.set("ru.quiztv.core.DevServerMainKt")
    classpath = sourceSets["test"].runtimeClasspath
    workingDir = rootProject.projectDir
}

tasks.test {
    useJUnit()
    systemProperty("questions.dir", rootProject.file("app/src/main/assets/questions").absolutePath)
    systemProperty("web.dir", rootProject.file("app/src/main/assets/web").absolutePath)
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
