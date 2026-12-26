[English](README.md) | **简体中文**

# Android BLE 传输

[V1BleTransport](V1BleTransport.kt) 基于 Android BLE 实现 [v1 传输接口](../v1/V1Transport.kt)。目标设备由[会话模块](../../session/README_ZH.md)选择。

## 接口与归属

扫描按广播中的完整服务 UUID 匹配。连接过程管理 GATT 服务发现、MTU 协商、CCCD 配置和绑定状态观察。提前收到的 MTU 先记录，当前连接的特征就绪后才启动首次订阅。数字比较由 Android 处理，每代连接可发起一次公开绑定流程。部分系统通过通知展示配对请求。失效绑定需要用户在系统设置中处理。

## 并发与失败

互斥锁串行化操作。回调核对当前 GATT 和连接身份。连接和重订阅通常限时 20 秒，命令限时 12 秒。进入系统配对后，首次订阅、重订阅、认证重试、命令写入与响应共用本轮 120 秒配对期限的剩余时间。每次写入前读取系统绑定状态，迟到的广播仍可表明配对已变化。只有此前未绑定的连接可以主动发起绑定。确认旧绑定已移除时提示用户处理，读取失败时阻止写入但不判为解绑。[TransportEventHub](TransportEventHub.kt) 按连接合并 Wi-Fi 状态，队列溢出通过断开事件上报。断开使当前连接失效，关闭传输释放资源。

## 可选数据通道

认证订阅完成后，GATT 队列按需读取 Stream Info。[套接字适配器](BleStream.kt)使用设备提供的
PSM 建立安全 LE L2CAP 连接。若已绑定设备缓存了旧版单服务表或不完整的 Stream 服务，
每次连接最多尝试一次缓存刷新。该刷新能力取决于 Android 系统实现。

[StreamConnection](../stream/StreamConnection.kt) 维护一个全双工通道和 OPEN 返回的绑定标识。
建链期间收到明确的资源不足响应时，所有重试共用 20 秒建链期限。关闭套接字会唤醒阻塞调用。GATT 断开或配对状态
变更会终止当前通道。文件读写在 GATT 操作队列之外执行。手机每读取 64 KiB 就通过经过认证
的 Stream Consumed 特征报告通道标识和累计读取量。即使 Android 持续授予 CoC 信用额度，
设备也将未读数据限制在 128 KiB 以内。

## 测试边界

DeviceLinkV1Test 覆盖服务结构、事件投递、配对期限及溢出。实际 GATT 时序、绑定安全性和厂商界面需要[真机验证](../../../../../../../../doc/hardware-validation.md)。
