[English](README.md) | **简体中文**

# Device Link v1

本包维护 Kotlin 协议类型、编解码和命令事务。[BLE](../ble/README_ZH.md) 管理 Android 传输，[会话](../../session/README_ZH.md) 管理产品策略。

## 接口与依赖

[V1Codec](V1Codec.kt) 按 [v1 常量](V1Contract.kt) 检查完整报文，返回[类型化数据](V1Models.kt)或编解码错误。[V1DeviceLinkClient](V1DeviceLinkClient.kt) 通过 [V1Transport](V1Transport.kt) 和 Kotlin 协程工作，无 Android 依赖。远端状态错误和传输失败分别处理。

## 状态与约束

发送命令前须显式调用 connect(address)，链路失效后需重新连接。命令不会隐式扫描或连接设备。传输层在每次写入前执行调用方的检查，包括 ATT 拒绝后的重试。认证事件携带配对版本，调用方可在写入前与传输层的当前版本核对。因本地条件变化跳过写入时，连接仍可使用。客户端使用互斥锁串行交换请求，匹配操作码与请求编号（1–255）。固定的 UNSUPPORTED 响应必须指向本次请求的未知或保留操作码。协商 MTU 不足时只允许 GET_INFO。重连同步返回快照或 MTU 受限结果。调用方保存结果并决定确认时机。关闭客户端会关闭传输。

天气位置命令独立于 Wi-Fi 操作槽。设置位置按纬度、经度顺序编码百分之一度的有符号坐标。设置和清除均以空载荷的 OK 响应确认设备持久化成功。

## 测试边界

DeviceLinkV1Test 使用共享标准向量，覆盖请求顺序、异常报文和恢复逻辑。无线链路验收见[验证指南](../../../../../../../../doc/verification.md)。
