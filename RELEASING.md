# 维护 Maven 分支

`main` 存放源码，`v版本号` 标记发布时的源码提交。`maven` 是独立分支，在根目录保存 `io/github/sealdice/`。GitHub 公开仓库通过 Raw HTTPS 提供这些文件。此发布方式适合直接使用公开依赖，Maven Central 需要另外申请命名空间和配置签名。

## 检查一次发布

在已安装 JDK 25 的 Linux x86-64 主机上，从源码根目录执行。下面的命令只从 Maven 坐标解析引擎，首次构建仍需获取工具链和常规第三方依赖。

```bash
repo="https://raw.githubusercontent.com/sealdice/ktor-client-mbedtls/$(git rev-parse origin/maven)/"
./gradlew :smoke:linkDebugExecutableAndroidNativeArm64 -PsmokeRepo="$repo" --refresh-dependencies
```

运行原生测试的方法见 [README.md](README.md)。若刚推送时返回 404，请检查仓库的公开状态和 `maven` 分支，稍后重试。不要对下载地址关闭 TLS 校验。

## 后续版本

先在 `main` 完成代码变更、测试和版本号更新。每个已发布版本保持不变。以下以 0.1.1 为例，在干净的源码仓库中操作。先让本地 `maven` 分支与远端一致。如果尚无本地分支，先执行 `git branch --track maven origin/maven`。

```bash
git fetch origin --tags
git worktree add ../ktor-maven maven
git -C ../ktor-maven merge --ff-only origin/maven
./gradlew publishAllPublicationsToStagingRepository -PstagingDir="$PWD/../ktor-maven"
./gradlew :smoke:linkDebugExecutableAndroidNativeArm64 -PsmokeRepo="$PWD/../ktor-maven"
git -C ../ktor-maven status --short
```

检查新增目录、源码包、校验值、POM、Gradle 模块元数据和 CInterop KLIB。可更新 Maven 分支 README 中的版本链接。确认没有改写历史版本后提交。

```bash
git -C ../ktor-maven add io README.md
git -C ../ktor-maven commit -m "Publish ktor-client-mbedtls 0.1.1"
git rev-parse maven
```

将上一步的提交号填入 `main` 分支 README 的 Maven URL，同时更新依赖示例的版本号。提交发布文档后，再推送源码、产物和标签。

```bash
git add README.md
git commit -m "Document 0.1.1"
git tag v0.1.1
git push --atomic origin main maven v0.1.1
git worktree remove ../ktor-maven
```

如果仓库采用受保护的分支或要求签名，请按组织的审核与签名流程操作。不要强推或覆盖已发布版本。
