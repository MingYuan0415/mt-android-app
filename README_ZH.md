[English](README.md) | **简体中文**

# MicroTech Android

使用 Device Link v1 选择附近的 MicroTech 设备，通过 Android 配对并配置设备的 Wi-Fi。数字比较由系统处理，设备端需要本地确认。连接生命周期与后台策略见[会话模块](app/src/main/java/com/microtech/session/README_ZH.md)。

点「添加设备」并允许访问附近设备。选择设备，在两端核对数字并确认。选择 Wi-Fi 后提交一次，保持 App 在前台直至显示结果。App 会记住上次同步成功的设备，回到前台且蓝牙就绪时自动回连。之后可以从主页的「设备 Wi-Fi」更换网络。

首次连接时可以选择「同步手机位置」。开启后，App 仅在前台连接时获取一次大致位置，通过蓝牙发送给这台设备。设备会长期保存坐标，用于向天气服务查询当地天气。可以在设置中关闭同步。设备离线时，下次连接才会清除位置。

## SD 卡文件

连接支持 File v1 的设备后，从设备首页打开「文件传输」。进入目标目录，点「上传文件」选择手机文档。点设备上的文件即可下载到 `Download/MicroTech/`。两端遇到同名文件时都会为新副本自动改名。

在设置中开启「后台保持连接」，离开 App 后仍可继续传输。关闭此项时，重新连接原配对设备后，可在文件页点「继续」恢复任务。点「取消传输」清理未完成的任务。存储和恢复行为见[文件会话](app/src/main/java/com/microtech/session/README_ZH.md)。

## 快速开始

安装 JDK 25、[CI](.github/workflows/verify.yml) 中列出的 Android SDK 组件及带 pip 的 Python。通过 Android Studio 或 ANDROID_HOME 配置 SDK 路径。可以用 Android Studio 自带的 JDK 启动 Wrapper。[Gradle 守护进程](gradle/gradle-daemon-jvm.properties) 要求 Java 25，本机找不到合适的 JDK 时，自动下载需要联网。用 ./gradlew.bat --version 查看启动器和守护进程的 JVM 信息。

在仓库根目录打开 PowerShell 执行以下命令。

~~~powershell
git submodule update --init --recursive
python -m pip install -r contracts/device_link/requirements.txt
./gradlew.bat assembleDebug
~~~

Linux 使用 ./gradlew。调试 APK 位于 app/build/outputs/apk/debug/。

## 工程指南

- [架构](doc/architecture.md)与[协作指南](AGENTS.md)
- [契约与依赖归属](doc/configuration-governance.md)
- [分级验证](doc/verification.md)与[硬件验收](doc/hardware-validation.md)

App 消费共享协议契约，设备端实现由固件仓库维护。
