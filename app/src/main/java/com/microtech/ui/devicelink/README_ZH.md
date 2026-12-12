[English](README.md) | **简体中文**

# Device Link 界面

[界面入口](DeviceLinkApp.kt) 按生命周期收集[会话状态](../../session/README_ZH.md)。[主页](DeviceLinkHomeScreen.kt) 负责导航和设备选择。[展示转换](DeviceLinkPresentation.kt) 从状态快照推导文案、状态色和可用操作。

## 状态与操作

页面通过回调发出操作，宿主处理权限和系统设置，会话管理连接及每台设备的历史。面板显示、焦点和临时输入归页面所有。提交或改用开放网络时清空密码，禁止从保存状态恢复凭据。等待服务时显示加载状态，绑定失败后可重新绑定。事件流中断后可重试会话。

选择候选设备只发起一次连接。设备执行操作期间，可在通信间隙从设置页刷新状态或查询操作。需要手动恢复时，Wi-Fi 页提供设置页入口。扫描中断后，旧结果会标为可能已过期。

## 测试边界

DeviceLinkPresentationTest 验证展示转换。DeviceLinkHomeScreenTest 验证 Compose 语义和操作。布局和可访问性按[设计矩阵](../../../../../../../../doc/design/README.md)单独评审。
