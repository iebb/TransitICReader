import java.io.ByteArrayOutputStream
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.net.URI
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Like iOS GoogleService-Info.plist: Firebase Analytics is configured only when the
// ignored google-services.json is present (CI restores it from a secret).
if (file("google-services.json").isFile) {
    apply(plugin = "com.google.gms.google-services")
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.inputStream().use(::load)
    }
}

fun localPropertyOrEnv(name: String): String? =
    localProperties.getProperty(name) ?: System.getenv(name)

val octopusLocalEnvironment = Properties().apply {
    val file = rootProject.projectDir.parentFile.resolve(".env")
    if (file.isFile) file.inputStream().use(::load)
}
val octopusEndpoint = (System.getenv("OCTOPUS_ENQUIRY_BASE_URL")
    ?: octopusLocalEnvironment.getProperty("OCTOPUS_ENQUIRY_BASE_URL") ?: "").trim().trimEnd('/')
if (octopusEndpoint.isNotEmpty()) {
    val uri = URI(octopusEndpoint)
    require(uri.scheme == "https" && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null &&
        uri.rawQuery == null && uri.rawFragment == null) {
        "OCTOPUS_ENQUIRY_BASE_URL must be an HTTPS URL without credentials, query, or fragment"
    }
}

val buildArm64Split = providers.gradleProperty("cardbal.abiSplit")
    .map { it.equals("true", ignoreCase = true) }
    .getOrElse(false)

// The git-signed GitHub APK, built and signed in CI rather than by Google Play, uses its own
// application ID so it installs beside, and never replaces, the Google Play app.
val gitSigned = providers.gradleProperty("cardbal.gitSigned")
    .map { it.equals("true", ignoreCase = true) }
    .getOrElse(false)

// Runs the instrumented tests against the R8 build (minifiedCheck) instead of debug. Only then does
// minifiedCheck also keep what the tests call in the app (traced below, still renamed) and get the
// test activity manifest; without it, minifiedCheck is exactly the release build.
val minifiedAndroidTest = providers.gradleProperty("cardbal.minifiedAndroidTest")
    .map { it.equals("true", ignoreCase = true) }
    .getOrElse(false)

val androidTestKeepRules = layout.buildDirectory.file("generated/androidTestKeep/keep.pro")

val appVersionName = providers.gradleProperty("transitic.versionName").orElse("2.8.2").get()
require(appVersionName.isNotBlank() && appVersionName == appVersionName.trim() &&
    appVersionName.none { it.isISOControl() }) {
    "transitic.versionName must be a nonempty version without surrounding whitespace or control characters"
}
val appVersionCodeText = providers.gradleProperty("transitic.versionCode").orElse("5").get()
val appVersionCode = appVersionCodeText.toIntOrNull()
require(appVersionCode != null && appVersionCode in 1..2_100_000_000 &&
    appVersionCodeText.matches(Regex("[0-9]+"))) {
    "transitic.versionCode must be an integer between 1 and 2100000000"
}

val stationAssetsDirectory = layout.buildDirectory.dir("generated/stationAssets")
val portableStationDirectory = layout.buildDirectory.dir("generated/portableStationAssets")

