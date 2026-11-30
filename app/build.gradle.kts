import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.agp.app)
    // AGP 9 内置 Kotlin：不再 apply org.jetbrains.kotlin.android，与 HonorShadeClock 同款。
    alias(libs.plugins.composeCompiler)
}

// 发布签名密钥库。*.jks 在 .gitignore 里，克隆仓库后该文件默认不存在；
// 构建脚本据此回退到 debug 签名，保证 assembleRelease 仍能产出可安装的 APK。
// CI 通过环境变量 WETYPEINLINE_KEYSTORE_FILE 指向 secrets 解码出的密钥库，
// 并用 WETYPEINLINE_STORE_PASSWORD / WETYPEINLINE_KEY_ALIAS /
// WETYPEINLINE_KEY_PASSWORD 注入凭据。
val releaseKeystore = System.getenv("WETYPEINLINE_KEYSTORE_FILE")
    ?.takeIf { it.isNotBlank() }?.let { file(it) }
    ?: file("signing/wetypeinline.jks")

android {
    namespace = "io.github.yuxiximyxx.wetypeinline"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.yuxiximyxx.wetypeinline"
        minSdk = 34   // Android 14（MagicOS 8 起，与 HonorShadeClock 一致）
        targetSdk = 35
        versionCode = 5
        versionName = "1.1.0"
    }

    signingConfigs {
        create("release") {
            storeFile = releaseKeystore
            storePassword = System.getenv("WETYPEINLINE_STORE_PASSWORD") ?: "wetypeinline2026"
            keyAlias = System.getenv("WETYPEINLINE_KEY_ALIAS") ?: "wetypeinline"
            keyPassword = System.getenv("WETYPEINLINE_KEY_PASSWORD") ?: "wetypeinline2026"
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            multiDexEnabled = true
            signingConfig = if (releaseKeystore.exists()) {
                signingConfigs.getByName("release")
            } else {
                println("WeTypeInline: 未找到 $releaseKeystore，assembleRelease 将使用 debug 签名")
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    dependenciesInfo.includeInApk = false

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(JavaVersion.VERSION_21.majorVersion)
        }
    }

    kotlin {
        jvmToolchain(JavaVersion.VERSION_21.majorVersion.toInt())
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    tasks.withType<com.android.build.gradle.internal.tasks.CheckAarMetadataTask>().configureEach {
        enabled = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/**.version"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            excludes += "okhttp3/**"
            excludes += "kotlin/**"
            excludes += "org/**"
            excludes += "**.properties"
            excludes += "**.bin"
            excludes += "kotlin-tooling-metadata.json"
        }
    }
}

/**
 * 打包后校验传统 Xposed 模块声明：assets/xposed_init 必须存在且指向模块入口类。
 * 该文件一旦被打包规则吞掉，LSPosed 就识别不到模块，而构建仍会「成功」——强制校验。
 */
val verifyXposedModule = tasks.register("verifyXposedModule") {
    group = "verification"
    description = "校验 APK 内 assets/xposed_init 是否完整，防止 LSPosed 识别不到模块"

    val apkDirectory = layout.buildDirectory.dir("outputs/apk")

    doLast {
        val dir = apkDirectory.get().asFile
        val apks = if (dir.exists()) {
            dir.walkTopDown().filter { it.isFile && it.extension == "apk" }.toList()
        } else emptyList()

        if (apks.isEmpty()) {
            logger.warn("verifyXposedModule: $dir 下没有 APK，跳过校验")
            return@doLast
        }

        var failed = false
        for (apk in apks) {
            logger.lifecycle("verifyXposedModule: 检查 ${apk.name}")
            try {
                ZipFile(apk).use { zip ->
                    val init = zip.getEntry("assets/xposed_init")
                    if (init == null) {
                        failed = true
                        logger.error("  [FAIL] 缺少 assets/xposed_init —— LSPosed 不会把它识别为模块")
                    } else {
                        val entries = zip.getInputStream(init).bufferedReader()
                            .readLines().map { it.trim() }.filter { it.isNotEmpty() }
                        if (entries.isEmpty()) {
                            failed = true
                            logger.error("  [FAIL] assets/xposed_init 为空")
                        } else {
                            entries.forEach { logger.lifecycle("  [OK] 入口类: $it") }
                        }
                    }
                }
            } catch (error: Throwable) {
                failed = true
                logger.error("  [FAIL] 读取 ${apk.name} 失败: ${error.message}")
            }
        }

        if (failed) {
            throw GradleException(
                "verifyXposedModule 失败：APK 内的 Xposed 模块声明不完整，" +
                    "构建出的 APK 在 LSPosed 模块列表里不会出现。"
            )
        }
        logger.lifecycle("verifyXposedModule: 全部通过")
    }
}

tasks.matching { it.name.startsWith("assemble") }.configureEach {
    finalizedBy(verifyXposedModule)
}

configurations.configureEach {
    exclude(group = "androidx.lifecycle", module = "lifecycle-viewmodel-ktx")
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin" && requested.name.startsWith("kotlin-stdlib")) {
            useVersion("2.4.10")
            because("Must match Kotlin compiler version")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.5")

    // 传统 Xposed API（仅编译期引用，运行时由 LSPosed 提供）
    compileOnly("de.robv.android.xposed:api:82")

    // @SystemApi 的 InlineSuggestionRenderService 签名桩
    // （自制，见 stubs 目录；只参与编译，运行时用框架真类）
    compileOnly(files("stubs/hidden-api-stubs.jar"))

    // 内联建议 v1 样式构建（UiVersions / InlineSuggestionUi）：
    // 造请求时给填充服务校验样式版本与渲染芯片，缺它 Monica 不认
    implementation("androidx.autofill:autofill:1.3.0")

    // Compose BOM（2026.05.00，随 miuix 0.8.8 工具链对齐，同 HonorShadeClock）
    implementation(platform("androidx.compose:compose-bom:2026.05.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.compose.material3:material3")

    // Miuix UI（MIUIX 统一风格，小乐定版口径：自研软件一开始就用 miuix）
    implementation("top.yukonga.miuix.kmp:miuix:0.8.8")
    implementation("top.yukonga.miuix.kmp:miuix-icons:0.8.8")
}
