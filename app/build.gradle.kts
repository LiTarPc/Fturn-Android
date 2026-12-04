import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Подпись release из keystore.properties (вне git). Нет файла - подпись через IDE.
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}

// One pin drives both the fetch task and the version shown in About.
val freeturnCoreProps = Properties().apply {
    rootProject.file("freeturn-core.properties").inputStream().use { load(it) }
}
val freeturnCoreVersion = freeturnCoreProps.getProperty("version")

val buildFreeturnCore = tasks.register<Exec>("buildFreeturnCore") {
    group = "build"
    description = "Verify and build the pinned TURN Android core"
    inputs.dir(rootProject.file(freeturnCoreProps.getProperty("source"))).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(rootProject.file("freeturn-core.properties"), rootProject.file("scripts/build-freeturn-core.py"))
    outputs.file(layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/libfreeturn.so"))
    outputs.file(layout.projectDirectory.file("src/main/jniLibs/.core-version"))
    outputs.file(layout.buildDirectory.file("generated/freeturnCoreAssets/freeturn-core.json"))
    workingDir(rootProject.projectDir)
    commandLine(if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3",
        rootProject.file("scripts/build-freeturn-core.py").absolutePath)
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(buildFreeturnCore) }

// The RAW version is independent of the Android app and the legacy TURN core.
val rawCoreProps = Properties().apply {
    rootProject.file("raw-core.properties").inputStream().use { load(it) }
}
val rawCoreVersion = rawCoreProps.getProperty("version")
val buildRawCore = tasks.register<Exec>("buildRawCore") {
    group = "build"
    description = "Verify and build the pinned RAW Android core"
    inputs.dir(rootProject.file(rawCoreProps.getProperty("source"))).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(rootProject.file("raw-core.properties"), rootProject.file("scripts/build-raw-core.py"))
    outputs.file(layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/libfturnraw.so"))
    outputs.file(layout.buildDirectory.file("generated/rawCoreAssets/raw-core.json"))
    workingDir(rootProject.projectDir)
    commandLine(if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3",
        rootProject.file("scripts/build-raw-core.py").absolutePath)
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(buildRawCore) }

val verifyLibbox = tasks.register<Exec>("verifyLibbox") {
    group = "verification"
    description = "Reject stale libbox binaries without the verified SOCKS UDP lifecycle patch"
    inputs.files(rootProject.file("app/libs/libbox.aar"), rootProject.file("scripts/verify-libbox.py"))
    workingDir(rootProject.projectDir)
    commandLine(if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3",
        rootProject.file("scripts/verify-libbox.py").absolutePath,
        "--report", layout.buildDirectory.file("reports/libbox-provenance.json").get().asFile.absolutePath)
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(verifyLibbox) }

// RAW debug installs have their own Android data and VPN permission.
val rawBuild = providers.gradleProperty("rawBuild").map { it.toBooleanStrict() }.orElse(false).get()

val prepareRouterSetupAssets by tasks.registering(Copy::class) {
    from(rootProject.file("scripts/router")) {
        include("fturn-fou-auto.sh", "fturn-fou-auto.init", "fturn-router-common.sh", "fturn-router", "install-fturn-router.sh")
    }
    into(layout.buildDirectory.dir("generated/routerSetupAssets/router-setup"))
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(prepareRouterSetupAssets) }

val preparePowObserverAssets by tasks.registering(Copy::class) {
    from(rootProject.file("third_party/freeturn-core/internal/provider/vk/internal/captcha/manual/inject.js")) { rename { "turn-inject.js" } }
    from(rootProject.file("third_party/raw-core/internal/provider/vk/internal/captcha/manual/inject.js")) { rename { "raw-inject.js" } }
    into(layout.buildDirectory.dir("generated/powObserverAssets"))
}
tasks.matching { it.name == "preDebugBuild" }.configureEach { dependsOn(preparePowObserverAssets) }

// Optional local fixture is packaged in debug only; release never contains a test executable.
val powFixtureBinary = providers.gradleProperty("powFixtureBinary")
if (powFixtureBinary.isPresent) {
    val preparePowFixture by tasks.registering(Copy::class) {
        from(powFixtureBinary.get())
        rename { "libpowfixture.so" }
        into(layout.buildDirectory.dir("generated/powFixtureJni/arm64-v8a"))
    }
    tasks.matching { it.name == "preDebugBuild" }.configureEach { dependsOn(preparePowFixture) }
}

android {
    namespace = "com.freeturn.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.litar.freeturn"
        resValue("string", "shortcut_target_package", "com.litar.freeturn")
        resValue("string", "raw_core_version", rawCoreVersion)
        resValue("string", "freeturn_core_version", freeturnCoreVersion.removePrefix("v"))
        // Native VPN integration targets Android API 24 or newer.
        testInstrumentationRunner = providers.gradleProperty("vpnFixtureRunner").orElse("com.freeturn.app.testing.CaptchaFixtureInstrumentation").get()
        minSdk = 24
        targetSdk = 37
        versionName = "4.5.0" // x-release-please-version
        // Производный от versionName (M*10000+m*100+p) - release-please бампит только строку версии
        versionCode = versionName!!.split(".").let { (ma, mi, pa) ->
            ma.toInt() * 10000 + mi.toInt() * 100 + pa.substringBefore("-").toInt()
        }
    }

    sourceSets["debug"].assets.srcDir(layout.buildDirectory.dir("generated/powObserverAssets").get().asFile)
    if (powFixtureBinary.isPresent) sourceSets["debug"].jniLibs.srcDir(layout.buildDirectory.dir("generated/powFixtureJni").get().asFile)
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/routerSetupAssets").get().asFile)
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/rawCoreAssets").get().asFile)
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/freeturnCoreAssets").get().asFile)

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    packaging {
        resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        jniLibs.useLegacyPackaging = true
        // RAW is a Go PIE executable, preserve the tested binary byte-for-byte.
        jniLibs.keepDebugSymbols += setOf("**/libfturnraw.so", "**/libfreeturn.so", "**/libpowfixture.so")
        // WireGuard dependency is used only for its wg-quick parser.
        jniLibs.excludes += setOf("**/libwg-go.so", "**/libwg-quick.so", "**/libwg.so")
    }

    buildFeatures {
        compose = true
        resValues = true
        buildConfig = true
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = if (rawBuild) ".raw.routerip" else ".routerip"
            versionNameSuffix = if (rawBuild) "-raw-router-ip-debug" else "-router-ip-debug"
            resValue("string", "app_name", if (rawBuild) "Fturn RAW IP-туннель TEST" else "Fturn IP-туннель TEST")
            resValue("string", "shortcut_target_package", if (rawBuild) "com.litar.freeturn.raw.routerip" else "com.litar.freeturn.routerip")
        }
        release {
            if (providers.gradleProperty("previewBuild").orNull == "true") versionNameSuffix = "-debug"
            resValue("string", "app_name", "Fturn")
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // WireGuard tunnel-либа использует java.time, поэтому нужен desugaring.
        isCoreLibraryDesugaringEnabled = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

composeCompiler {
    if (project.findProperty("composeReports") == "true") {
        reportsDestination = layout.buildDirectory.dir("compose_reports")
        metricsDestination = layout.buildDirectory.dir("compose_metrics")
    }
}

dependencies {
    implementation(files("libs/libbox.aar"))
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.jsch)
    implementation(libs.bouncycastle)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.wireguard.tunnel)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.webkit)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.adaptive.nav.suite)

    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.koin.androidx.compose)
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mlkit.barcode.scanning)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.kotlinxCoroutinesTest)
}

