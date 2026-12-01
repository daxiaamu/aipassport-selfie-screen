# AI Passport 自拍屏

用 FoloToy AI Passport 做 Android 手机的外置屏幕和原厂相机快门。

## LSPosed 模块

模块需要 Android 14 或更新版本、可注入系统框架、系统界面和 NFC 服务的 LSPosed，以及刷入投屏固件的 FoloToy AI Passport ESP32-C3（8 MB Flash）。

1. 从 [GitHub Releases](https://github.com/daxiaamu/aipassport-selfie-screen/releases/latest) 安装 `passport-xposed.apk`。用数据线把胸牌接入手机，在 App 里点「通过 USB 刷入胸牌固件」。已运行自拍屏固件时选「更新固件（保留绑定）」。首次刷入时选「完整安装」。校验完成后保持数据线连接并允许附近设备访问，App 会读取一次性验证码并交给 Android 完成蓝牙配对。手机若仍保存同一胸牌的旧配对，请在系统蓝牙中取消，然后回到当前安装弹窗继续。
2. 在 LSPosed 启用 `com.daxiaamu.aipassport.mirror`，勾选「系统框架」(`android`)、「系统界面」(`com.android.systemui`) 和「NFC 服务」(`com.android.nfc`)，然后重启手机。手机和胸牌均需使用 1.4.8 或更新版本。
3. 通过 USB 完成蓝牙配对后，可直接在 App 或通知栏发起投屏。开启碰一碰投屏时，手机开启 NFC，在首页点「登记碰一碰标签」，触碰胸牌并核对屏幕编号。也可以直接使用「绑定胸牌」走原有 NFC 配对流程，按系统提示输入胸牌显示的验证码。

Android 17 如果显示「授予局域网权限」，在模块设置中授权一次。系统框架会检查这项授权，再建立胸牌的连接。

App 从 1.6.1 开始支持 OTA。每次打开新进程后自动检查一次，也可以在首页「应用更新」手动检查。下载后会校验 SHA-256、包名、版本号和签名，再打开系统安装器。胸牌连通投屏后才显示已装固件版本和更新提示。胸牌固件通过 App 的 USB 刷机页安装。

每次手机开机后，先手动打开一次「AI Passport 镜像」。绑定后，解锁的手机碰一下已开机的胸牌即可镜像当前画面。长按上、下键分别向相反方向旋转 90°。单击确定键打开原厂相机，原厂相机在前台时短按任一音量键拍照。原厂相机需启用音量键拍照。长按确定键或锁屏结束投屏。模块设置页用于初次绑定、停止投屏和查看状态，照片仍由原厂相机保存。

胸牌的配对、连接和拍照提示使用简体中文。配对页列出按键操作，右上角显示 CW2017 电量计读到的百分比。胸牌在等待连接时，30 秒无操作会熄屏，按任意键或手机碰一碰即可唤醒。已刷过本项目固件的胸牌可以用 `dist/passport-module-app.bin` 从偏移 `0x10000` 更新，以保留蓝牙绑定。

每次新投屏都从胸牌配对页的方向开始，短暂掉线自动重连时会保留本次手动调整的角度。
手机模块和胸牌固件都更新到 1.4.8 后，手动旋转时胸牌会重新等比例适配画面，按新的显示区域留边。

打开「AI Passport 镜像」，在首页点「NFC触碰或点我投屏」。连接期间同一个按钮会变成「停止投屏」，按钮上方显示当前连接状态。胸牌确认首帧后，手机才显示投屏中。App 打开后启动前台服务，由 Android 管理后台驻留。在模块设置中开启「常驻通知」后，可从通知栏连接胸牌、停止投屏、打开设置或关闭后台服务。关闭后台服务后，再打开 App 即可恢复碰一碰投屏。

模块首页的「胸牌固件」会在连接时读取胸牌实际运行的版本，并与 App 内置版本比较。需要更新胸牌时，可以从该区域直接打开 USB 刷机页。刷完后重新连接胸牌即可刷新已读取的版本。

蓝牙负责下发临时 Wi-Fi 凭据和会话密钥。手机开启 2.4 GHz 本地热点，胸牌自动加入，画面通过加密 TCP 传输。短暂掉线时会尝试恢复约 45 秒，每条新连接使用独立的加密密钥。如果开启个人热点导致本地热点被系统关闭，在重连期间关闭个人热点，手机会尝试用原来的临时凭据恢复投屏。定频接口缺失时会使用 ROM 的默认本地热点，胸牌仍需 2.4 GHz 才能连接。系统禁止截屏的窗口内容受系统保护。

长按胸牌确定键会结束本次会话并取消重连。投屏链路已中断时，胸牌通过蓝牙告知手机取消当前会话。重新投屏可再碰一下胸牌、在首页点「NFC触碰或点我投屏」，或在通知栏点「连接胸牌」。

## 独立自拍屏 App 的使用

1. 给 FoloToy AI Passport ESP32-C3（8 MB Flash）刷入自拍屏固件，在带 NFC 的 Android 12 或更新版本手机上安装自拍屏 APK。
2. 打开手机的 NFC、蓝牙和 Wi-Fi。打开「自拍屏」，点击「碰一碰连接」并授权。Android 12 还需要开启系统位置服务并授予精确位置权限。
3. 按胸牌右侧的确定键，把手机背面贴近胸牌的 NFC 区域。首次连接时，在 App 里选中与胸牌屏幕编号相同的设备，在系统蓝牙对话框中输入胸牌显示的六位验证码。
4. 系统询问时，允许连接 `Passport-XXXX` Wi-Fi。相机画面出现后，短按胸牌任一音量键拍照，长按上、下键向相反方向旋转。长按确定键断开。

照片保存在手机相册的 `Pictures/AI Passport`。想重新选择胸牌时，断开后可在 App 点击「清除绑定」。若重新刷机后系统还保留旧的蓝牙密钥，从手机蓝牙设置中取消旧配对，再碰一碰。

触碰成功后，App 会显示「已读到 NFC，正在搜索」。如果触碰没有反应，保持 App 在前台，按一下胸牌的确定键让它显示 `TAP TO PAIR`，再点 App 里的「搜索胸牌」。通过这个入口连接也需要核对胸牌编号和首次配对验证码。

### 使用手机自带相机

系统相机模式需要 Android 14 或更新版本，以及支持系统相机快门反馈的胸牌固件。

1. 连接胸牌后，在自拍屏底部点「系统相机」。首次使用时，从无障碍设置启用「自拍屏 · 系统相机快门」，返回 App 后再点「系统相机」。
2. 在 Android 的共享面板选「单个应用」，再选择手机自带相机。进入相机的拍照模式后，胸牌会显示相机界面。
3. 短按胸牌任一音量键，App 会尝试触发原厂相机的拍照按钮。胸牌显示 `SHUTTER SENT` 时，表示快门已触发。照片由原厂相机处理并存入其默认相册。
4. 短暂离开原厂相机时取景会暂停。Android 仍在共享且在 60 秒内返回相机时，会自动继续。停止共享或长按胸牌确定键会结束当前取景。

原厂相机的快门需要可由 Android 无障碍服务访问，取景画面需要允许系统共享。如果胸牌显示 `TRY AGAIN`，请先确认手机处于拍照模式。部分厂商限制共享取景，或采用无法识别的快门控件，这两种情况下仍可使用自拍屏内置相机。

## 连接和取景

- 手机读取胸牌被动 NFC 标签的 UID。首次用屏幕编号和蓝牙验证码核对设备，成功后 App 保存该 UID 与设备的对应关系。
- 加密蓝牙 GATT 仅交换临时 Wi-Fi 口令和会话密钥。胸牌提供 2.4 GHz WPA2 本地网络，取景和快门都通过 Wi-Fi 传输。数据通过 AES-GCM 进行认证和加密。
- 取景帧为最长边 240 像素的 JPEG，每帧最多 16 KiB。独立 App 使用 180 × 240 像素。胸牌完成解码并刷屏后，手机才发送新的取景帧。手机端发送上限约 15 帧/秒，按此估算取景负载最高约 2 Mbit/s。实际帧率取决于网络、曝光和胸牌解码速度。
- 手机模块按系统提供的画面直接压缩为 JPEG。投屏协议和 JPEG 不携带方向或角度字段。
- App 只读取相机取景，照片使用单独的拍照输出。离开 App 后相机停止取景。会话结束后胸牌关闭临时 Wi-Fi。
- 新版 App 和固件支持自动重连。短暂掉线时，App 最多尝试重连 40 秒，胸牌最多等候 45 秒。重新建立的连接使用新的加密密钥，取景从最新一帧继续。胸牌显示 `RECONNECTING` 时，可以等它自动恢复，也可以短按确定键重新配对。

## 构建

### 手机 APK

发布时用同一把签名密钥签署模块 APK。Release 标签使用 `v<versionName>`，上传唯一的 `passport-xposed.apk`。每次发版前更新 `updates/policy.json` 中对应渠道的 `policyRevision`，保留人工设置的强制更新边界。Release 发布后，GitHub Actions 校验 APK，选择至少五个完整下载且 SHA-256 相符的 CDN，然后更新 `updates` 分支上的渠道指针。普通版读取 stable，预发行版可读取 stable 和 beta。

使用 JDK 17、Android SDK 36 和 Gradle 包装器。模块 APK 内置胸牌固件，请先按下一节构建和打包固件。以下命令适用于 Windows。

```powershell
cd android
.\gradlew.bat :module:assembleDebug :module:lintDebug :app:assembleDebug :app:lintDebug
```

LSPosed 模块生成于 `android/module/build/outputs/apk/debug/module-debug.apk`，独立 App 生成于 `android/app/build/outputs/apk/debug/app-debug.apk`。

### ESP32-C3 固件

构建和打包需要在终端中启用 ESP-IDF 5.5.3。

```text
cd firmware
idf.py build
idf.py merge-bin -o build/passport-selfie-full.bin
```

合并镜像从偏移 `0x0` 刷入。整包刷写会替换当前固件，并可能清除原有设备设置。屏幕和按键驱动来自 [FoloToy 的公开 BSP](https://github.com/FoloToy/ai-passport/tree/main/components/bsp)，其 MIT 许可证随源码保留。

完成手机模块和胸牌固件构建后，在项目根目录用 PowerShell 把安装文件放到 `dist/`。

```powershell
New-Item -ItemType Directory -Force dist | Out-Null
Copy-Item android/module/build/outputs/apk/debug/module-debug.apk dist/passport-xposed.apk
Copy-Item firmware/build/passport-selfie.bin dist/passport-module-app.bin
Copy-Item firmware/build/passport-selfie-full.bin dist/passport-module-full.bin
```

### 协议检查

在项目根目录用 JDK 17 运行下面的命令。用例覆盖投屏协议、系统相机拍照控件匹配，以及 USB 写入、校验、保留绑定和配对消息的解析。

```text
javac -encoding UTF-8 -d android/build/protocol-tests android/shared/src/main/java/io/aipassport/selfie/SecureRecords.java android/shared/src/main/java/io/aipassport/selfie/Wire.java android/app/src/main/java/io/aipassport/selfie/StockShutterMatch.java android/module/src/main/java/io/aipassport/selfie/Esp32C3Flasher.java android/module/src/main/java/io/aipassport/selfie/UsbPairingOffer.java tests/SecureRecordsTest.java tests/StockShutterMatchTest.java tests/Esp32C3FlasherTest.java tests/UsbPairingOfferTest.java
java -cp android/build/protocol-tests io.aipassport.selfie.SecureRecordsTest
java -cp android/build/protocol-tests io.aipassport.selfie.StockShutterMatchTest
java -cp android/build/protocol-tests io.aipassport.selfie.Esp32C3FlasherTest
java -cp android/build/protocol-tests io.aipassport.selfie.UsbPairingOfferTest
```

### 真机验收

模块首次绑定后退出设置页，从桌面碰胸牌，确认桌面直接投出且无需选择 Wi-Fi。单击确定键检查是否进入原厂相机。分别短按上、下键确认拍照，分别长按确认旋转方向相反。短时移出热点覆盖范围后返回，确认自动恢复。长按胸牌确定键或锁屏后确认画面清除。

用 NFC 完成首次配对并确认画面方向和颜色。长按上键检查四个旋转方向，短按两个音量键确认每次只拍一张且相册收到照片。切换前后镜头，断开后重新碰一碰，确认连接恢复。观察快移相机时的取景延迟、帧率，以及切到后台后胸牌画面是否清除。

切换到系统相机时，也需要确认胸牌能看到原厂相机界面、短按任一音量键能触发原厂拍照、照片出现在原厂相册，以及返回桌面后共享停止。
