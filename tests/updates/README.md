# Android App 更新检查

应用只在用户选择下载后打开浏览器。启动时的网络检查使用公开的 GitHub Releases 列表，并从对应标签的 README 读取当前更新说明。普通版和并排版各自独立判断是否存在更新。

## 发布约定

- 递增 `versionCode`，更新 `versionName`。Git 标签用 `v<versionName>`，例如 `v0.1.0-preview11`。支持正式版以及带数字的 alpha、preview、beta、rc 预发布版。
- 在打标签前，给 `README.md` 和 `README.en.md` 分别写入 `## Android <versionName>` 小节。弹窗只使用该节，遇到下一个一级或二级标题时结束。请在这段文字中使用简单段落和列表，图片和网页链接不会作为控件显示。
- 继续使用上次的签名和应用 ID。两个文件分别命名为 `PJDV-M39-Android-<versionName>-integrated.apk` 和 `PJDV-M39-Android-<versionName>-sidecar.apk`。上传完成后再公开 Release。没有对应 APK 的发布不会向该渠道推送。
- 发布前检查候选包的签名、权限和 SHA-256。发布后从上一版检查下载目标。preview10 及更早版本需要玩家手动完成第一次升级。

## 发布前离线检查

1. 普通版构建 Release 变体，并排版增加 `-PbenchSidecar=true`。在本机使用与已发布版一致的签名，签名文件与配置留在构建机。请勿上传调试包或未签名的包。
2. 按上面的规则命名两个 APK，放入同一目录，设置 `CANDIDATE_DIR` 指向它。运行下列命令，再运行本地更新测试。测试会核对两个文件名、普通版与并排版的更新路径，以及当前版本对应的双语更新说明。

```sh
for apk in "$CANDIDATE_DIR"/*.apk; do
  python3 tools/verify-apk.py --distribution --sdk "$ANDROID_HOME" "$apk" || exit 1
done
```

3. 分别和上一版同渠道 APK 的签名证书 SHA-256 对照，确认 versionCode 递增。通过系统安装进行覆盖升级，核对原数据是否保留。两个渠道应能同时存在，互不覆盖。
4. 测试三档画风时从启动页开始，参见[真机检查流程](../../docs/ANDROID-VISUAL-STYLES.md)。

## 本地验证

在仓库根目录运行。需要 Kotlin 2.x 和 JDK 17 或更新版本。设置 `JSON_JAR` 指向 [org.json 20240303](https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar) 的本地文件，SHA-256 为 `3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed`。这是独立 JVM 测试依赖，Android 应用直接使用系统自带的 org.json。

```sh
mkdir -p build/qa
kotlinc -cp "$JSON_JAR" app/src/main/java/org/pjdv/android/AndroidReleases.kt tests/updates/CheckUpdates.kt -include-runtime -d build/qa/updates.jar
java -cp "build/qa/updates.jar:$JSON_JAR" org.pjdv.android.CheckUpdatesKt
```

最后一条命令加 `--live` 可只读访问 GitHub，模拟旧版检查更新，校验线上两个版本的 APK 链接和双语说明。此步骤不下载 APK，不连接设备。

## 真机验证

1. 在安装了带更新功能的旧版设备上启动应用，确认找到同一渠道的新版。切换中英文，分别与新版标签下的两个 README 对照。
2. 点「稍后再说」，确认能继续进入游戏。返回「设备」页点「检查更新」，确认能重新打开弹窗。
3. 点「下载 APK」，确认浏览器打开匹配当前包名的 APK。应用不发起静默安装。
4. 安装最新版后检查无重复提醒。离线启动时检查主界面可用，手动检查可见失败提示。
