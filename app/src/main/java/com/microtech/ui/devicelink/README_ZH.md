[English](README.md) | **简体中文**

# Device Link 界面

[界面入口](DeviceLinkApp.kt) 按生命周期收集[会话状态](../../session/README_ZH.md)。[主页](DeviceLinkHomeScreen.kt) 负责导航和设备选择。[展示转换](DeviceLinkPresentation.kt) 从状态快照推导文案、状态色和可用操作。

## 状态与操作

添加设备时才由宿主申请权限。[设备发现页](DeviceDiscoveryScreen.kt)进入时扫描一次，选择后才连接，切换已连接设备需要确认。配对由 Android 处理。服务临时解绑期间保留导航，服务异常时提供重试。

[设备主页](DeviceOverviewScreen.kt)区分蓝牙与设备 Wi-Fi。[配网页](DeviceWifiScreen.kt)进入时扫描，标明旧结果，向会话提交一次凭据。密码仅在当前页面临时保存，提交、改用开放网络、切换设备或退出时清空，不从保存状态恢复。配网期间可返回主页，结果未确认时直接查询。[设置页](DeviceSettingsScreen.kt)集中管理后台保连、设备信息、连接诊断和更换绑定。清空 Wi-Fi 会删除所有已保存网络。

## 测试边界

DeviceLinkPresentationTest 验证展示转换。DeviceLinkHomeScreenTest 验证 Compose 语义和操作。布局和可访问性按[设计矩阵](../../../../../../../../doc/design/README.md)单独评审。
