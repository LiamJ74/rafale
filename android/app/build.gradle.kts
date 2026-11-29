plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.liam.rafale"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.LiamJ74.rafale"
        minSdk = 31
        targetSdk = 35
        versionCode = 12
        versionName = "0.7.0"
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging { resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF") }
    // tests JVM : android.jar factice, les backends cloud n'en dépendent pas
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all { t ->
            // FTPS de test : certificat auto-signé du serveur local
            System.getenv("RAFALE_TRUSTSTORE")?.let {
                t.systemProperty("javax.net.ssl.trustStore", it)
                t.systemProperty("javax.net.ssl.trustStorePassword", "changeit")
            }
            t.testLogging { showStandardStreams = true; events("passed", "skipped", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
        }
    }
}

// Thèmes : source unique docs/themes.json, copiée telle quelle dans les assets à chaque build
abstract class ThemesAsset : DefaultTask() {
    @get:InputFile abstract val src: RegularFileProperty
    @get:OutputDirectory abstract val out: DirectoryProperty
    @TaskAction fun copy() { src.get().asFile.copyTo(out.get().file("themes.json").asFile, overwrite = true) }
}
val themesAsset = tasks.register<ThemesAsset>("themesAsset") { src.set(rootProject.file("../docs/themes.json")) }
androidComponents.onVariants { it.sources.assets?.addGeneratedSourceDirectory(themesAsset, ThemesAsset::out) }

dependencies {
    compileOnly("de.robv.android.xposed:api:82")

    implementation(platform("androidx.compose:compose-bom:2025.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.libtorrent4j:libtorrent4j:2.1.0-38")
    implementation("org.libtorrent4j:libtorrent4j-android-arm64:2.1.0-38")
    // stockages cloud : FTP/FTPS et SFTP/SCP
    implementation("commons-net:commons-net:3.11.1")
    implementation("com.github.mwiede:jsch:0.2.20")
    // extraction automatique : 7z (+ LZMA via xz) et RAR 4 (RAR5 non géré par junrar)
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")
    implementation("com.github.junrar:junrar:7.5.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
