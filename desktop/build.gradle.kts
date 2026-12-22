plugins {
    kotlin("jvm")
    application
}

val gdxVersion: String by project

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation("com.badlogicgames.gdx:gdx-backend-lwjgl3:$gdxVersion")
    implementation("com.badlogicgames.gdx:gdx-platform:$gdxVersion:natives-desktop")
}

application {
    mainClass.set("io.cwmobile.desktop.DesktopLauncherKt")
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
    // Usage: ./gradlew :desktop:run -Pcw.dataRoot="E:/path/to/game"
    // every -Pcw.* project property becomes a system property of the same name (cw.screenshot, cw.panel, cw.landscript, cw.dumpGui...)
    for ((k, v) in project.properties) if (k.startsWith("cw.") && v is String) systemProperty(k, v)
}
