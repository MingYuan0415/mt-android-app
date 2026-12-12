[English](README.md) | **简体中文**

# Android BLE 传输

[V1BleTransport](V1BleTransport.kt) 基于 Android BLE 实现 [v1 传输接口](../v1/V1Transport.kt)。目标设备由[会话模块](../../session/README_ZH.md)选择。

## 接口与归属

扫描按广播中的完整服务 UUID 匹配。连接过程管理 GATT 服务发现、MTU 协商、CCCD 配置和绑定状态观察。数字比较由 Android 处理，每代连接可发起一次公开绑定流程。部分系统通过通知展示配对请求。失效绑定需要用户在系统设置中处理。

## 并发与失败

互斥锁串行化操作。回调核对当前 GATT 和连接身份。普通连接超时为 20 秒，配对使用独立的 120 秒期限。[TransportEventHub](TransportEventHub.kt) 按连接合并 Wi-Fi 状态，队列溢出通过断开事件上报。断开使当前连接失效，关闭传输释放资源。

## 测试边界

DeviceLinkV1Test 覆盖服务结构、事件投递、配对期限及溢出。实际 GATT 时序、绑定安全性和厂商界面需要[真机验证](../../../../../../../../doc/hardware-validation.md)。
