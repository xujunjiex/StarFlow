# 手机安装与数据保护

核心原则：**禁止卸载或清数据；签名或版本不匹配立即停止。**

## 唯一安装入口

```powershell
python guard/install_safe.py app/build/outputs/apk/debug/app-debug.apk --confirm
```

- 多设备连接时加 `-s <序列号>`；省略 `--confirm` 仅做预检不安装。
- 已有安装仅走 `adb install -r`，无卸载、清数据或自动重试路径；禁止用 `adb uninstall`、`pm clear`、`gradlew installDebug` 或 `connected*` 替代（机器级 `guard/gradle-init/device-guard.gradle` 无条件拦截卸载与 `connected*` 任务）。

## 共享签名身份

- debug 与 release 必须共用同一历史发布 keystore，确保不同构建类型与构建机可直接覆盖更新。
- 凭据通过 `STARFLOW_SIGNING_STORE_FILE` / `STARFLOW_SIGNING_STORE_PASSWORD` / `STARFLOW_SIGNING_KEY_ALIAS` / `STARFLOW_SIGNING_KEY_PASSWORD` 环境变量或用户级 Gradle 属性注入，严禁提交 keystore 或写入仓库配置。
- 未配置环境变量时回退本机 debug 证书，并在 `assembleRelease` 末尾由 `verifyReleaseCertificate` 校验固定 SHA-256 指纹，不匹配直接失败。

## 备份与恢复

```powershell
python guard/backup_app.py
python guard/restore_app.py guard/_backups/<备份目录> --confirm-overwrite
```

- 私有备份缺失或校验失败时拒绝恢复（release 包通常不支持 `run-as`）。
- 私有备份不含 `AndroidKeyStore` 系统密钥，卸载后即使恢复备份，已加密 API Key 仍可能无法解密——不能把备份当作更换签名或卸载的兜底。备份仅存本机，不提交不外传。
- `snapshot_state.py` 仅做只读状态查看，多设备须加 `--serial`。