/**
 * Тянет нативное ядро из релизов free-turn-proxy в jniLibs (папка вне git).
 * Ассет релиза без расширения: client-android-arm64, кладётся как libfreeturn.so.
 */
abstract class FetchFreeturnCore : DefaultTask() {
    @get:Input
    abstract val repo: Property<String>

    /** "latest" или конкретный тег/версия ("2.1.0", "v2.1.0"). */
    @get:Input
    abstract val version: Property<String>

    /** ABI -> имя ассета в релизе. */
    @get:Input
    abstract val assetNames: MapProperty<String, String>

    @get:Input
    @get:Optional
    abstract val token: Property<String>

    /** Вне build/ - переживает clean, общий на все проекты. */
    @get:Internal
    abstract val cacheDir: DirectoryProperty

    @get:OutputDirectory
    abstract val jniLibsDir: DirectoryProperty

    @TaskAction
    fun fetch() {
        val libs = jniLibsDir.get().asFile
        val stamp = File(libs, ".core-version")
        val installed = if (stamp.isFile) stamp.readText().trim() else null
        val allPresent = assetNames.get().keys.all { File(libs, "$it/libfreeturn.so").isFile }

        val tag = try {
            resolveTag()
        } catch (e: Exception) {
            // Оффлайн со скачанным ядром - не повод ронять сборку
            if (allPresent && installed != null) {
                logger.warn("FreeTurn core: не удалось узнать версию (${e.message}), оставляю $installed")
                return
            }
            throw GradleException("FreeTurn core: не удалось определить версию из ${repo.get()}: ${e.message}", e)
        }

        if (tag == installed && allPresent) {
            didWork = false
            return
        }

        val base = "https://github.com/${repo.get()}/releases/download/$tag"
        val cache = File(cacheDir.get().asFile, tag).apply { mkdirs() }
        val sums = cachedFile(File(cache, "checksums.txt"), "$base/checksums.txt")
            .readLines()
            .mapNotNull { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.size == 2) p[1].removePrefix("*") to p[0] else null
            }.toMap()

