# ktor-client-mbedtls

适用于 Kotlin/Native `androidNativeArm64` 的 Ktor HTTP/1.1 客户端引擎。运行在独立的 Android ARM64 可执行程序中，无需 JVM、系统 curl 或额外的共享库。代码源自 [sealdice/acidify](https://github.com/sealdice/acidify/tree/074d8d8491ff8276883165b336749004911eae4e/ktor-client-mbedtls)，可单独构建、测试和发布。

## 接入

版本 `0.1.0` 通过公开的 [Maven 分支](https://github.com/sealdice/ktor-client-mbedtls/tree/maven) 分发。将下列仓库配置合并到消费项目的 `settings.gradle.kts` 中。URL 固定到对应的产物提交，无需 GitHub 令牌。

```kotlin
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://raw.githubusercontent.com/sealdice/ktor-client-mbedtls/5a7d4c094b1e6c8b3b0ab36ced070b8e8b3205a7/") {
            content {
                includeModule("io.github.sealdice", "ktor-client-mbedtls")
                includeModule("io.github.sealdice", "ktor-client-mbedtls-androidnativearm64")
            }
        }
    }
}
```

仅在 Kotlin/Native 的 Android ARM64 源集声明引擎。若已声明 `androidNativeArm64()`，直接加入依赖即可。公共代码使用 `HttpClient` 时，继续在 `commonMain` 中依赖 `io.ktor:ktor-client-core`。

```kotlin
kotlin {
    androidNativeArm64()
    sourceSets.androidNativeArm64Main.dependencies {
        implementation("io.github.sealdice:ktor-client-mbedtls:0.1.0")
    }
}
```

只有一个引擎时，公共代码直接调用 `HttpClient()`。名称与 Ktor 工厂显式调用方式一致，平台代码也可以指定引擎。

```kotlin
import io.github.sealdice.mbedtls.MbedTls
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout

val client = HttpClient(MbedTls) {
    install(HttpTimeout) {
        connectTimeoutMillis = 10_000
        socketTimeoutMillis = 30_000
    }
}
```

客户端用完后调用 `close()`。如果平台上还有其他自动注册的引擎，请显式选用 `MbedTls`。

## 边界

- HTTP 和 HTTPS，支持 HTTP 代理及 HTTPS CONNECT。Ktor 负责重定向、认证、内容协商、分块解码和响应头解析。代理由 Ktor 的 `engine { proxy = ProxyBuilder.http(...) }` 配置。
- mbedTLS 负责 TLS 和主机名校验。默认使用内嵌的 Mozilla 根证书。为兼容已有部署，若可执行文件旁存在 `cacert.pem`，会使用该文件替代内嵌根。可通过 `engine { caBundlePath = "/absolute/path/roots.pem" }` 指定更高优先级的 PEM 文件。请确保程序目录与 CA 文件仅由可信用户写入。无关闭验证的开关。
- 请求体会完整读入内存，响应按流读取，每次请求单独建连。默认 TCP 连接和套接字空闲超时均为 30 秒。系统 DNS 解析由阻塞式 `getaddrinfo` 完成，连接计时从解析完成后开始。阻塞的 TLS 握手及写入可能等到套接字超时后才响应取消。
- 不提供 HTTP/2、连接池、客户端 WebSocket 升级或 SOCKS。请求头使用 `Accept-Encoding: identity`。服务端 WebSocket 兼容逻辑是另一个独立模块。

## 构建与测试

使用 JDK 25。已验证 Linux x86_64 主机、Kotlin 2.4.10、Ktor 3.5.2。Gradle 使用 Kotlin/Native 自动下载的 Android 工具链，支持 `KONAN_DATA_DIR`，也可通过 `-PandroidNativeToolchainBin=/absolute/path/to/bin` 指定含 `aarch64-linux-android21-clang` 和 `llvm-ar` 的目录。

```bash
./gradlew publishAllPublicationsToStagingRepository -PstagingDir="$PWD/../native-repo"
./gradlew :smoke:linkDebugExecutableAndroidNativeArm64 -PsmokeRepo="$PWD/../native-repo"
python3 smoke/test_android.py smoke/build/bin/androidNativeArm64/debugExecutable/smoke.kexe --runner /path/to/android-runner
```

测试时不指定 `smokeRepo` 会直接依赖源码项目。不指定 `stagingDir` 时写入 `build/repository`。请保留整个 Maven 目录，尤其是 Gradle `.module` 文件与 CInterop KLIB。消费方无需 C 编译步骤。也可使用 `publishToMavenLocal`。

向支持 Maven PUT 的 HTTPS 仓库发布时，可将 `stagingDir` 设为仓库部署地址。启用基本认证时，通过 CI 密钥注入 `ORG_GRADLE_PROJECT_stagingUsername` 和 `ORG_GRADLE_PROJECT_stagingPassword`。发布账号需要写权限。发行前请确认组织拥有所选的 Maven 命名空间。此配置没有部署 Maven Central 的签名和审核流程。

测试依赖 Python 3 和 OpenSSL。可在能直接运行该二进制的 Android 环境省略 `--runner`。在 Linux 下传入独立的可执行包装脚本，首参数为 ARM64 程序的绝对路径，后续为程序参数。该脚本需要与 Python 测试共享回环网络和文件系统。例如已准备 Android 9 ARM64 的 `system/bin/linker64` 和 `system/lib64` 时，可使用下列脚本。

```sh
#!/bin/sh
exec qemu-aarch64 -L "$ANDROID_SYSROOT" -E LD_LIBRARY_PATH="$ANDROID_SYSROOT/system/lib64" "$@"
```

测试仅使用本机 HTTP、HTTPS 和代理服务。会将程序复制到临时目录并生成临时证书，验证默认引擎发现、证书链和主机名校验、CA 覆盖、JSON、重复响应头、空 POST、HEAD、临时状态码、重定向、分块传输、两种通道上传、并发、带认证的代理、TLS 握手超时、读取超时和截断处理。

## 维护与发布

发布新版本、验证 Maven 仓库及更新接入地址的步骤见 [RELEASING.md](RELEASING.md)。

## 依赖与许可

原 fork 代码沿用 GPLv3，见 [LICENSE](LICENSE)。产物静态链接 [Mbed TLS 3.6.8](https://github.com/Mbed-TLS/mbedtls/releases/tag/mbedtls-3.6.8)，许可见 [mbedtls.txt](licenses/mbedtls.txt)。[2026-12-03 的根证书包](https://curl.se/ca/cacert-2026-12-03.pem) 来自 Mozilla，适用 [MPL 2.0](licenses/MPL-2.0.txt)。curl.se 仅提供证书文件。升级时同时更新构建脚本中的版本、证书日期和 SHA-256，再运行原生测试。
