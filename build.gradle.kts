import java.net.URI
import java.security.MessageDigest

plugins {
    kotlin("multiplatform") version "2.4.10"
    `maven-publish`
}

group = "io.github.sealdice"
version = "0.1.0"

publishing {
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("ktor-client-mbedtls")
            description.set("Ktor HTTP/1.1 client engine for Kotlin/Native Android ARM64, backed by Mbed TLS")
            licenses {
                license {
                    name.set("GNU General Public License v3.0")
                    url.set("https://www.gnu.org/licenses/gpl-3.0.html")
                }
            }
        }
    }
    repositories.maven {
        name = "staging"
        url = uri(providers.gradleProperty("stagingDir").orElse("build/repository").get())
        if (url.scheme == "https" && providers.gradleProperty("stagingUsername").isPresent) {
            credentials(PasswordCredentials::class)
        }
    }
}

val ktorVersion = providers.gradleProperty("ktorVersion").get()
val mbedVersion = "3.6.8"
val caDate = "2026-12-03"

abstract class VerifiedDownload : DefaultTask() {
    @get:Input abstract val url: Property<String>
    @get:Input abstract val sha256: Property<String>
    @get:OutputFile abstract val destination: RegularFileProperty

    @TaskAction fun download() {
        val temp = temporaryDir.resolve("download")
        URI(url.get()).toURL().openConnection().apply {
            connectTimeout = 30_000
            readTimeout = 60_000
        }.getInputStream().use { input -> temp.outputStream().use { input.copyTo(it) } }
        val hash = MessageDigest.getInstance("SHA-256").digest(temp.readBytes())
        check(hash.joinToString("") { "%02x".format(it) } == sha256.get()) {
            "SHA-256 mismatch for ${url.get()}"
        }
        temp.copyTo(destination.get().asFile, overwrite = true)
    }
}

val downloadMbed = tasks.register<VerifiedDownload>("downloadMbed") {
    url.set("https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-$mbedVersion/mbedtls-$mbedVersion.tar.bz2")
    sha256.set("bc54b818e87f49c0b3281dd85d24adaede0e63b4e822e3fbd49c005a38b9595b")
    destination.set(layout.buildDirectory.file("downloads/mbedtls-$mbedVersion.tar.bz2"))
}
val downloadCa = tasks.register<VerifiedDownload>("downloadCa") {
    url.set("https://curl.se/ca/cacert-$caDate.pem")
    sha256.set("e356a5219f234da64b8589947e3a6f1ed9fc0906358c8d354d804bf3c0ff2f12")
    destination.set(layout.buildDirectory.file("downloads/cacert-$caDate.pem"))
}

val sources = layout.buildDirectory.dir("third-party")
val unpackMbed = tasks.register<Sync>("unpackMbed") {
    dependsOn(downloadMbed)
    from(tarTree(resources.bzip2(downloadMbed.flatMap { it.destination }))) {
        include("*/include/**", "*/library/**")
    }
    into(sources)
}

abstract class CompileTransport : DefaultTask() {
    @get:Inject abstract val exec: ExecOperations
    @get:InputDirectory abstract val source: DirectoryProperty
    @get:InputDirectory abstract val mbed: DirectoryProperty
    @get:InputFile abstract val bundle: RegularFileProperty
    @get:InputFile abstract val clang: RegularFileProperty
    @get:InputFile abstract val ar: RegularFileProperty
    @get:OutputFile abstract val archive: RegularFileProperty

    @TaskAction fun compile() {
        val ca = temporaryDir.resolve("ca.c")
        ca.bufferedWriter().use { writer ->
            writer.appendLine("#include <stddef.h>")
            writer.appendLine("const unsigned char ca_bundle[] = {")
            bundle.get().asFile.readBytes().asList().chunked(32).forEach { bytes ->
                writer.appendLine(bytes.joinToString(",") { (it.toInt() and 255).toString() } + ",")
            }
            writer.appendLine("0};")
            writer.appendLine("const size_t ca_bundle_len = sizeof(ca_bundle);")
        }
        val root = mbed.get().asFile
        val files = root.resolve("library").listFiles()!!.filter { it.extension == "c" }.sorted() +
            listOf(source.file("transport.c").get().asFile, ca)
        val objects = files.map { file ->
            val obj = temporaryDir.resolve("${file.nameWithoutExtension}.o")
            exec.exec {
                // Keep __FILE__ in mbedTLS diagnostics independent of the checkout location.
                val headers = root.relativeTo(file.parentFile)
                workingDir(file.parentFile)
                commandLine(clang.get().asFile, "-c", file.name, "-o", obj, "-std=c11", "-O2", "-fPIC",
                    "-D_POSIX_C_SOURCE=200809L", "-I$headers/include", "-I$headers/library")
            }
            obj.name
        }
        val lib = archive.get().asFile
        lib.delete()
        exec.exec {
            workingDir(temporaryDir)
            commandLine(ar.get().asFile, "rcs", lib, *objects.toTypedArray())
        }
    }
}

val nativeSource = layout.projectDirectory.dir("src/androidNativeArm64Main/c")
val libDir = layout.buildDirectory.dir("transport")
val konanHome = providers.environmentVariable("KONAN_DATA_DIR")
    .orElse(providers.systemProperty("user.home").map { "$it/.konan" })
val host = when {
    System.getProperty("os.name").startsWith("Windows") -> "windows"
    System.getProperty("os.name").startsWith("Mac") -> "osx"
    else -> "linux"
}
val ndkBin = providers.gradleProperty("androidNativeToolchainBin")
    .orElse("${konanHome.get()}/dependencies/target-toolchain-2-$host-android_ndk/bin").get()

val compileTransport = tasks.register<CompileTransport>("compileTransport") {
    dependsOn(unpackMbed, tasks.matching { it.name == "downloadKotlinNativeDistribution" })
    source.set(nativeSource)
    mbed.set(sources.map { it.dir("mbedtls-$mbedVersion") })
    bundle.set(downloadCa.flatMap { it.destination })
    clang.set(File(ndkBin, if (host == "windows") "aarch64-linux-android21-clang.cmd" else "aarch64-linux-android21-clang"))
    ar.set(File(ndkBin, if (host == "windows") "llvm-ar.exe" else "llvm-ar"))
    archive.set(libDir.map { it.file("libtransport.a") })
}

kotlin {
    androidNativeArm64 {
        compilerOptions.freeCompilerArgs.add("-Xklib-relative-path-base=$projectDir")
        compilations.getByName("main").cinterops.create("mbedtls") {
            includeDirs(nativeSource.asFile)
            extraOpts("-libraryPath", libDir.get().asFile.absolutePath)
            tasks.named(interopProcessingTaskName) {
                dependsOn(compileTransport)
                inputs.file(compileTransport.flatMap { it.archive })
            }
        }
    }
    sourceSets.androidNativeArm64Main.dependencies {
        api("io.ktor:ktor-client-core:$ktorVersion")
        implementation("io.ktor:ktor-http-cio:$ktorVersion")
    }
}

// Include the native glue and notices with the platform Kotlin sources.
tasks.named<org.gradle.jvm.tasks.Jar>("androidNativeArm64SourcesJar") {
    from(nativeSource) { into("androidNativeArm64Main/c") }
    from("src/nativeInterop") { into("nativeInterop") }
    from("licenses") { into("licenses") }
    from("LICENSE")
}
