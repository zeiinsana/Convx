import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":catalog-presentation"))
    implementation(project(":innertube"))
    implementation(project(":playback-core"))
    implementation(project(":playback-data"))
    implementation(project(":playback-presentation"))
    implementation(project(":account-core"))
    implementation(project(":account-presentation"))
    implementation(project(":library-core"))
    implementation(project(":library-data"))
    implementation(libs.koin.compose)
    implementation(libs.room.runtime)
    implementation(libs.compose.runtime)
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui)
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.jna.platform)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

compose.desktop {
    application {
        mainClass = "com.convx.music.client.desktop.MainKt"

        nativeDistributions {
            // Exe/Msi need the WiX toolset on the build machine. `createDistributable`
            // (a portable app folder) needs nothing extra.
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            packageName = "Convx"
            packageVersion = "1.0.0"
            description = "Convx desktop (alpha)"
            vendor = "Convx"
            // Room's bundled SQLite, Ktor and NewPipe pull in JDK modules that jlink
            // would otherwise drop; the size cost is accepted for the alpha.
            includeAllModules = true
            // Files under resources/windows are copied next to the app; put ffmpeg.exe there.
            appResourcesRootDir.set(layout.projectDirectory.dir("resources"))

            windows {
                menuGroup = "Convx"
                shortcut = true
                upgradeUuid = "2e21a2c3-763b-4f03-878d-273fbb53a440"
            }
        }
    }
}
