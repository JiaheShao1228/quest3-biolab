# Quest 3 显微镜实验操作助手

面向显微镜实验教学的 Quest 3 应用。通过头显前置透视摄像头采集画面，在设备端用 ONNX Runtime 离线识别五类显微镜操作，并在界面中提示实验步骤。

## 真机演示

已完成 Quest 3 真机测试，下面的视频展示了实验版 v2.1 的操作流程。

[观看 Quest 3 真机演示（MP4）](./demo.MP4)

## 功能

- 识别摘取目镜、左右移动载玻片夹持机构、前后移动载物台、升降载物台和切换物镜。
- 将识别结果接入五步实验流程，在头显界面更新步骤状态。
- 在头显端进行推理，支持采集、流程和实验三个 Android 构建变体。

## 构建

使用 JDK 17 和 Android SDK Platform 35。用 Android Studio 打开本仓库，或设置 JAVA_HOME 和 ANDROID_HOME，在 Windows PowerShell 中运行：

    .\gradlew.bat :app:assembleExperimentDebug

Windows 仓库路径含中文时，可使用以下命令：

    .\gradlew.bat '-Pandroid.overridePathCheck=true' :app:assembleExperimentDebug

构建结果位于 app/build/outputs/apk/experiment/debug/。另外两个变体的构建任务为 :app:assembleCaptureDebug 和 :app:assembleWorkflowDebug。

源码、Gradle Wrapper 和构建所需的 ONNX 模型均在仓库中。local.properties 由本机 Android Studio 生成。真机运行需要 Quest 3 和摄像头权限。
