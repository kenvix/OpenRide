# OpenRide

OpenRide 是使用 Kotlin 和 Jetpack Compose 开发的 Android 开源电动车伴侣应用，采用 Material 3 Expressive 设计。支持爱玛车辆协议及雅迪 TTP 蓝牙协议，目标车型包括爱玛小金豆 TZ 系列。

## 功能

| 功能 | 支持情况 |
| --- | --- |
| Android 系统设备关联、车辆选择与移除 | 支持 |
| 系统托管的后台存在监测 | 支持，需要兼容的 BLE 广播与系统设备关联 |
| 按需低功耗 RSSI 采样、接近与远离判断 | 支持 |
| 重启后恢复监测设置、蓝牙状态恢复、有限次错误重试 | 支持 |
| 各车辆独立的距离校准、0.5–5 米估算距离调整、实时参数修改 | 支持 |
| 模拟车辆自动解锁、手动锁车及重复解锁限制 | 支持 |
| 本地活动记录、动态配色、深浅主题、自适应导航 | 支持 |
| 实车解锁、锁车、鸣笛寻车、上下电及状态读取 | 已接入 V1、V2、V3Bind 和 Standard 协议，需要对应车辆钥匙 |
| Standard 车辆的 K0 绑定与 K1 会话恢复 | 支持，派生钥匙加密保存在手机中 |
| 座桶锁 | 已接入 V1、V2、V3Bind 和 Standard 协议 |
| 尾箱锁、车辆自身的感应开关 | 尾箱锁已接入原生协议，车辆感应开关已接入 V2、V3Bind |
| 报警、灯光、停车断电、骑行辅助及便捷设置 | 已接入 Standard 车辆功能面板，实际功能按车辆配置确定 |
| 雅迪 TTP 车主令牌认证、锁车、解锁、上下电、寻车和座桶锁 | 已接入，需要对应车辆的有效车主授权令牌 |

应用通过 Android Companion Device Manager 管理本应用的设备关联。选择关联车辆后，可导入该车辆的钥匙文件，手动读取状态或控制车辆。开启后台监测和感应解锁后，应用在确认接近时建立认证会话，完成解锁后断开连接。车辆在爱玛出行中的绑定信息由官方应用管理。OpenRide 不读取其他应用的私有数据。主页提供独立的模拟车辆以体验感应解锁。

钥匙文件格式和协议类型参见 [车辆协议与钥匙](docs/vehicle-driver.md)。钥匙按车辆蓝牙地址保存，使用 Android Keystore 中的密钥加密，应用备份已关闭。

雅迪的令牌格式、GATT 特征和状态字段参见 [雅迪车辆协议](docs/yadea-protocol.md)。应用根据导入的协议显示车辆功能及对应的官方应用入口。

## 后台监测及电池管理

Android 系统在关联车辆进入通信范围时绑定 `VehiclePresenceService`。服务使用车辆地址过滤 BLE 广播，按 `SCAN_MODE_LOW_POWER` 采样。Android 16.1 及以上使用被动扫描。离开通信范围后结束扫描。没有常驻前台服务、周期性扫描任务、GPS、精确闹钟或应用持有的 WakeLock，也不主动申请电池优化豁免。

蓝牙关闭时释放扫描资源；重新开启后由系统恢复存在监测。用户关闭监测时取消系统观察注册。手机重启并首次解锁后读取已保存的设置并恢复注册。系统设置中的强行停止、撤销权限及部分厂商的后台限制可能需要用户重新打开应用或恢复权限。

校准时在距车辆约 1 米处按日常方式携带手机，采集稳定的 RSSI 中位数。每辆车独立保存校准参数。米制距离是根据传播模型得出的估计值，障碍物、手机姿态和发射功率均会影响准确度。若尚未校准，可使用信号灵敏度设置。

详细的电池验证方法参见 [后台监测与电池验证](docs/power.md)。

## 编译和测试

- JDK 17
- Gradle 9.6.0
- Android SDK Platform 37.1、Build Tools 36.0.0
- 最低运行版本 Android 12（API 31）

使用 Android Studio 打开工程，或运行：

```sh
gradle :core:check :app:assembleDebug :app:lintDebug
```

Windows PowerShell 可使用构建脚本；脚本读取已缓存的 Gradle 9.6.0，也可显式指定工具目录：

```powershell
.\scripts\build.ps1
.\scripts\build.ps1 -GradleHome 'C:\Tools\gradle-9.6.0' -AndroidSdk 'C:\Android\Sdk'
```

调试 APK 位于 `app/build/outputs/apk/debug/`。GitHub Actions 配置包含 Android 编译、检查及 Android 12、Android 16 模拟器界面测试。

无 Android SDK 的环境可使用 Kotlin/JVM 执行核心测试：

```sh
./scripts/test-core.sh
```

Android 界面测试需要模拟器或设备：

```sh
gradle :app:connectedDebugAndroidTest
```

## 模块

- `core`：接近判定、距离校准、存在状态、扫描采样与重试策略、车辆协议、认证会话和模拟车辆。
- `app`：Android 系统设备关联、事件驱动的后台监测、DataStore 配置与活动记录、Material 3 Expressive 界面。
- `app/src/androidTest`：Compose 界面测试。

## 隐私与授权

应用不申请互联网、GPS 定位或通知权限。蓝牙监测需要附近设备权限。车辆关联与控车授权是独立步骤。每次控车均通过车辆身份认证，并在收到命令应答后重新查询车辆状态。感应解锁默认关闭；手动锁车后，需确认远离再重新接近才能再次自动解锁。

## 许可证

[Apache License 2.0](LICENSE)。OpenRide 是独立项目，与爱玛官方应用无隶属关系。
