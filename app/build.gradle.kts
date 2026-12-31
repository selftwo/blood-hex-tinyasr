import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Dictation sound sets copied locally under resources/audio/sounds
val soundAssets = layout.buildDirectory.dir("generated/sounds/assets")
val prepareDictationSounds by tasks.registering(Sync::class) {
    val sets = listOf("classic", "signature", "click", "soft", "wood", "analog", "thock")
    val sounds = listOf("start", "stop", "done", "cancel", "error")
    from(rootProject.file("resources/audio/sounds")) {
        sets.forEach { set -> sounds.forEach { include("$set/$it.wav") } }
    }
    into(soundAssets.map { it.dir("sounds") })
}

// Release signing key (generated locally for S23 Ultra sideloading if not overridden by env)
val uploadProperties = providers.environmentVariable("HEX_ANDROID_KEYSTORE_PROPERTIES").orNull
    ?.let(::file) ?: rootProject.file("signing/keystore.properties")
val upload = Properties().apply {
    if (uploadProperties.isFile) uploadProperties.inputStream().use(::load)
}

android {
    namespace = "ly.anoma.hex"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        // Distinct applicationId so Blood Hex installs cleanly alongside Play Store Hex keyboard (Beta)
        applicationId = "ly.anoma.hex.blood"
        minSdk = 31
        targetSdk = 36
        versionCode = 100
        versionName = "1.0.0-blood-tinyasr"
        buildConfigField("String", "FEEDBACK_KEY", "\"\"")
        buildConfigField("boolean", "DIAGNOSTICS", "true")
        ndk { abiFilters += "arm64-v8a" }
        androidResources.localeFilters += listOf("en", "hi", "ml")
        externalNativeBuild.cmake {
            arguments += listOf("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            targets += listOf("hextinyasr")
        }
    }
    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
    }
    signingConfigs {
        create("releaseSign") {
            if (uploadProperties.isFile) {
                storeFile = upload.getProperty("storeFile")?.let { uploadProperties.parentFile.resolve(it) }
                storePassword = upload.getProperty("storePassword")
                keyAlias = upload.getProperty("keyAlias")
                keyPassword = upload.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        debug {
            buildConfigField("boolean", "DIAGNOSTICS", "true")
        }
        release {
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            if (uploadProperties.isFile) {
                signingConfig = signingConfigs.getByName("releaseSign")
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    sourceSets["debug"].java.srcDir("src/play/java")
    sourceSets["release"].java.srcDir("src/play/java")
    sourceSets["debug"].assets.srcDir("src/diagnostics/assets")
    sourceSets["release"].assets.srcDir("src/diagnostics/assets")
    packaging.resources.excludes += "DebugProbesKt.bin"
    packaging.dex.useLegacyPackaging = true
    packaging.jniLibs.useLegacyPackaging = false
    buildFeatures { compose = true; buildConfig = true }
    // Allow Deflate compression on TinyASR models, typing model, and sounds; native libs remain uncompressed & 16KB aligned.
    androidResources { noCompress += emptyList<String>() }
    sourceSets["main"].assets.srcDir(soundAssets)
    sourceSets["main"].assets.srcDir(rootProject.file("play/policy"))
    sourceSets["test"].resources.srcDir(rootProject.file("tests/fixtures/hex-words"))
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Strip 6 unneeded European typing models from release APK (English + Hinglish/Manglish QWERTY kept; src untouched for tests).
tasks.matching { it.name == "mergeReleaseAssets" }.configureEach {
    doLast {
        outputs.files.files.forEach { outDir ->
            val typingDir = outDir.resolve("typing")
            if (typingDir.isDirectory) {
                listOf("de", "es", "fr", "it", "nb", "pt").forEach { lang ->
                    listOf("hextm", "valid", "capitals").forEach { ext ->
                        typingDir.resolve("$lang.$ext").delete()
                    }
                }
            }
        }
    }
}

kotlin.compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }

val verifyInter by tasks.registering {
    val font = file("src/main/res/font/inter_variable.ttf")
    inputs.file(font)
    doLast {
        check(MessageDigest.getInstance("SHA-256").digest(font.readBytes()).joinToString("") { "%02x".format(it) }
            == "4989b125924991b90d05b2d16e0e388c48f7d5bb8b30539bbf9c755278d0ccaf") { "Inter v4.1 checksum mismatch" }
    }
}

val verifyTypingModels by tasks.registering {
    val dir = file("src/main/assets/typing")
    val names = listOf("en.hextm", "es.hextm", "de.hextm", "nb.hextm", "fr.hextm", "it.hextm", "pt.hextm", "en.valid",
        "es.valid", "de.valid", "nb.valid", "fr.valid", "it.valid", "pt.valid",
        "en.capitals", "es.capitals", "de.capitals", "fr.capitals", "it.capitals", "pt.capitals", "en.spellings")
    val manifest = dir.resolve("SHA256SUMS")
    inputs.files(names.map(dir::resolve) + manifest)
    doLast {
        val entries = manifest.readLines().map { it.trim().split(Regex("\\s+")) }.associate { it.last() to it.first() }
        check(entries.keys == names.toSet())
        for (name in names) {
            val actual = MessageDigest.getInstance("SHA-256").digest(dir.resolve(name).readBytes()).joinToString("") { "%02x".format(it) }
            check(entries[name] == actual) { "Unverified typing model: $name" }
        }
    }
}

tasks.named("preBuild").configure { dependsOn(prepareDictationSounds, verifyInter, verifyTypingModels) }

// Play Protect symbol safety check on every shipped native library
tasks.matching { it.name.matches(Regex("merge(Debug|Release)NativeLibs")) }.configureEach {
    val script = file("src/main/cpp/check-imports.cmake")
    val cmake = android.sdkDirectory.resolve("cmake/3.22.1/bin/cmake")
    val nm = android.ndkDirectory.resolve("toolchains/llvm/prebuilt").listFiles().orEmpty().map { it.resolve("bin/llvm-nm") }
    doLast {
        val tool = nm.first { it.canExecute() }
        val libraries = outputs.files.asFileTree.matching { include("**/*.so") }.files
        check(libraries.isNotEmpty()) { "No native libraries to check" }
        for (library in libraries) {
            val process = ProcessBuilder(cmake.path, "-DNM=${tool.path}", "-DLIB=${library.path}", "-P", script.path)
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { output.trim() }
        }
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.autofill:autofill:1.1.0")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.emoji2:emoji2-emojipicker:1.7.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
