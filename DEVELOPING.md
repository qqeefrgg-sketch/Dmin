# 开发笔记

实际开发中踩过、并且验证过解法的坑。按遇到的频率排。

包名是 `com.filmsee.scanner`（历史遗留，App 更名为 Dmin 时没改——包名一改就是另一个
App，装机得卸载重来，而它对用户完全不可见）。下面命令里出现的都是它，不是笔误。

---

## 一、adb 看不到手机

**「开发者选项已打开」和「USB调试已打开」是两个独立开关。** 最常见的情况是前者开了、
后者没开，此时手机在系统里能看到、能传文件，但 `adb devices` 永远是空的。

不用猜，Windows 的设备枚举结果可以直接判断。以小米 13 实测：

| USB调试 | 设备实例路径 | 类别 | `adb devices` |
|---|---|---|---|
| **关** | `USB\VID_2717&PID_FF40` | WPD | 空 |
| **开** | `USB\VID_18D1&PID_4E11` | USBDevice | 正常 |

关键在 VID：`2717` 是小米自己的厂商号，走的是 MTP 文件传输；
**`18D1` 是 Google 的厂商号，只有 ADB 接口起来了才会出现**。
所以看到 `VID_2717` 就说明调试没开，跟插拔、换线、重启 adb 都没关系。

一行命令查：

```powershell
Get-PnpDevice -PresentOnly | Where-Object { $_.InstanceId -match "VID_18D1|VID_2717" } | Select-Object Class, FriendlyName, InstanceId
```

手机侧要开的（HyperOS / MIUI）：设置 → 更多设置 → 开发者选项 →

- **USB调试** — 不开则如上表
- **USB安装** — 不开时 `adb install` 会返回 `INSTALL_FAILED_USER_RESTRICTED`
  （这项通常要求登录小米账号；本项目实测时该项已开，未触发此错误）

插上后手机会弹「允许 USB 调试吗」，勾「一律允许」。没弹窗、`adb devices` 显示
`unauthorized` 的话，`adb kill-server` 后重插。

---

## 二、确认手机上装的到底是哪一版

**别信「应用信息」里的版本号。** v1.0 / v1.1 / v1.2 三个包的 `versionCode` 和
`versionName` 全都硬编码成 `1` 和 `"1.0"` 从没更新过（只有 APK 文件名在变），
在手机上完全无法区分。v1.3 起已改为随版本递增，但历史包仍是这个样子。

唯一可靠的办法是把包拉下来比哈希：

```bash
adb pull "$(adb shell pm path com.filmsee.scanner | tr -d '\r' | sed 's/package://')" installed.apk
sha256sum installed.apk releases/*.apk
```

哈希撞上哪个文件就是哪一版。这招在版本号可信之后依然有用——它验证的是字节，
不是自我声明的元数据。

---

## 三、比较两个 APK 是不是同一份代码

同一份源码在不同机器、不同时间编译，**APK 整体哈希一定不同**——zip 条目里有时间戳，
签名块也会变。拿 APK 哈希去判断"代码有没有变"会得到假阳性。

要比就比解压后的产物：

```bash
unzip -oq a.apk classes.dex resources.arsc -d A
unzip -oq b.apk classes.dex resources.arsc -d B
sha256sum A/* B/*
```

`classes.dex` 和 `resources.arsc` 逐字节相同 = 代码和资源确实是同一份。
本项目实测：v1.2 的原始包与换机后重新编译的包，APK 哈希不同、大小差 0 字节、
上述两个文件哈希完全一致。

---

## 四、Windows + Git Bash 的两个转义坑

**1. MSYS 会改写命令行里的绝对路径。** 这条：

```bash
adb shell ls /sdcard/Pictures/Dmin
```

在 Git Bash 里会被改写成 `ls C:/Program Files/...`，报一个莫名其妙的
`No such file or directory`。加前缀关掉：

```bash
MSYS_NO_PATHCONV=1 adb shell ls /sdcard/Pictures/Dmin
```

**2. `.properties` 文件里反斜杠是转义符。** `local.properties` 写成
`sdk.dir=C:\Users\...`，`\U` 会被当转义序列吃掉，路径静默失效。用正斜杠：

```properties
sdk.dir=C:/Users/你的用户名/AppData/Local/Android/Sdk
```

---

## 五、项目没有 gradle wrapper

`gradlew` / `gradle/wrapper/` 都不存在，所以编译依赖**本机装的 gradle**，
换台机器就得重新找一个装上，版本还可能对不上。

实测 Gradle 8.7 和 8.11.1 编译本项目结果一致（`classes.dex` 相同），
所以版本差异目前不影响产物，但这是运气不是保证。

**建议补上 wrapper**，让版本跟着仓库走，克隆下来就能编。这是本项目已知的工程缺口。

---

## 六、装完之后怎么确认真的能用

装上不等于能跑——这个项目重度依赖 OpenGL 着色器和 Camera2，
两者都可能在特定机型上运行期才失败。四条命令走完：

```bash
adb shell am start -n com.filmsee.scanner/.MainActivity
adb shell pidof com.filmsee.scanner
adb logcat -d -s DminGL:E DminRender:E DminCam:E AndroidRuntime:E
adb shell dumpsys package com.filmsee.scanner | grep "permission.CAMERA:"
```

判读：

- `pidof` 有数字 = 进程活着，没有立刻崩
- logcat 那条**应该是空的**。有输出基本就是着色器编译失败（黑屏的典型成因）
- 权限应显示 `granted=true`。覆盖安装会继承旧版权限，全新安装则需要手动授予

最后确认前台确实是它：

```bash
adb shell dumpsys activity activities | grep topResumedActivity
```

---

## 七、覆盖安装失败：签名分裂

装新版时报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，几乎一定是这个原因。

`app/build.gradle.kts` 里 release 用的是 `signingConfigs.getByName("debug")`，
而 debug keystore 是**每台机器各自随机生成**的（`~/.android/debug.keystore`）。
所以 **A 机器编的包和 B 机器编的包签名证书不同，互相不能覆盖安装**。

先确认是不是这个问题——比两个包的签名证书：

```bash
apksigner verify --print-certs 手机上拉下来的.apk
apksigner verify --print-certs 新编译的.apk
```

`Signer #1 certificate SHA-256 digest` 两边不一样就是它。
（DN 都会显示 `CN=Android Debug`，看 DN 区分不出来，必须看 digest。）

**解法只有先卸载**，App 内的设置会一起丢（相册里的照片不受影响，卸载不删）：

```bash
adb uninstall com.filmsee.scanner
adb install releases/dmin-v1.3.apk
```

要根治，让多台机器都能互相覆盖安装，二选一：

- 把其中一台的 `~/.android/debug.keystore` 复制到其它机器
- 建一个固定的 release keystore 写进构建配置（正规做法，但密钥别提交进仓库）
