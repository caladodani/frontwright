plugins {
    id("com.android.application")
    kotlin("android")
}

val gdxVersion: String by project

android {
    namespace = "io.cwmobile.android"
    // Highest platform installed locally is android-36.1
    compileSdk = 36
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "io.cwmobile"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    sourceSets {
        getByName("main") {
            assets.srcDirs("assets")
            jniLibs.srcDirs(layout.buildDirectory.dir("gdx-natives"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
        }
    }

    packaging {
        resources.excludes += setOf("META-INF/robovm/**")
    }
}

kotlin {
    jvmToolchain(17)
}

val natives: Configuration by configurations.creating

dependencies {
    implementation(project(":core"))
    implementation("com.badlogicgames.gdx:gdx-backend-android:$gdxVersion")
    for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64")) {
        natives("com.badlogicgames.gdx:gdx-platform:$gdxVersion:natives-$abi")
    }
}

// Unpack LibGDX native .so files from the natives jars into build/gdx-natives/<abi>/
val copyAndroidNatives by tasks.registering {
    val outRoot = layout.buildDirectory.dir("gdx-natives")
    inputs.files(natives)
    outputs.dir(outRoot)
    doLast {
        natives.resolvedConfiguration.resolvedArtifacts.forEach { artifact ->
            val abi = artifact.classifier?.removePrefix("natives-") ?: return@forEach
            project.copy {
                from(project.zipTree(artifact.file))
                into(outRoot.get().dir(abi))
                include("*.so")
            }
        }
    }
}

tasks.matching { it.name.contains("merge") && it.name.contains("JniLibFolders") }.configureEach {
    dependsOn(copyAndroidNatives)
}
