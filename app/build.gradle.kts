import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

// Phones need the first two. Add x86_64 to run on an emulator: ./gradlew assembleDebug -Pabis=x86_64
val abis = (findProperty("abis") as String? ?: "arm64-v8a,armeabi-v7a").split(",")

// Your signing key stays out of the repository. See "Signing" in the README.
val signing = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "com.yovaraj.scannora"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.yovaraj.scannora"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.1.0"
        ndk { abiFilters += abis }
    }

    signingConfigs {
        if (signing.isNotEmpty()) create("release") {
            storeFile = rootProject.file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].jniLibs.directories.add(layout.buildDirectory.dir("rust/jniLibs").get().asFile.path)

    lint {
        disable += "MissingTranslation"
    }
}

dependencies {
    implementation(libs.activity)
    implementation(libs.core)
    implementation(libs.recyclerview)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
}

// ---- Rust ----

/** Builds the image engine for one phone architecture. */
abstract class CargoBuild @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Input abstract val abi: Property<String>
    @get:Input abstract val api: Property<Int>
    @get:Internal abstract val ndk: DirectoryProperty
    @get:Internal abstract val crate: DirectoryProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: ConfigurableFileCollection
    @get:OutputDirectory abstract val out: DirectoryProperty

    @TaskAction
    fun build() {
        val (triple, clang) = when (abi.get()) {
            "arm64-v8a" -> "aarch64-linux-android" to "aarch64-linux-android"
            // Every 32-bit phone on Android 8 or newer has NEON, which text recognition relies on.
            "armeabi-v7a" -> "thumbv7neon-linux-androideabi" to "armv7a-linux-androideabi"
            "x86_64" -> "x86_64-linux-android" to "x86_64-linux-android"
            else -> error("Unsupported ABI ${abi.get()}")
        }
        val os = System.getProperty("os.name").lowercase()
        val windows = "windows" in os
        val host = if (windows) "windows-x86_64" else if ("mac" in os) "darwin-x86_64" else "linux-x86_64"
        val bin = ndk.get().dir("toolchains/llvm/prebuilt/$host/bin")
        val linker = bin.file("$clang${api.get()}-clang" + if (windows) ".cmd" else "").asFile.path
        val key = triple.uppercase().replace('-', '_')
        // 16 KB pages are required by newer Android phones.
        val flags = "-C link-arg=-Wl,-z,max-page-size=16384"
        exec.exec {
            workingDir = crate.get().asFile
            environment("CARGO_TARGET_${key}_LINKER", linker)
            environment("CARGO_TARGET_${key}_RUSTFLAGS", flags)
            environment("CC_${triple.replace('-', '_')}", linker)
            environment("AR_${triple.replace('-', '_')}", bin.file("llvm-ar" + if (windows) ".exe" else "").asFile.path)
            commandLine("cargo", "build", "--release", "--lib", "--target", triple)
        }
        val lib = crate.get().file("target/$triple/release/libscannora_core.so").asFile
        lib.copyTo(out.get().file("libscannora_core.so").asFile, overwrite = true)
    }
}

val rustDir = rootProject.layout.projectDirectory.dir("rust")
val cargoTasks = abis.map { name ->
    tasks.register<CargoBuild>("cargoBuild-$name") {
        group = "rust"
        abi.set(name)
        api.set(26)
        ndk.set(androidComponents.sdkComponents.ndkDirectory)
        crate.set(rustDir)
        sources.from(rustDir.dir("src"), rustDir.file("Cargo.toml"), rustDir.file("Cargo.lock"))
        out.set(layout.buildDirectory.dir("rust/jniLibs/$name"))
    }
}
tasks.named("preBuild") { dependsOn(cargoTasks) }
