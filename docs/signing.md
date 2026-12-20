# Android 签名与发包

## 一次性配置

仅在可信机器上操作。保留离线加密备份，GitHub Secrets 无法导出恢复。使用拥有仓库管理及环境读写权限的 GitHub CLI 登录，安装 JDK 17。在检查工作流和脚本后运行以下命令，两个参数都是文件路径。

```sh
scripts/setup-signing.sh /private/original.p12 /private/store.pass
```

脚本只操作 Heasitation/EchoMusic 的 `android-signing` 环境。先限制部署来源为 main 分支，检查原证书指纹，再由 GitHub CLI 加密提交 `ANDROID_KEYSTORE_BASE64` 和 `ANDROID_STORE_PASSWORD`。密码文件只含一行，原 PKCS12 密钥和库使用相同口令。已有环境机密时脚本会停止，若首次配置中断，请到 Settings → Environments 检查。遇到 403 请核对仓库环境写入权限。请勿在聊天、工单、仓库文件或命令参数中填写密码和密钥内容。

保护 main 分支，尤其要审核工作流、构建脚本和依赖变更。可在环境里开启必需审核人，开启后，签名任务会等待批准。PR 只做编译和测试。签名环境仅供主分支使用，密钥只传给签名步骤，临时文件随步骤清理。工作流检查包名、证书、版本、对齐及调试标记，产物保留 14 天。

## 日常安装

打开 Actions → Android · 潮音 APK → Run workflow，选择 main，发布字段都留空。main 更新时也会自动构建。使用普通应用包名直接覆盖安装。缺少任一签名参数会停止签名，不会生成新密钥。

如未配置两个机密，仍可在可信本机提交源码后从干净工作区构建普通版，用原密钥签名并检查敏感信息。运行 `python3 scripts/actions-apk.py stage /path/to/signed.apk`，提交生成的 `.github/signed-apk.json` 并推送。需要 Android Build Tools 35.0.0 和 GitHub CLI。此操作将可公开分发的 APK 写入 GitHub Git 对象存储。手动运行对应分支的工作流交付，源码不匹配时不会交付旧包。非 main 分支仅支持此方式。

## 正式发布

获得项目所有者授权后，先更新版本号及递增的 versionCode，检查源码、安装包和更新说明中的敏感信息。在 main 手动运行，填入与 app/build.gradle 一致的三段版本号（不带 v）及中文更新说明。正式发布要求已配置签名环境。流程检查 main 提交、历史版本和附件摘要，创建附注标签并将同一份 APK 与 SHA256SUMS.txt 上传为正式 Release。若标签已创建而附件上传失败，先核对标签指向、附件和运行日志，不要移动标签或覆盖历史安装包。