        assetNames.get().forEach { (abi, asset) ->
            val expected = sums[asset]
            if (expected == null) {
                throw GradleException("FreeTurn core: $asset нет в checksums.txt релиза $tag ($abi)")
            }
            val src = cachedFile(File(cache, asset), "$base/$asset")
            val actual = sha256(src)
            if (!actual.equals(expected, ignoreCase = true)) {
                src.delete()
                throw GradleException("FreeTurn core: sha256 $asset не сошёлся ($actual != $expected)")
            }
            val dst = File(libs, "$abi/libfreeturn.so")
            dst.parentFile.mkdirs()
            src.copyTo(dst, overwrite = true)
        }

        stamp.writeText(tag)
        logger.lifecycle("FreeTurn core: $tag -> ${libs.path}")
    }

    private fun resolveTag(): String {
        val v = version.get().trim()
        if (!v.equals("latest", ignoreCase = true)) return if (v.startsWith("v")) v else "v$v"
        val json = String(
            httpGet("https://api.github.com/repos/${repo.get()}/releases/latest", "application/vnd.github+json"),
            Charsets.UTF_8
        )
        return Regex("\"tag_name\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1)
            ?: throw GradleException("нет tag_name в ответе GitHub API")
    }

    private fun cachedFile(dest: File, url: String): File {
        if (dest.isFile && dest.length() > 0) return dest
        val tmp = File(dest.parentFile, "${dest.name}.part")
        tmp.writeBytes(httpGet(url, "application/octet-stream"))
        tmp.renameTo(dest)
        return dest
    }

    private fun httpGet(url: String, accept: String): ByteArray {
        var current = URI(url).toURL()
        repeat(6) {
            val conn = (current.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 30_000
                readTimeout = 300_000
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "freeturn-android-build")
                // Токен только на github.com - на редиректе в CDN он ломает подписанный URL
                val t = token.orNull
                if (!t.isNullOrBlank() && current.host.endsWith("github.com")) {
                    setRequestProperty("Authorization", "Bearer $t")
                }
            }
            try {
                when (val code = conn.responseCode) {
                    in 200..299 -> return conn.inputStream.use { it.readBytes() }
                    301, 302, 303, 307, 308 -> {
                        val loc = conn.getHeaderField("Location")
                            ?: throw GradleException("редирект без Location на $current")
                        current = URI(current.toURI().resolve(loc).toString()).toURL()
                    }
                    else -> throw GradleException("HTTP $code на $current")
                }
            } finally {
                conn.disconnect()
            }
        }
        throw GradleException("слишком много редиректов на $url")
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

val fetchFreeturnCore = tasks.register<FetchFreeturnCore>("fetchFreeturnCore") {
    description = "Качает нативное ядро из релизов free-turn-proxy в jniLibs"
    group = "build"
    repo.set(providers.gradleProperty("freeturnCoreRepo").orElse(freeturnCoreProps.getProperty("repo")))
    version.set(freeturnCoreVersion)
    assetNames.set(mapOf("arm64-v8a" to "client-android-arm64"))
    token.set(providers.environmentVariable("GITHUB_TOKEN"))
    cacheDir.set(layout.dir(provider { File(gradle.gradleUserHomeDir, "caches/freeturn-core") }))
    jniLibsDir.set(layout.projectDirectory.dir("src/main/jniLibs"))
    // Версия резолвится в рантайме - актуальность решает stamp-файл внутри таски
    outputs.upToDateWhen { false }
}

// В debug ядро подкладывается руками, поэтому по умолчанию качаем только на release.
// matching, а не named - таски вариантов AGP создаёт позже конфигурации скрипта.
val coreFetchHook = when (providers.gradleProperty("coreFetch").orNull ?: "none") {
    "none" -> null
    "all" -> "preBuild"
    else -> "preReleaseBuild"
}
if (coreFetchHook != null) {
    tasks.matching { it.name == coreFetchHook }.configureEach { dependsOn(fetchFreeturnCore) }
}