android {
    namespace = "ad.neko.cardbal.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "ad.neko.cardbal.android"
        if (gitSigned) applicationIdSuffix = ".gs"
        manifestPlaceholders["appLabel"] = if (gitSigned) "CardBal (GitHub)" else "CardBal"
        minSdk = 26
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "OCTOPUS_ENQUIRY_BASE_URL",
            "\"" + octopusEndpoint.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
    }

    splits {
        abi {
            isEnable = buildArm64Split
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    signingConfigs {
        create("release") {
            val storePath = localPropertyOrEnv("CARDBAL_UPLOAD_STORE_FILE")
            if (!storePath.isNullOrBlank()) {
                storeFile = rootProject.file(storePath)
                storePassword = localPropertyOrEnv("CARDBAL_UPLOAD_STORE_PASSWORD")
                keyAlias = localPropertyOrEnv("CARDBAL_UPLOAD_KEY_ALIAS")
                keyPassword = localPropertyOrEnv("CARDBAL_UPLOAD_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            val releaseSigningConfig = signingConfigs.getByName("release")
            if (releaseSigningConfig.storeFile != null) {
                signingConfig = releaseSigningConfig
            }
            // R8: shrink, optimize and obfuscate the code; drop unused resources (the station
            // data are assets, which are never shrunk). Upload mapping.txt with each build.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // The release build signed with the debug key, to install and test the R8 output
        // without the upload key. Never uploaded or published.
        create("minifiedCheck") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            if (minifiedAndroidTest) proguardFile(androidTestKeepRules.get().asFile)
        }
    }

    if (minifiedAndroidTest) testBuildType = "minifiedCheck"

    buildFeatures {
        buildConfig = true
        compose = true
    }

    sourceSets.getByName("main").assets.setSrcDirs(listOf(stationAssetsDirectory))
    sourceSets.getByName("main").res.srcDir("../../data/stations/routes")
    sourceSets.getByName("test").resources.srcDir("../../tests/runtime/fixtures")
    sourceSets.getByName("test").resources.srcDir("../../data/development")
    sourceSets.getByName("test").resources.srcDir("../../data/stations")
    sourceSets.getByName("androidTest").resources.srcDir("../../tests/runtime/fixtures")
    sourceSets.getByName("androidTest").resources.srcDir("../../data/development")

    lint {
        disable += "NullSafeMutableLiveData"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("org.maplibre.gl:android-sdk:12.3.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.1")
    // 34.10.0 is the newest BoM whose Analytics (23.0.0) Kotlin 2.0.21 can compile against;
    // Analytics 23.2.0+ ships Kotlin 2.2+ metadata. Raise it together with the Kotlin plugin.
    implementation(platform("com.google.firebase:firebase-bom:34.10.0"))
    implementation("com.google.firebase:firebase-analytics")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    if (minifiedAndroidTest) add("minifiedCheckImplementation", "androidx.compose.ui:ui-test-manifest")
}

val prepareStationAssets by tasks.registering(Exec::class) {
    val repositoryRoot = rootProject.projectDir.parentFile
    val python = providers.gradleProperty("transitic.python").orElse("python3")
    val sourceOverride = providers.environmentVariable("CARDBAL_STATIONS_SOURCE").orElse("")
    workingDir(repositoryRoot)
    inputs.files(fileTree(repositoryRoot) {
        include("data/stations/**", "data/boundaries/**")
        include("scripts/**/*.py", "scripts/**/*.json", "tools/**/*.py", "tools/**/*.json")
        exclude("**/__pycache__/**", "**/build/**", "**/dist/**", "**/.git/**")
    })
    inputs.property("stationSourceOverride", sourceOverride)
    // An explicit contribution checkout may change without changing the pin.
    outputs.upToDateWhen { sourceOverride.get().isBlank() }
    outputs.dir(stationAssetsDirectory)
    outputs.dir(portableStationDirectory)
    commandLine(python.get(), "scripts/build_cross_platform_station_assets.py",
        "--source", "csv", "--target", "all", "--no-sync-ios",
        "--android-assets", stationAssetsDirectory.get().asFile.absolutePath,
        "--portable-assets", portableStationDirectory.get().asFile.absolutePath)
    doLast {
        val required = setOf("JPStationCodes.csv", "JPBusCodes.csv", "jp_stations.sqlite",
            "tunion_stations.sqlite", "cardbal_transit.sqlite", "KOTRISTransportModes.json", "ClipperTransit.json", "manifest.json")
        required.forEach { name ->
            check(stationAssetsDirectory.get().file(name).asFile.isFile) {
                "Shared station build did not produce the required Android asset: $name"
            }
        }
        val directory = stationAssetsDirectory.get().asFile
        val actual = directory.walkTopDown().filter { it.isFile }
            .map { it.relativeTo(directory).invariantSeparatorsPath }.toSet()
        check(actual == required) {
            "Android station assets must contain only consumed files; unexpected: ${actual - required}"
        }
    }
}

// The instrumented tests call app and library code directly, which R8 removes or inlines in the
// shrunk app when nothing else uses it. R8's TraceReferences lists exactly what the test APK reaches
// in the app's classes (the debug build of the same sources) as keep rules that still allow
// renaming. Run it first, then the tests with -Pcardbal.minifiedAndroidTest=true.
abstract class TraceAndroidTestReferences : DefaultTask() {
    @get:Classpath abstract val appJars: ListProperty<RegularFile>
    @get:Classpath abstract val appDirectories: ListProperty<Directory>
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val testApk: RegularFileProperty
    @get:Classpath abstract val androidLibraries: ConfigurableFileCollection
    @get:Classpath abstract val r8: ConfigurableFileCollection
    @get:OutputFile abstract val keepRules: RegularFileProperty
    @get:Internal abstract val workDirectory: DirectoryProperty
    @get:Inject abstract val exec: ExecOperations

    @TaskAction
    fun trace() {
        // TraceReferences reads library and target classes from class files, not dex.
        val work = workDirectory.get().asFile.apply { deleteRecursively(); mkdirs() }
        val directoryJar = File(work, "app-classes.jar")
        ZipOutputStream(directoryJar.outputStream().buffered()).use { zip ->
            val written = HashSet<String>()
            appDirectories.get().map { it.asFile }.forEach { root ->
                root.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach { file ->
                    val name = file.relativeTo(root).invariantSeparatorsPath
                    if (written.add(name)) {
                        zip.putNextEntry(ZipEntry(name))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
        }
        val targets = appJars.get().map { it.asFile } + directoryJar
        val log = ByteArrayOutputStream()
        val result = exec.javaexec {
            classpath(r8)
            mainClass.set("com.android.tools.r8.tracereferences.TraceReferences")
            args("--keep-rules", "--allowobfuscation")
            androidLibraries.files.filter { it.isFile }.forEach { args("--lib", it.path) }
            targets.forEach { args("--target", it.path) }
            args("--source", testApk.get().asFile.path, "--output", keepRules.get().asFile.path)
            standardOutput = log
            errorOutput = log
            isIgnoreExitValue = true
        }
        // The test libraries reference a few things neither the app nor android.jar has (hidden
        // Instrumentation APIs, java.beans for Hamcrest's bean matchers); they are not called here.
        // Missing app classes would mean the app was not read, so the rules would be wrong.
        val output = log.toString()
        val missingApp = output.lines().filter { "Missing " in it && "ad.neko.cardbal." in it.substringBefore(" (referenced") }
        check(missingApp.isEmpty() && keepRules.get().asFile.length() > 0) {
            "TraceReferences failed (exit ${result.exitValue}):\n" + output.lines().take(40).joinToString("\n")
        }
        if (result.exitValue != 0) logger.info(output)
        val rules = keepRules.get().asFile.readText()
            // Kotlin names internal members after the module, which includes the build type
            // (decode$app_debug); the tests run against minifiedCheck (decode$app_minifiedCheck).
            .replace("\$app_debug", "\$app_minifiedCheck")
            // Library members the test libraries call keep their names: the test APK's own R8 pass
            // cannot always follow their renaming (synthesized Kotlin DefaultImpls methods).
            // CardBal's classes are still renamed, as in release.
            .replace(Regex("""(?m)^-keep,allowobfuscation (class|interface|enum|@interface) (?!ad\.neko\.cardbal\.)"""), "-keep $1 ")
        keepRules.get().asFile.writeText(rules)
    }
}

val traceAndroidTestReferences by tasks.registering(TraceAndroidTestReferences::class) {
    testApk.set(layout.buildDirectory.file("outputs/apk/androidTest/debug/app-debug-androidTest.apk"))
    dependsOn("assembleDebugAndroidTest")
    // android.jar, plus the optional android.test.* libraries that the AndroidX test runner calls.
    val androidJar = androidComponents.sdkComponents.bootClasspath.map { it.first().asFile }
    androidLibraries.from(androidJar, androidJar.map { jar ->
        jar.resolveSibling("optional").listFiles { file -> file.name.endsWith(".jar") }.orEmpty().toList()
    })
    r8.from(com.android.tools.r8.Version::class.java.protectionDomain.codeSource.location)
    keepRules.set(androidTestKeepRules)
    workDirectory.set(layout.buildDirectory.dir("tmp/traceAndroidTestReferences"))
}
androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
    variant.artifacts.forScope(com.android.build.api.variant.ScopedArtifacts.Scope.ALL)
        .use(traceAndroidTestReferences)
        .toGet(com.android.build.api.artifact.ScopedArtifact.CLASSES,
            TraceAndroidTestReferences::appJars, TraceAndroidTestReferences::appDirectories)
}
if (minifiedAndroidTest) {
    tasks.matching { it.name == "minifyMinifiedCheckWithR8" }.configureEach {
        doFirst {
            check(androidTestKeepRules.get().asFile.let { it.isFile && it.length() > 0 }) { "Run :app:traceAndroidTestReferences before -Pcardbal.minifiedAndroidTest=true" }
        }
    }
}

tasks.named("preBuild") {
    dependsOn(prepareStationAssets)
}
