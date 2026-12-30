import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.lilim.app"
    compileSdk = 37
    compileSdkMinor = 1
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "org.lilim.app"
        // 29 (Android 10) rather than 31: the app targets phones that still have
        // useful life, and nothing here needs an API newer than Q at load time.
        // Every API above 29 is behind a Build.VERSION guard.
        minSdk = 29
        targetSdk = 35
        versionCode = 23
        versionName = "0.3.0"

        ndk {
            abiFilters += "arm64-v8a"
        }

        // The CPU features the shipped native build needs. Empty for the normal
        // GGML_CPU_ALL_VARIANTS build, which carries a backend for every ARMv8
        // level; a single-ISA build sets -Plilim.requiredCpuFeatures=dotprod and
        // the app then refuses to start on a phone that lacks it. See
        // CpuFeatures.kt / NativeRequirements.
        val requiredFeatures: String =
            (project.findProperty("lilim.requiredCpuFeatures") as String?).orEmpty()
        buildConfigField("String", "NATIVE_REQUIRED_CPU_FEATURES", "\"$requiredFeatures\"")

        // Which llama.cpp this build carries. ENGINE_REV is read from the pinned
        // submodule's HEAD at configure time; a hand-written revision would drift
        // from the code that was actually compiled the moment the submodule moved.
        // Absent git or an unchecked-out submodule reports "unknown", not a guess.
        val engineRev: String = engineRevFromSubmodule()
        buildConfigField("String", "ENGINE_REV", "\"$engineRev\"")
        // The server runs llama-server --jinja and lets the model's own chat
        // template format the prompt; no template file is passed. If a custom
        // template ever becomes configurable these must carry it rather than
        // this default. Surfaced as template_mode/template_source.
        buildConfigField("String", "TEMPLATE_MODE", "\"jinja\"")
        buildConfigField("String", "TEMPLATE_SOURCE", "\"model\"")
    }

    // Signing material comes from the environment so CI can sign without a
    // keystore in the repo. A local `assembleRelease` without those variables
    // produces an unsigned APK, which is what you want for inspection.
    val releaseKeystore: String? = System.getenv("PHONON_KEYSTORE")
    signingConfigs {
        if (!releaseKeystore.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("PHONON_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("PHONON_KEY_ALIAS")
                keyPassword = System.getenv("PHONON_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (!releaseKeystore.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".test"
        }
    }

    // Debug test instrument: libc posix_fadvise(2) shim used by /debug/evict.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // jniLibs must be extracted as real files: llama-server is exec'd from
    // nativeLibraryDir, and its sibling .so files are found via
    // LD_LIBRARY_PATH pointing at the same directory.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    // Native llama.cpp libraries are resolved from the built outputs by the
    // per-variant prepare*NativeLibs tasks below and added as generated jniLibs
    // sources. Do not let AGP implicitly package an unchecked copy from
    // src/main/jniLibs.
    sourceSets {
        getByName("main") {
            jniLibs.directories.clear()
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Device-agnostic logic that does not touch the Android framework (CPU
    // feature parsing, the memory-fit estimate, the thermal decision) is unit
    // tested on the JVM; the framework-touching wiring needs a device.
    testImplementation("junit:junit:4.13.2")
    // The per-SoC profile is stored as org.json; unit tests parse it on the JVM
    // with the real library, not the stubbed android.jar copy.
    testImplementation("org.json:json:20261213")
}

// The fadvise shim is a debug-only test instrument. Keep it out of release
// packages; the /debug/evict route is guarded by BuildConfig.DEBUG.
androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.packaging.jniLibs.excludes.add("lib/arm64-v8a/liblilim-fadvise.so")
    }
}

/**
 * Turn the release changelog for this versionCode into a raw resource the
 * in-app update card reads (#371). A missing file generates an empty resource
 * rather than failing the build or inventing text; the banner then stays off.
 */
abstract class GenerateVersionChangelog : DefaultTask() {
    @get:InputFiles
    @get:Optional
    abstract val changelogFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val rawDir = outputDir.get().asFile.resolve("raw")
        rawDir.mkdirs()
        val source = changelogFiles.files.firstOrNull { it.isFile }
        val text = try {
            source?.readText(Charsets.UTF_8) ?: ""
        } catch (_: Throwable) {
            ""
        }
        rawDir.resolve("update_changelog.txt").writeText(text, Charsets.UTF_8)
    }
}

/**
 * Resolve the llama.cpp build output into a generated jniLibs tree.
 *
 * Release builds are strict: every library listed in app/native-libs.required
 * must be present before packaging, and the server executable is renamed to
 * libllama-server.so so Android extracts it. Debug builds remain permissive so
 * a source-only checkout can still assemble and run JVM tests.
 */
abstract class PrepareNativeLibs : DefaultTask() {
    @get:InputDirectory
    @get:Optional
    abstract val sourceDir: DirectoryProperty

    @get:Input
    abstract val sourcePath: Property<String>

    @get:Input
    abstract val requiredLibs: ListProperty<String>

    @get:Input
    abstract val strict: Property<Boolean>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun prepare() {
        val abiDir = outputDir.get().asFile.resolve("arm64-v8a")
        if (abiDir.exists()) abiDir.deleteRecursively()
        abiDir.mkdirs()

        val src = sourceDir.orNull?.asFile
        if (src == null || !src.isDirectory) {
            if (strict.get()) {
                throw GradleException(
                    "release build cannot find llama.cpp native libraries at ${sourcePath.get()}.\n" +
                        "Build them first with ./app/build-native.sh (or set PHONON_NATIVE_BUILD), then rebuild.",
                )
            }
            return
        }

        fun sourceFileFor(name: String): File? {
            if (name == "libllama-server.so") {
                val exe = File(src, "llama-server")
                if (exe.isFile) return exe
                val renamed = File(src, name)
                if (renamed.isFile) return renamed
                return null
            }
            return File(src, name).takeIf { it.isFile }
        }

        val missing = requiredLibs.get().filter { sourceFileFor(it) == null }
        if (missing.isNotEmpty() && strict.get()) {
            throw GradleException(
                "release build requires llama.cpp native libraries in ${src.absolutePath}; " +
                    "missing: ${missing.joinToString(", ")}.\n" +
                    "Rebuild with ./app/build-native.sh (GGML_CPU_ALL_VARIANTS=ON + GGML_BACKEND_DL=ON) " +
                    "or run ./app/sync-native.sh with a complete build.",
            )
        }

        val libs = src.listFiles { f -> f.isFile && f.name.startsWith("lib") && f.name.endsWith(".so") }
            ?.sortedBy { it.name }
            .orEmpty()
        val builtServer = File(src, "llama-server")
        for (lib in libs) {
            if (lib.name == "libllama-server.so" && builtServer.isFile) continue
            copyNative(lib, File(abiDir, lib.name))
        }
        if (builtServer.isFile) {
            copyNative(builtServer, File(abiDir, "libllama-server.so"))
        } else {
            val renamed = File(src, "libllama-server.so")
            if (renamed.isFile) copyNative(renamed, File(abiDir, "libllama-server.so"))
        }
    }

    private fun copyNative(from: File, to: File) {
        from.copyTo(to, overwrite = true)
        try {
            Files.setPosixFilePermissions(
                to.toPath(),
                PosixFilePermissions.fromString("rwxr-xr-x"),
            )
        } catch (_: UnsupportedOperationException) {
            to.setReadable(true, false)
            to.setWritable(true, false)
            to.setExecutable(true, false)
        }
    }
}

/**
 * Inspect the final release APK zip and reject any missing llama native
 * library under lib/arm64-v8a. Runs after assembleRelease and is also directly
 * invocable as verifyReleaseApkNativeLibs.
 */
abstract class VerifyReleaseApkNativeLibs : DefaultTask() {
    @get:Internal
    abstract val apkDir: DirectoryProperty

    @get:Input
    abstract val requiredLibs: ListProperty<String>

    @TaskAction
    fun verify() = verifyApk()

    fun verifyApk() {
        val dir = apkDir.get().asFile
        val apks = if (dir.isDirectory) {
            dir.walkTopDown()
                .filter { it.isFile && it.extension == "apk" && !it.name.contains("androidTest") }
                .sortedBy { it.name }
                .toList()
        } else {
            emptyList()
        }
        if (apks.isEmpty()) {
            throw GradleException(
                "no release APK found under ${dir.absolutePath}; cannot verify llama.cpp native libraries",
            )
        }
        val required = requiredLibs.get()
        for (apk in apks) {
            val entries: Set<String> = ZipFile(apk).use { zip ->
                Collections.list(zip.entries()).map { it.name }.toSet()
            }
            val missing = required.filter { "lib/arm64-v8a/$it" !in entries }
            if (missing.isNotEmpty()) {
                throw GradleException(
                    "release APK ${apk.name} is missing required llama.cpp native libraries " +
                        "under lib/arm64-v8a: ${missing.joinToString(", ")}",
                )
            }
        }
        logger.lifecycle(
            "verified ${required.size} required llama.cpp native libraries in " +
                apks.joinToString(", ") { it.name },
        )
    }
}

val appVersionCode: Int = android.defaultConfig.versionCode ?: 0
val changelogPath = "fastlane/metadata/android/en-US/changelogs/$appVersionCode.txt"
val versionChangelogFile: File = rootProject.projectDir.parentFile?.resolve(changelogPath)
    ?: file("../../$changelogPath")
val generateVersionChangelog = tasks.register<GenerateVersionChangelog>("generateVersionChangelog") {
    changelogFiles.from(versionChangelogFile)
    outputDir.set(layout.buildDirectory.dir("generated/lilimChangelog/res"))
}
androidComponents {
    onVariants { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(
            generateVersionChangelog,
            GenerateVersionChangelog::outputDir,
        )
    }
}

// --- Native llama.cpp library resolution and release guard ----------------

val nativeLibsManifest: File = rootProject.projectDir.resolve("native-libs.required")
val requiredNativeLibs: List<String> = nativeLibsManifest.readLines()
    .map { it.substringBefore('#').trim() }
    .filter { it.isNotEmpty() }

val repoRoot: File = rootProject.projectDir.parentFile ?: rootProject.projectDir
val canonicalNativeBin = File(repoRoot, ".native-build/bin")
val legacyNativeLibs = file("src/main/jniLibs/arm64-v8a")

fun resolveNativeSourceDir(): File {
    val override = (project.findProperty("lilim.nativeBuild") as String?)
        ?.takeIf { it.isNotBlank() }
        ?: System.getenv("PHONON_NATIVE_BUILD")?.takeIf { it.isNotBlank() }
    if (override != null) {
        val f = File(override)
        return when {
            f.name == "bin" -> f
            File(f, "bin").isDirectory -> File(f, "bin")
            File(f, "llama-server").isFile || File(f, "libllama-server.so").isFile -> f
            else -> File(f, "bin")
        }
    }
    if (canonicalNativeBin.isDirectory) return canonicalNativeBin
    if (legacyNativeLibs.isDirectory) return legacyNativeLibs
    return canonicalNativeBin
}

val nativeSourceDir: File = resolveNativeSourceDir()

androidComponents {
    onVariants { variant ->
        val variantCap = variant.name.replaceFirstChar { it.uppercase() }
        val isRelease = variant.buildType == "release"
        val prepareNative = tasks.register<PrepareNativeLibs>("prepare${variantCap}NativeLibs") {
            if (nativeSourceDir.isDirectory) sourceDir.fileValue(nativeSourceDir)
            sourcePath.set(nativeSourceDir.absolutePath)
            requiredLibs.set(requiredNativeLibs)
            strict.set(isRelease)
            outputDir.set(layout.buildDirectory.dir("generated/nativeLibs/${variant.name}"))
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(
            prepareNative,
            PrepareNativeLibs::outputDir,
        )
        if (isRelease) {
            // Fail at the earliest task boundary rather than after compiling
            // and packaging an APK with missing native binaries.
            tasks.configureEach {
                if (name == "preReleaseBuild") dependsOn(prepareNative)
            }
        }
    }
}

val verifyReleaseApkNativeLibs = tasks.register<VerifyReleaseApkNativeLibs>("verifyReleaseApkNativeLibs") {
    apkDir.set(layout.buildDirectory.dir("outputs/apk/release"))
    requiredLibs.set(requiredNativeLibs)
}

tasks.configureEach {
    if (name == "assembleRelease") {
        doLast {
            verifyReleaseApkNativeLibs.get().verifyApk()
        }
    }
}

/**
 * The pinned llama.cpp submodule's HEAD, e.g. "797de63b2f", read at build time.
 *
 * The submodule lives at the repo top level while this script sits two levels
 * down, so it is looked for from the module directory and from the Gradle root.
 * Returns "unknown" when git is missing or the submodule is not checked out, so
 * configuring from a source tarball does not fail the build.
 */
fun Project.engineRevFromSubmodule(): String {
    val candidates = listOf(
        file("../../third_party/llama.cpp"),
        file("../third_party/llama.cpp"),
        rootProject.projectDir.parentFile?.resolve("third_party/llama.cpp"),
    )
    for (candidate in candidates) {
        val dir = candidate ?: continue
        if (!dir.isDirectory) continue
        val rev = try {
            val proc = ProcessBuilder(
                "git", "-C", dir.absolutePath, "rev-parse", "--short=10", "HEAD",
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            if (proc.waitFor() == 0) out else ""
        } catch (_: Exception) {
            ""
        }
        if (rev.isNotBlank()) return rev
    }
    return "unknown"
}

// Dev harness: run the real gateway registrar against a live LiteLLM.
tasks.register<JavaExec>("gatewayProbe") {
    group = "verification"
    description = "Exercise the gateway registration client against a live gateway."
    dependsOn("compileDebugUnitTestKotlin")
    classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
    mainClass.set("org.lilim.app.GatewayProbe")
    args = listOf(
        (project.findProperty("gatewayUrl") as String?) ?: "http://127.0.0.1:4001",
        (project.findProperty("nodeApiBase") as String?) ?: "http://host.docker.internal:18099/v1",
    )
    if (project.hasProperty("modelName")) {
        systemProperty("modelName", project.findProperty("modelName"))
    }
    if (project.hasProperty("keep")) {
        systemProperty("keep", "true")
    }
}
// Dev harness for the Ollama-compatible surface: serves the real routes on the
// JVM so the `ollama` Python client can drive them without installing the app.
// See OllamaShimServer in the test sources and docs/home-assistant.md.
tasks.register<JavaExec>("ollamaShim") {
    group = "verification"
    description = "Serve the Ollama-compatible /api routes on the JVM for client tests."
    dependsOn("compileDebugUnitTestKotlin")
    classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
    mainClass.set("org.lilim.app.OllamaShimServer")
}
