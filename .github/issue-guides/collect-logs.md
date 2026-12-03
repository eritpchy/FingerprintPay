# 日志收集指引

▶️ 复现一次 → 📁 导出对应平台的日志 → 🔎 检查并脱敏 → 📎 拖到 Issue 的编辑框

| 使用的平台 | 点击路径 |
| --- | --- |
| Magisk | 底部 **日志** → 若显示标签，选择 **Magisk** → 右上角 **保存日志** → 按屏幕提示找到文件 |
| KernelSU | **设置** → **发送日志** → **保存日志** → 选保存位置 |
| APatch | **设置** → **发送日志** → **保存日志** → 选保存位置 |
| LSPosed | **日志** → 右上角 **保存** → 选保存位置 |
| Vector | **日志** → 右上角的滑杆图标 → **保存问题报告** → 选保存位置（旧版可直接点 **保存**） |

## 按软件查看真实界面截图

<details>
<summary>Magisk · 界面截图</summary>

![Magisk 日志页入口、保存按钮和导出位置](images/magisk-logs.png)

</details>

<details>
<summary>KernelSU 1.0.5 · 界面截图</summary>

![KernelSU 的设置、发送日志、保存日志](images/kernelsu-logs.png)

1.0.5 从首页右上角的齿轮进入设置。新版如在底部显示「设置」，从底部进入。

</details>

<details>
<summary>APatch 11289 · 界面截图</summary>

![APatch 的设置、发送日志、保存日志](images/apatch-logs.png)

</details>

<details>
<summary>LSPosed 1.8.6 · 界面截图</summary>

![LSPosed 底部的日志入口和右上角的保存按钮](images/lsposed-logs.png)

原图来自 crifan 的《LSPosed 界面和功能》，图片已添加红框和步骤编号。[原图来源](https://book.crifan.org/books/android_re_xposed_framework/website/install_xposed/lsposed_ui_function.html#日志) · [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/deed.zh-hans)

</details>

<details>
<summary>Vector 2.2 · 界面截图</summary>

![Vector 的日志入口、日志设置和保存问题报告按钮](images/vector-logs.png)

</details>

## 附加到 Issue

- **Zygisk 模块**：按上表导出 Root 管理器日志，并尽量附上下面的 ADB 日志。使用 Zygisk Next、ReZygisk 或 NeoZygisk 时，请注明名称和版本。
- **Xposed APK**：优先导出 LSPosed 或 Vector 的日志包。若框架和 Root 管理器都报错，可以一起附上各自的日志。
- 确认导出文件有内容。公开上传前检查日志、截图和压缩包里的文件，移除支付密码、账号、订单号、银行卡号、令牌等敏感信息。可上传 `.log`、`.txt` 或 `.zip` / `.gz` 日志包。[GitHub 附件说明](https://docs.github.com/zh/get-started/writing-on-github/working-with-advanced-formatting/attaching-files)

<details>
<summary>ADB 收集日志</summary>

连接设备后，在终端执行：

```sh
adb logcat > fingerprintpay-logcat.txt
```

复现问题后按 `Ctrl+C` 停止，脱敏后把 `fingerprintpay-logcat.txt` 附到 Issue。

</details>
