[English](README.md) | **简体中文**

# 手机网络转发

[NetworkRelay](NetworkRelay.kt) 在已认证的 NETWORK 通道上转发 TCP 字节流。[会话](../../session/README_ZH.md)管理授权、流量统计及生命周期。[NetworkProtocol](NetworkProtocol.kt) 负责编解码控制消息和逻辑连接帧。

## 目标地址

[NetworkMonitor](NetworkMonitor.kt) 跟踪通过联网验证且未被系统阻止的 Android 默认网络。域名解析与套接字绑定使用同一个 Network。仅允许访问公网域名的 TCP 443 端口。连接器逐个检查解析结果，直接连接检查通过的地址。设备完成 TLS、服务器身份验证及 HTTP 处理。App 按方向统计 TCP 载荷，包含 TLS 开销。

## 并发

读取任务按连接标识分发至有界接收窗口。每个连接独立写入自己的套接字，写入后归还额度。发送任务优先发送控制帧，每个生产者最多排队一帧 DATA。关闭通道释放关联套接字。空闲十秒后释放通道。半关闭状态采用有时限的收尾等待。

## 验证

NetworkProtocolTest 检查共享向量与目标策略。NetworkRelayTest 覆盖转发、窗口、错误及取消。按参数启用的 NetworkHardwareTest 使用诊断固件和仅供测试的 TLS 站点。构建配套的测试镜像前，用 [generate_fixture.py](../../../../../../../../tests/network/generate_fixture.py) 生成配套证书，用 [silent_fixture.py](../../../../../../../../tests/network/silent_fixture.py) 生成静音音频。
