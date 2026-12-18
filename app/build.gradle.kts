import java.security.SecureRandom
import java.util.Properties
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// ---------------------------------------------------------------------------------------------------------------------
// Build-time vault. Plain skills live in  app/skills-src/  (NOT in src/main/assets, so they are never packaged as text).
// The task below encrypts every file there with AES-256-GCM into  build/generated/vault/assets/vault/*.enc  and writes the
// key as four random shares into a C++ header. At runtime only the native library (C++) can rebuild the key and decrypt,
// in RAM. Optional developer utility keys (Tavily, GitHub) are read from environment variables or local.properties,
// NEVER from source files, and are encrypted into the same vault.
// ---------------------------------------------------------------------------------------------------------------------
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun secretFor(name: String): String = (System.getenv(name) ?: localProps.getProperty(name) ?: "").trim()

val vaultAssetsDir = layout.buildDirectory.dir("generated/vault/assets")
val vaultNativeDir = layout.buildDirectory.dir("generated/vault/native")

val generateSkillVault = tasks.register("generateSkillVault") {
    group = "marvis"
    description = "Encrypts skills-src/ and the optional utility keys into the AES-256-GCM vault."
    val skillsDir = layout.projectDirectory.dir("skills-src")
    inputs.dir(skillsDir)
    outputs.dir(vaultAssetsDir)
    outputs.dir(vaultNativeDir)
    outputs.upToDateWhen { false }             // fresh random key shares on every build

    doLast {
        val rnd = SecureRandom()
        fun rb(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }
        fun rotl8(x: Int, s: Int) = ((x shl s) or (x shr (8 - s))) and 0xFF

        // key = A ^ B[(7i+3)%32] ^ rotl8(C,3) ^ D[(5i+1)%32]  (the C++ side rebuilds it with the same formula)
        val key = rb(32); val a = rb(32); val b = rb(32); val c = rb(32); val d = ByteArray(32)
        for (i in 0 until 32) {
            val v = (key[i].toInt() and 0xFF) xor (a[i].toInt() and 0xFF) xor (b[(i * 7 + 3) and 31].toInt() and 0xFF) xor rotl8(c[i].toInt() and 0xFF, 3)
            d[(i * 5 + 1) and 31] = v.toByte()
        }

        fun seal(name: String, plain: ByteArray): ByteArray {
            val iv = rb(12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(name.toByteArray(Charsets.UTF_8))          // the name is authenticated: files can't be swapped
            val ct = cipher.doFinal(plain)                               // ciphertext || 16-byte tag
            return byteArrayOf('M'.code.toByte(), 'V'.code.toByte(), 'L'.code.toByte(), 'T'.code.toByte(), 1) + iv + ct
        }

        val outAssets = vaultAssetsDir.get().asFile.resolve("vault")
        outAssets.deleteRecursively(); outAssets.mkdirs()
        val src = skillsDir.asFile
        var count = 0
        if (src.exists()) {
            src.walkTopDown().filter { it.isFile && !it.name.startsWith(".") }.forEach { f ->
                val rel = f.relativeTo(src).path.replace(File.separatorChar, '/')
                val logical = "skills__" + rel.replace("/", "__")          // e.g. skills__humanizer__SKILL.md
                outAssets.resolve("$logical.enc").writeBytes(seal(logical, f.readBytes()))
                count++
            }
        }

        // Optional developer utility keys -> one encrypted JSON file. Missing keys are simply left out.
        val keys = linkedMapOf<String, String>()
        secretFor("MARVIS_TAVILY_KEY").takeIf { it.isNotEmpty() }?.let { keys["tavily"] = it }
        secretFor("MARVIS_GITHUB_KEY").takeIf { it.isNotEmpty() }?.let { keys["github"] = it }
        val json = keys.entries.joinToString(",", "{", "}") { "\"${it.key}\":\"${it.value.replace("\\", "\\\\").replace("\"", "\\\"")}\"" }
        outAssets.resolve("keys.json.enc").writeBytes(seal("keys.json", json.toByteArray(Charsets.UTF_8)))

        val nat = vaultNativeDir.get().asFile; nat.deleteRecursively(); nat.mkdirs()
        fun arr(n: String, v: ByteArray) = "static const uint8_t $n[32] = {" + v.joinToString(", ") { "0x%02X".format(it.toInt() and 0xFF) } + "};\n"
        nat.resolve("vault_keys.h").writeText("#pragma once\n#include <cstdint>\n" + arr("MV_A", a) + arr("MV_B", b) + arr("MV_C", c) + arr("MV_D", d))
        println("Marvis vault: $count skill file(s) + ${keys.size} utility key(s) encrypted")
    }
}

android {
    namespace = "com.marvis.ai"
    compileSdk = 35
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.marvis.ai"
        minSdk = 30            // AccessibilityService.takeScreenshot() needs API 30
        targetSdk = 35
        versionCode = 4
        versionName = "1.1.0"

        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }     // real phones only: keeps the APK compact
        externalNativeBuild {
            cmake {
                arguments += "-DMV_VAULT_DIR=${vaultNativeDir.get().asFile.absolutePath}"
                arguments += "-DANDROID_STL=c++_static"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    sourceSets["main"].assets.srcDir(vaultAssetsDir)

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging { jniLibs { useLegacyPackaging = false } }
}

// The vault must exist before anything that reads assets or compiles the native library.
tasks.configureEach {
    if (name == "preBuild" || name.startsWith("generateJsonModel") || name.startsWith("configureCMake") ||
        name.startsWith("buildCMake") || (name.startsWith("merge") && name.endsWith("Assets"))) {
        dependsOn(generateSkillVault)
    }
}

dependencies {
    // Compose
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // AndroidX / lifecycle
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Settings + secrets: EncryptedSharedPreferences (Android Keystore)
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Reminders, memory, Watch & Learn workflows
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // Networking
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Camera vision: CameraX + on-device OCR (bundled model: works offline) + live location
    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.android.gms:play-services-location:21.3.0")
}
