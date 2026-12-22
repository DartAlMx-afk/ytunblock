import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersionName = "1.2.3"
val appVersionCode = 7

// Секреты подписи не хранятся в репозитории: local.properties (в .gitignore)
// или переменные окружения RELEASE_STORE_FILE / RELEASE_STORE_PASSWORD / ...
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun secret(name: String): String? =
    (localProps.getProperty(name) ?: System.getenv(name))?.takeIf { it.isNotBlank() }

// Сайт обновлений (только web-сборка). В публичной сборке адрес по умолчанию пуст —
// апдейтер выключен, чтобы не вшивать чужой приватный IP. Задайте WEB_UPDATE_URL
// в local.properties или переменной окружения (например, http://<ip-пк>:8080/update.json).
val webUpdateUrl = secret("WEB_UPDATE_URL") ?: ""

val releaseStoreFile = secret("RELEASE_STORE_FILE")

android {
    namespace = "ru.ytunblock.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "ru.ytunblock.app"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    // Только arm64 для телефона, arm64 + x86_64 для универсальной сборки
    // (эмулятор). ABI задаются в flavor: в defaultConfig их быть не должно,
    // иначе наборы объединятся и arm64-вариант потянет x86_64.
    flavorDimensions += "abi"

    productFlavors {
        create("arm64") {
            dimension = "abi"
            ndk {
                abiFilters.clear()
                abiFilters += "arm64-v8a"
            }
            buildConfigField("boolean", "WEB_SHELL", "false")
            buildConfigField("String", "UPDATE_URL", "\"\"")
        }
        create("universal") {
            dimension = "abi"
            ndk {
                abiFilters.clear()
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
            buildConfigField("boolean", "WEB_SHELL", "false")
            buildConfigField("String", "UPDATE_URL", "\"\"")
        }
        // Web-оболочка: m.youtube.com во встроенном WebView поверх туннеля.
        // Тот же applicationId и подпись, что у нативной сборки: один APK
        // обновляет установленное приложение, а не ставится вторым.
        create("web") {
            dimension = "abi"
            ndk {
                abiFilters.clear()
                // arm64 для телефонов/ТВ-приставок и x86_64 для эмулятора и
                // x86-боксов: libciadpi.so и libhev-socks5-tunnel.so есть для
                // обоих ABI, youtubedl-android несёт libpython для x86_64.
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
            buildConfigField("boolean", "WEB_SHELL", "true")
            buildConfigField("String", "UPDATE_URL", "\"$webUpdateUrl\"")
        }
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile)
                storePassword = secret("RELEASE_STORE_PASSWORD")
                keyAlias = secret("RELEASE_KEY_ALIAS")
                keyPassword = secret("RELEASE_KEY_PASSWORD")
                // V-Appstore/старые установщики проверяют JAR-подпись v1,
                // современные Android — v2/v3. Подписываем всеми тремя.
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            // JNI-биндинги hev-socks5-tunnel регистрируются по именам классов и
            // нативных методов — R8 может их сломать. Сознательно отключаем.
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            // applicationId совпадает с release, чтобы adb-команды были предсказуемы.
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        // libciadpi.so — это ELF-исполняемый файл, упакованный как .so.
        // Legacy packaging распаковывает jniLibs в nativeLibraryDir, откуда его
        // можно запустить через ProcessBuilder.
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
            )
        }
    }

    lint {
        abortOnError = false
        // lintVital подтягивает отдельный артефакт lint-gradle; для локальной
        // release-сборки он не нужен и ломает офлайн-сборку.
        checkReleaseBuilds = false
    }
}

// Имена файлов для android/dist: YtUnblock-android-1.2.0-arm64.apk и т.д.
// Публичный API VariantOutput в AGP 8.7 не даёт менять имя файла, поэтому
// используем legacy-хук applicationVariants (работает и на AGP 8.x).
@Suppress("DEPRECATION")
android {
    applicationVariants.all {
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                "YtUnblock-android-$appVersionName-${flavorName}.apk"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")

    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    // MediaSessionService: фоновое воспроизведение, уведомление с обложкой,
    // управление с экрана блокировки и из системы.
    implementation("androidx.media3:media3-session:1.4.1")
    // Плеер ходит в сеть через наш OkHttp-клиент с DoH-DNS.
    implementation("androidx.media3:media3-datasource-okhttp:1.4.1")

    // Сетевой слой: свой DNS (DoH), имена не зависят от системного резолвера.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    implementation("io.coil-kt:coil-compose:2.7.0")

    // yt-dlp wrapper (JitPack): 0.14.0 — последний тег, который JitPack собрал.
    implementation("com.github.yausername.youtubedl-android:library:0.14.0")
    implementation("com.github.yausername.youtubedl-android:ffmpeg:0.14.0")

    // Web-оболочка (flavor web): ProxyController для WebView.
    implementation("androidx.webkit:webkit:1.12.1")
}
