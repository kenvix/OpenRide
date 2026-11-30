# 后台监测与电池验证

## 运行策略

- `CompanionDeviceManager` 管理已选择车辆的存在观察。Android 12–15 使用地址观察 API，Android 16 及以上使用 `ObservingDevicePresenceRequest`。
- `VehiclePresenceService` 仅在系统报告所选车辆存在、用户启用监测、蓝牙开启且具备权限时扫描。蓝牙广告和连接存在事件分别维护。
- 车辆地址过滤、低功耗扫描及 Android 16.1 以上的被动扫描减少通信和处理开销。实时 RSSI 结果不批量延迟，以满足接近判断。500 毫秒内的重复采样及超过 3 秒的迟到采样被忽略。
- 接近判断允许低功耗扫描的间歇性采样。信号过期只设置一个延迟任务。扫描失败后最多连续重试三次，间隔依次为 30、60、120 秒；车辆离开通信范围、蓝牙关闭、权限不可用或用户关闭监测时结束重试。
- 距离校准由用户主动启动，仅在校准期间保存有限数量的临时测量值。退出校准界面或关闭应用界面时结束校准。模拟车辆在应用界面关闭后结束运行。
- GATT 控车驱动应在需要认证和操作时连接，收到车辆确认后关闭连接。RSSI 仅用于触发接近判断，不能代替车辆认证。

## 真机测试

测试设备需安装调试 APK，具备 Bluetooth LE、系统设备关联能力和可用车辆广播。完成附近设备授权并开启监测后，分别验证：

| 场景 | 预期 |
| --- | --- |
| 车辆不在范围内、手机锁屏 | 没有 OpenRide 应用扫描或常驻前台服务 |
| 用户走近车辆 | 系统绑定服务，开始定向采样并记录接近事件 |
| 用户离开车辆范围 | 系统解除绑定，停止应用扫描 |
| 手机重启并首次解锁 | 恢复已启用的系统观察注册 |
| 蓝牙关闭并重新开启 | 关闭时释放扫描，开启后按存在事件恢复 |
| 用户关闭监测 | 取消观察注册和扫描 |
| 用户修改距离及接近时间 | 下一次有效采样采用新参数，无需重启应用 |
| 用户强行停止应用 | 停止监测；重新打开应用后恢复设置 |
| 手机系统限制后台运行 | 记录具体机型、Android 版本、系统限制及实测行为 |

测量电池消耗时，保持设备、系统版本、环境温度、屏幕状态、网络配置和蓝牙车辆广播条件一致。分别记录关闭监测、启用监测但车辆不在范围内、车辆长期在范围内三组条件下的耗电及接近检测延迟。建议使用足够长的相同测试时段，比较每小时耗电、扫描时间、唤醒次数及接近事件延迟。重复测试以降低背景应用的干扰。

连接 ADB 后运行以下脚本采集设备状态；脚本不重置系统电池统计。

```sh
./scripts/collect-power.sh power-before
# 完成指定测试场景后再次采集
./scripts/collect-power.sh power-after
```

对比输出中的应用 UID、电池统计、蓝牙扫描信息、设备空闲状态及服务状态。可结合 Android Studio 的 Power Profiler 和 Android 系统电池页面分析真实设备上的结果。核心 JVM 测试验证逻辑，实际 Android 系统行为和耗电量需通过上述真机测试确认。

## Android 官方资料

- [BLE 后台通信](https://developer.android.com/develop/connectivity/bluetooth/ble/background)
- [配套设备关联](https://developer.android.com/develop/connectivity/bluetooth/companion-device-pairing)
- [CompanionDeviceService](https://developer.android.com/reference/android/companion/CompanionDeviceService)
- [ScanSettings.Builder](https://developer.android.com/reference/android/bluetooth/le/ScanSettings.Builder)
- [电池质量及 WakeLock 优化](https://developer.android.com/blog/posts/battery-technical-quality-enforcement-is-here-how-to-optimize-common-wake-lock-use-cases)
