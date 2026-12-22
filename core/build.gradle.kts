plugins {
    kotlin("jvm")
    `java-library`
}

val gdxVersion: String by project

kotlin {
    jvmToolchain(17)
}

dependencies {
    api("com.badlogicgames.gdx:gdx:$gdxVersion")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "3g" // the real-data tests (map graph, supply, economy) outgrew the 512 MB default
    // profiling: CW_JFR=path.jfr records a Java Flight Recorder profile of the test run
    System.getenv("CW_JFR")?.let { jvmArgs("-XX:StartFlightRecording=filename=$it,settings=profile,jdk.ExecutionSample#period=1ms") }
    // Tests may READ the user's install directly; they skip when it is absent.
    systemProperty(
        "cw.dataRoot",
        System.getProperty("cw.dataRoot") ?: (findProperty("cw.dataRoot") as String?)
            ?: System.getenv("CW_DATA_ROOT") ?: ""
    )
}
