# AI Passport 自拍屏

用 FoloToy AI Passport 做 Android 手机的外置屏幕和原厂相机快门。

## 实拍演示

<img src="docs/assets/selfie-screen-demo.webp" alt="AI Passport 碰一碰投屏和使用原厂相机拍照的实拍演示" width="360">

## 使用要求

- 手机运行 Android 14 或更新版本，并已安装 LSPosed。
- 胸牌为 FoloToy AI Passport ESP32-C3（8 MB Flash）。
- 准备一根支持数据传输的 USB 线。使用碰一碰投屏时，请开启手机 NFC。

## 用法

### 1. 安装 App 并激活模块

1. 从 [GitHub Releases](https://github.com/daxiaamu/aipassport-selfie-screen/releases/latest) 下载并安装 `passport-xposed.apk`。
2. 打开 LSPosed，在模块列表启用「AI Passport 镜像」（`com.daxiaamu.aipassport.mirror`）。
3. 在模块作用域勾选「系统框架」（`android`）、「系统界面」（`com.android.systemui`）和「NFC 服务」（`com.android.nfc`），然后重启手机。
4. 解锁后打开一次「AI Passport 镜像」。如果首页出现「授予局域网权限」，按提示授权。

以后可在 App 首页的「应用更新」中点「检查更新」。

### 2. 首次安装胸牌固件

1. 打开手机蓝牙，用 USB 数据线连接手机和胸牌。手机如有 OTG 开关，请打开。
2. 在 App 首页点「通过 USB 刷入胸牌固件」，选择「完整安装」，再点「确认刷入」，按提示授予 USB 权限。完整安装会清除胸牌原有的配对和设置。
3. 看到「固件安装完成」后保持数据线连接，按提示授予附近设备权限。App 会自动继续配对。如果提示存在旧配对，在手机的蓝牙设置中取消，回到 App 点「继续安装」。
4. 看到「蓝牙配对完成」后即可拔线。

<img src="docs/assets/firmware-first-install.gif" alt="首次完整安装胸牌固件和自动蓝牙配对的实拍演示" width="640">

### 3. 更新胸牌固件

1. 用 USB 数据线连接手机和胸牌。在首页点「更新胸牌固件」或「通过 USB 刷入胸牌固件」。
2. 点「更新固件（保留绑定）」，按提示授予 USB 权限，保持数据线连接。
3. 等待「固件更新完成」提示，再按提示处理胸牌重启。重新投屏后，可在首页查看胸牌固件版本。

### 4. 投屏和拍照

- 手动投屏时，在 App 首页点「NFC触碰或点我投屏」。
- 胸牌已刷入自拍屏固件时，也可以在首页点「绑定胸牌」，按提示通过 NFC 完成首次绑定。
- 要使用碰一碰，如果首页显示「登记碰一碰标签」，先点该入口，触碰胸牌并核对屏幕上的编号。登记后，解锁的手机碰一下开机的胸牌即可投屏。每次手机重启后，先打开一次 App。
- 单击胸牌确定键打开原厂相机。相机处于拍照模式且已启用音量键拍照时，短按任一音量键即可拍照。
- 长按音量上键或下键，可向相反方向旋转画面。长按确定键或在 App 点「停止投屏」可结束投屏。
