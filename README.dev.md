# AAB Installer

在 Android 手机上直接选择 `.aab` 文件，本地完成 AAB → 当前设备 APK 集 → 系统安装的完整闭环，无需电脑与 adb。

## 模块结构

```
app              UI、文件选择（SAF）、签名配置、链接下载/扫码、缓存清理
bundletool-core  AAB 解析 + 设备匹配 APK 集生成 + 签名（基于 Google bundletool）
installer        PackageInstaller Session 多 APK 原子安装
```

## 功能

- 本地选择 AAB → 转换 → 安装
- **签名配置**：导入/导出密钥库，配置别名、密钥库密码、别名密码，选用当前签名
- **链接安装**：手动输入或扫码填入 URL，下载 AAB 后转换安装；下载记录可多选删除
- **清理转换缓存**：释放 `cache/convert` 等临时文件（不影响下载与签名）

## 技术要点

- **bundletool 直接跑在手机上**：依赖 Maven 版 `com.android.tools.build:bundletool`，
  根据当前设备 ABI、SDK、密度、语言和系统特性生成并提取匹配的 base/split APK。
- **多 APK 安装**：使用 `PackageInstaller.Session` 原子安装 base、ABI、资源和
  install-time feature splits，对齐 bundletool `install-apks` 的核心行为。
- **产物校验**：每次转换均将所有 APK 的文件名、大小与 MD5 输出到界面日志和 Logcat。
- **aapt2**：Android 原生 aapt2 伪装为 `libaapt2.so` 放入 jniLibs，运行时注入。
- **签名**：默认内置调试签名；可导入 JKS/PKCS12，密码保存在应用私有目录（测试工具场景）。

## 构建

Debug（默认，使用 Android 调试证书，可直接安装）：

```bash
./gradlew :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

本机 JDK 路径写到 `gradle-local.properties`（参考 `gradle-local.properties.example`），不会提交到 Git，也不影响 CI。

### Release（必须签名）

Release 构建使用签名密钥签名，产物可直接安装。签名从环境变量或 Gradle 属性读取，**不要**把密钥库或密码提交到仓库。

| 名称 | 含义 |
|------|------|
| `RELEASE_STORE_FILE` | 密钥库路径。相对路径相对仓库根目录，也可用绝对路径 |
| `RELEASE_STORE_PASSWORD` | 密钥库密码 |
| `RELEASE_KEY_ALIAS` | 密钥别名 |
| `RELEASE_KEY_PASSWORD` | 别名密码 |

读取顺序：环境变量 → Gradle 属性（`-P`、`gradle.properties`、`~/.gradle/gradle.properties`、`ORG_GRADLE_PROJECT_*`）→ `gradle-local.properties`。Gradle Daemon 不会察觉事后才 export 的环境变量；改了环境变量请先执行 `./gradlew --stop`，或把值写进 Gradle 属性 / `gradle-local.properties`。

PKCS12 密钥库一般只有一个密码，`RELEASE_STORE_PASSWORD` 和 `RELEASE_KEY_PASSWORD` 填同一个值。JKS 可以分别设置这两个密码。

缺少任一项，或密钥库文件不存在时，release 构建会失败并指出缺少的名称，不会生成 `app-release-unsigned.apk`。

```bash
./gradlew :app:assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`

## GitHub Actions（手动编译）

仓库包含 `.github/workflows/android-build.yml`，**仅支持手动触发**（`workflow_dispatch`），不会在 push/PR 时自动运行。

在 GitHub 仓库页：**Actions → Android Build → Run workflow**，参数说明：

| 参数 | 说明 |
|------|------|
| `build_type` | `debug`（默认，调试证书，可直接安装）或 `release`（正式签名，可直接安装） |
| `publish_release` | 是否发布到 [GitHub Releases](https://github.com/corle-bell/AABInstaller/releases) |
| `release_tag` | 发布时必填，如 `v1.1.0` |
| `release_notes` | 发布说明（可选） |

Release 构建从仓库 **Secrets**（Settings → Secrets and variables → Actions）读取签名。四项都要配置，缺一则该次构建失败，不会上传未签名包：

| Secret | 含义 |
|--------|------|
| `RELEASE_KEYSTORE_BASE64` | 密钥库文件（JKS 或 PKCS12）的 Base64。不要把密钥库文件提交到仓库 |
| `RELEASE_STORE_PASSWORD` | 密钥库密码 |
| `RELEASE_KEY_ALIAS` | 密钥别名 |
| `RELEASE_KEY_PASSWORD` | 别名密码。PKCS12 与密钥库密码相同，两项都要配置 |

把已有密钥库编码成 `RELEASE_KEYSTORE_BASE64`（复制编码结果，不要写文件路径）：

```bash
# Linux
base64 -w 0 release.keystore

# macOS
base64 -i release.keystore | tr -d '\n'
```

```powershell
# Windows PowerShell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("release.keystore"))
```

- 不发布：完成后在当次运行的 **Artifacts** 下载 APK
- 发布：勾选 `publish_release` 并填写 `release_tag`，完成后在 **Releases** 页面下载。这样发布的 Release **不会**标记为 Pre-release。release 附件为已签名的 `AABInstaller-<tag>.apk`；debug 仍为 `AABInstaller-<tag>-debug.apk`

## 运行要求

- Android 7.0+（minSdk 24）；AAB 转换仍需 Android 8.0（API 26+）
- arm64-v8a / armeabi-v7a
- 安装未知应用权限；链接下载需网络；扫码需相机权限
