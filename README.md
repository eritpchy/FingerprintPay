

![1](./app/src/main/res/mipmap-xhdpi/ic_launcher.png)
# FingerprintPay
让微信、支付宝、淘宝、腾讯 QQ、云闪付和京东在支持指纹识别的手机上使用指纹支付。

## 最低要求
* 有指纹硬件
* Android 6.0+
* [Magisk](https://github.com/topjohnwu/Magisk)、[Zygisk](https://github.com/topjohnwu/Magisk) 、 [Xposed](https://github.com/ElderDrivers/EdXposed) 或 [APatch](https://github.com/bmax121/APatch) + [Zygisk Next](https://github.com/Dr-TSNG/ZygiskNext)

## 实现原理
1. 利用 Zygisk 或 Xposed 加载指纹支付模块
2. 在指纹支付模块中录入应用的"支付密码"
3. 在对应应用内完成指纹确认，使用该应用的硬件 Android Keystore 密钥进行 AES-GCM 加密。原生模块将配置和密码密文保存在 `/data/adb/fingerprintpay/`；Xposed 由模块 APK 的 Provider 集中保存。密钥不能导出，宿主不保存配置或密码密文副本。
4. 对应程序在支付界面时, 验证手机指纹, 验证成功解密"支付密码"
5. 自动替代用户输入"支付密码", 完成支付操作

## 国内镜像
- [夸克网盘](https://pan.quark.cn/s/dae9bc84d64f)
- [镜像网盘](https://file.xdow.net/fingerprintpay/)
- [加群下载](#提示)

## 使用教程

### Magisk + Zygisk + WebUI

1. 使用 Magisk 26.0 或更新版本，在设置中启用内置 Zygisk 并重启，无需额外安装 Zygisk Next 或 ReZygisk。使用外置 Zygisk 时请关闭内置 Zygisk，避免同时启用。
2. 下载插件: [zygisk-module-xfingerprint-pay-all-release.zip](https://github.com/eritpchy/FingerprintPay/releases)
3. 进入 Magisk Manager 的模块页面安装五合一 ZIP，安装后在 WebUI 调整作用域。
4. 确认启用模块, 重启手机
5. [WebUI-X-Portable](https://github.com/MMRLApp/WebUI-X-Portable) 或[KsuWebUI](https://github.com/KOWX712/KsuWebUIStandalone/releases) 进入模块设置页录入密码后开始使用。

### APatch + Zygisk Next

1. 下载插件: [Zygisk-Next-release.zip](https://github.com/Dr-TSNG/ZygiskNext/releases)
2. 下载插件: [zygisk-module-xfingerprint-pay-all-release.zip](https://github.com/eritpchy/FingerprintPay/releases)
3. 进入 Apatch 管理器, 模块, 安装这几个模块, 没装完不要重启, 安装完毕后再重启手机
4. 开机后确认模块工作是否正常, 若不正常再次重启手机
5. 进入模块设置页录入支付密码后开始使用。

### Xposed

1. 下载并安装插件: [xposed.com.surcumference.fingerprintpay.release.apk](https://github.com/eritpchy/FingerprintPay/releases)
2. 在 LSPosed 或 Vector 中启用模块。8.0.0 预览版只勾选“系统框架”作用域；7.1.1 及更早版本仍按需要勾选支付应用。
3. 重启手机
4. 找到指纹支付app录入支付密码后开始使用。

## 常见问题

1. 为什么在微信或支付宝内看不到指纹支付设置菜单？\
   7.0.0 起不再提供应用内设置菜单，请在 Root 管理器中打开模块 WebUI，或打开“指纹支付”应用进行配置。
2. Magisk 没有 WebUI 入口怎么办？\
   可安装 [WebUI-X-Portable](https://github.com/MMRLApp/WebUI-X-Portable) 或[KsuWebUI](https://github.com/KOWX712/KsuWebUIStandalone/releases)（Android 8.0+），授予 Root 权限后选择“Zygisk - 指纹支付”进行配置。
3. Android 8.1 从 7.1.1 升级到 8.0.0 预览版后，WebUI 显示“指纹支付服务连接中断”怎么办？\
   早期 8.0.0 预览包依赖新版 Android 生物认证服务。8.0.1 在 Android 6-10 使用旧版系统指纹服务，即使设置选择了“系统生物识别”，也可通过内置弹窗验证指纹。Android 11 保持手动输入，需要指纹支付可使用 [7.1.1](https://github.com/eritpchy/FingerprintPay/releases/tag/7.1.1-ci)。
4. Android 17 上使用 Magisk 内置 Zygisk 需要哪个版本？\
   请使用 [Magisk 31.0](https://github.com/topjohnwu/Magisk/releases/tag/v31.0) 或更新版本。

### WebUI 运行时诊断码

反馈运行时错误时，请附上警告卡片上的完整诊断码。多个能力同时异常时，卡片会列出多个码。系统桥接尚未连接时，启动阶段的具体错误可在系统日志的 `FingerprintPay` 标签下查看。

| 诊断码 | 含义 |
| --- | --- |
| `FP-BIO-ANDROID11` | Android 11 的前台认证限制使当前指纹支付链路不可用，支付页可继续手动输入。 |
| `FP-BIO-MISSING` | 系统未提供运行时需要的认证服务。Android 6-10 的兼容路径需要系统指纹服务。 |
| `FP-BIO-INIT` / `FP-INPUT-INIT` | 分别表示初始化生物认证接口、系统输入接口失败。 |
| `FP-WINDOW-OBSERVE` / `FP-WINDOW-READ` | 分别表示配置支付窗口监听失败、处理窗口变化失败。 |
| `FP-BRIDGE-WAIT` / `FP-HANDSHAKE` / `FP-BRIDGE-LOST` | 分别表示尚未连上系统桥接、握手失败、已建立的连接中断。 |
| `FP-BOOT-TIMEOUT` / `FP-WINDOW-TIMEOUT` | 分别表示等待系统启动完成、等待窗口服务就绪超时。 |
| `FP-BRIDGE-INIT` / `FP-DISPATCH` | 分别表示桥接启动异常、桥接线程处理消息异常。 |
| `FP-CONFIG-HOST` / `FP-CONFIG-ROOT` / `FP-CONFIG-EXEC` | 分别检查 WebUI 宿主接口、Root 授权、配置程序执行权限。 |
| `FP-CONFIG-MISSING` / `FP-CONFIG-CONNECT` / `FP-CONFIG-TIMEOUT` | 分别表示配置程序缺失、配置服务连接失败、命令超时。 |
| `FP-STATUS-READ` / `FP-STATUS-REJECTED` / `FP-STATUS-FORMAT` | 分别表示状态请求未完成、服务返回失败、响应格式无效。 |
| `FP-UNSUPPORTED` / `FP-FAILED` | 运行时报告能力不足或失败，当前响应没有提供更具体的原因。 |

## 致谢
* [Magisk](https://github.com/topjohnwu/Magisk)
* [WechatFp](https://github.com/dss16694/WechatFp)
* [Zygisk Next](https://github.com/Dr-TSNG/ZygiskNext)
* [APatch](https://github.com/bmax121/APatch)
* [LSPosed](https://github.com/LSPosed/LSPosed)

## 提示

1. 本软件的网络功能仅限检查自己软件更新功能, 如不放心, 欢迎REVIEW代码.
2. 支付宝、淘宝、微信、QQ、云闪付和京东的支持版本请参考发布说明及镜像站的适配版本。升级支付应用后可能需要重新适配。
3. 自5.0.0版本开始, 如果您**每次**(请注意, 是**每次**!)都识别出错第一次, 属于不正常现象, 正常现象应为首次出错一次,后续正常, 您可以删除系统指纹再重新添加并重新录入支付密码尝试
4. Zygisk Next 需要开启"遵守排除列表", 如果取消, 会导致框架全局排除列表失效. 不保证每个框架都如上述表现, 具体以自己测试结果为准
5. 测试环境: Oneplus Ace5 + Apatch + Zygisk Next
6. Oneplus用户一般是能用上TEE的，用不上请自己找原因

<img src="./doc/qq_group.jpg" alt="QQ交流群: [665167891]" width="500">

#### QQ交流群: [665167891](https://h5.qun.qq.com/h5/qun-share-page/?_wv=1027&k=fCZf_WEKL1Rj_N0gi9JgkH7bfnKj11Wy&authKey=acNcoIs325Uco7v2JZY4NObRFA3sJU%2FWI1%2FH64DkP50cn6HBRUzBZ9cvZGNqmzGi&market_channel_source=665167891_1&noverify=0&group_code=665167891)
