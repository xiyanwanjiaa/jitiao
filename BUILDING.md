# 构建

需要 JDK 17 和 Android SDK（compileSdk 34）。

```bash
./gradlew :app:assembleDebug
```

release 签名：keystore 不进仓库。想签自己的包，在根目录放 `keystore.properties`：

```properties
storeFile=/path/to/your.jks
storePassword=...
keyAlias=...
keyPassword=...
```

没有这个文件，`assembleRelease` 出未签名包。
