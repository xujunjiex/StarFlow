---
name: release-replace
description: 发布新版本 release。当用户说"发布版本"、"更新 release"、"替换 release"、"发布新版本"、"提交 release"时使用。支持合并到现有 release 或新建 release；新建版本线时保留上一版本线的最终 APK。
---

# 版本 Release 管理

支持两种模式：
- **合并模式**：同一版本线的小版本合并到该版本线的 release，新内容追加到原有更新日志**上方**，替换当前版本线的旧补丁（tag 和 release 名称为**小版本号**）
- **新建模式**：创建新版本线的 release；**上一版本线的最后一个 release 和 APK 保留，不删除**（适合大版本 0.x.0 / x.0.0）

## 核心概念

- **版本线**：`major.minor`，如 `0.6`、`0.7`、`1.0`
- **大版本 / 新版本线**：minor 或 major 变化（如 0.6.0、1.0.0），有自己的 release 和 tag
- **小版本**：同一版本线内的 patch 变化（如 0.6.1、0.6.5），合并到所属版本线的 release 中
- **⚠️ 合并模式下，release 的 tag 和名称必须是小版本号**（如 v0.6.6），**不是大版本号**
  - 原因：app 的 `UpdateChecker` 从 tag 解析版本号，如果 tag 是 v0.6.0（600），本地 0.6.6（606）会显示 "No update"
  - 合并模式只是把当前版本线的更新日志内容追加到新 release 中，但 tag 必须是当前发布的小版本号
- 合并模式下，小版本的更新内容放在当前版本线原有内容的**上方**（新的在前，旧的在后）
- **同一版本线内，中间发布过的小版本 release 需要删除；上一版本线的最终 release 永久保留。**
- **app 内更新依赖 GitHub `releases/latest`**：新版本发布后，`latest` 必须指向新版本；保留旧版本线不能改变这一点。

示例：

```text
0.12.0 → 0.12.1 → ... → 0.12.5     // 0.12 线内只保留最后一个 0.12.5
0.13.0                              // 新建；v0.12.5 的 Release 和 APK 保留
0.13.1                              // 替换 v0.13.0；v0.12.5 继续保留
0.14.0                              // 新建；v0.13.1 的 Release 和 APK 保留
```

## 执行步骤

### 0. 确认发布信息（每次必须询问）

**在执行任何操作前，必须先询问用户：**

1. **版本号是什么？**（如 0.6.5、0.7.0、1.0.0）
2. **发布模式？** 根据版本号给出建议：
   - **小版本**（仅 patch 变化，如 0.6.4 → 0.6.5）→ 建议「合并模式」，询问合并到哪个版本线
   - **大版本**（minor 或 major 变化，如 0.6.x → 0.7.0）→ 建议「新建模式」

示例询问：
```
当前版本是 0.6.4，你要发布什么版本？
- 小版本 0.6.5（建议：合并到 0.6 版本线，替换当前旧补丁）
- 大版本 0.7.0（建议：新建 release，保留 0.6 版本线最后一个 release）
请选择版本号和模式：
```

用户确认后继续。

---

### 0.5 签名：已固定，不要问用户、不要重复下载

发布包固定使用同一把证书，指纹写在 `app/build.gradle` 的 `starflowPinnedCertSha256`。

- 直接跑 `./gradlew :app:assembleRelease`。缺少 `STARFLOW_SIGNING_*` 时构建脚本会**自动回退**到本机 debug 证书，
  并在构建末尾由 `verifyReleaseCertificate` 校验 APK 证书指纹：**不一致就是 BUILD FAILED**，不需要人工比对、也不需要下载上一版。
- `BUILD SUCCESSFUL` 且日志出现「APK 证书校验通过」即视为签名正确；随后只核对版本号即可：
  ```bash
  & "<SDK>/build-tools/<ver>/aapt.exe" dump badging app/build/outputs/apk/release/app-release.apk | findstr "^package:"
  ```
- **只有 `starflowPinnedCertSha256` 缺失时**（首次接管或更换证书）才需要下载上一版 release 取指纹：
  ```bash
  gh release download v<上一版> --pattern "*.apk" --dir "$env:TEMP/sf-check" --clobber
  & "<SDK>/build-tools/<ver>/apksigner.bat" verify --print-certs "$env:TEMP/sf-check/app-release.apk"
  ```
  把 `certificate SHA-256 digest` 写回 `app/build.gradle` 并提交，之后不再需要这一步。
- ⚠️ 禁止搜索、复制或读取 keystore 文件：安全策略会拦截，也不该让 agent 接触私钥。
- 迁移到私有 keystore 时改为配置 `STARFLOW_SIGNING_*`，构建脚本会自动跳过固定指纹校验；迁移会让老版本无法覆盖升级，需要单独规划。

> 备注：当前分发用的是 Android 调试证书（公钥），任何人都能签同名更新包；长期应迁移到私有 keystore，但不在普通发布里顺手改。

---

### 1. 更新版本号
读取 `app/build.gradle`，更新 versionCode 和 versionName。

**⚠️ versionCode 必须与 `UpdateChecker.parseVersionCode` 公式一致：**
```
versionCode = major * 10000 + minor * 100 + patch
```

| 版本 | versionCode |
|------|-------------|
| 0.3.0 | 300 |
| 0.5.1 | 501 |
| 0.10.0 | 1000 |
| 0.12.5 | 1205 |
| 0.13.0 | 1300 |
| 1.0.0 | 10000 |
| 1.2.3 | 10203 |

**不能用递增数字（如 5→6→7），必须用公式计算。** 否则 app 内检查更新会误报"有新版本"。发布前确认新 versionCode 大于当前线上版本。

### 2. 收集更新内容
**必须查看实际 git 改动，不能编造更新内容。**

```bash
git log --oneline <版本线最后一个tag>..HEAD
```

- 新建模式：基线用**上一版本线的最后一个 tag**
- 合并模式：基线用**当前版本线的最后一个 tag**

将提交整理为分类（中文书写）：
- ✨ 新功能
- 🐛 Bug 修复
- ⚡ 性能优化
- 🔧 其他改动

### 3. 保留上一版本线（仅新建模式）

**新建模式**：**不删除上一版本线的 release，也不删除它的 APK。**

```bash
# 列出所有 release，确认上一版本线的最后一个 release 还在
gh release list
```

- 上一版本线的最终 release/APK 必须保留；按版本号最大的 patch 确认，不要按发布时间猜；
- 不要执行 `gh release delete` 删除上一版本线；
- 不要执行 `gh release delete-asset` 删除上一版本线的 APK；
- 如果当前版本线已经有同名 release/tag，停止并询问，不要静默覆盖。

**合并模式**：跳过此步骤；旧补丁在步骤 10 校验通过后删除。

### 4. 获取当前版本线 release 更新内容（仅合并模式）

```bash
gh release view <当前版本线最后一个tag> --json body
```

- “最后一个 tag”按**同一版本线内 patch 号最大**确定，不按发布时间猜；
- 保存 body，作为新补丁 release 的下方内容；
- **现在不要删除旧补丁 release**；等新 release 创建并通过步骤 10 校验后再删除；
- 不读取、不删除上一版本线的 release。

**新建模式**：跳过此步骤，只写当前版本内容。

### 5. 编写 release notes

**合并模式**：新版本内容放在**最上方**，当前版本线原有内容保留在下方不变：
```
## v0.6.5 更新内容
- ✨ 功能A
- 🐛 修复B

## v0.6.4 更新内容
- 🔧 改动C

## v0.6.0 更新内容
- ✨ 原有功能D
- 🐛 原有修复E
```

**新建模式**：只写当前版本的更新内容：
```
## v0.7.0 更新内容
- ✨ 新功能A
- ✨ 新功能B
- 🐛 修复C
```

**两种模式都必须在末尾包含网盘地址**：
```
**下载说明**：
- 百度网盘：https://pan.baidu.com/s/xxx?pwd=xxx
- 夸克网盘：https://pan.quark.cn/s/xxx（暂无则写"暂无"）
```

旧 release body 拼接前先检查 Markdown 换行；不要把已经挤成一整段的旧 body 原样粘进来。

### 6. 核对版本线保留边界

- **新建模式**：上一版本线的最后一个 release 和 APK 仍在；不删除、不替换。
- **合并模式**：上一版本线保留；当前版本线旧补丁暂不删除，等新 release 校验后处理。
- 两个模式都不得删除其他版本线的 release/APK。

### 7. Git 提交所有改动

**⚠️ 必须在构建之前提交所有改动。** 构建产物应基于已提交的代码。

先检查是否有未提交的改动：
```bash
git status --short
```

如果有除 `build.gradle` 以外的未提交改动，先提交功能改动：
```bash
git add -A
git commit -m "feat: 本次版本的功能改动描述"
```

然后提交版本号更新：

**合并模式**：提交版本号更新 + 打小版本 tag（**必须打 tag**，release 使用小版本 tag）：
```bash
git add app/build.gradle
git commit -m "chore: bump version to X.X.X"
git tag vX.X.X
```

**新建模式**：提交版本号更新 + 打新 tag：
```bash
git add app/build.gradle
git commit -m "chore: bump version to X.X.X"
git tag vX.X.X
```

### 8. 构建 release APK
```bash
./gradlew assembleRelease
```

构建成功即代表证书校验通过（`verifyReleaseCertificate` 会在打包后运行）；再核对 versionCode/版本名，然后进入推送。

### 9. 推送到 GitHub
```bash
git push && git push --tags
```

### 10. 创建 GitHub Release

**合并模式**：使用**小版本 tag** 创建 release（不是大版本 tag！）：
```bash
gh release create <小版本tag> app/build/outputs/apk/release/app-release.apk --title "<小版本tag>" --notes "release notes 内容"
```

**新建模式**：使用新版本 tag 创建 release：
```bash
gh release create vX.X.X app/build/outputs/apk/release/app-release.apk --title "vX.X.X" --notes "release notes 内容"
```

创建后必须校验 app 内更新链路：

```bash
gh api repos/xujunjiex/StarFlow/releases/latest --jq '.tag_name'
gh api repos/xujunjiex/StarFlow/releases/latest --jq '.assets[] | select(.name | endswith(".apk")) | .browser_download_url'
```

- 返回的 tag 必须是本次新版本 tag，且 latest release 必须包含 `.apk`；
- 新 release 不能标成 prerelease/draft；
- 如果 `latest` 仍指向旧版本：
  1. 先确认新 release 没有被误标成 draft/prerelease；
  2. 显式把**新 release** 标记为 Latest：
     ```bash
     gh release edit <新版本tag> --latest
     ```
  3. 再核对 `latest`；
  4. 仍不对，才把旧 release 标记为 prerelease（**保留 APK 和下载计数**），再核对；
  5. 仍不对就停止发布并报告，不要删除旧 APK；
- 校验通过后，合并模式才可删除当前版本线旧补丁：
  ```bash
  gh release delete <当前版本线旧补丁tag> --yes
  ```
  当前版本线若存在多个旧补丁，排除本次新 tag 后逐个删除，只保留本次 release；上一版本线和其他版本线不得删除。
- **绝不删除上一版本线或其他版本线的 release/APK。**

### 11. 更新 Gist 公告
编辑 https://gist.github.com/xujunjiex/7587dcb7b485113ff9a2def3417cc6dc
- `code` 字段递增
- `title` 写**「星译 v{version} 最新版本更新公告」**（含版本号，明确是最新版本）
- `content` 写**「【星译 v{version} 最新版本更新内容】」**开头 + 更新内容 + 后续计划

### 12. 检查并更新 README.md

**每次新版本发布必须检查 README.md**，确保和最新版本一致：

**检查清单：**

| 检查项 | 说明 |
|--------|------|
| 功能描述 | 新增功能是否已在 README 中列出？废弃功能是否已移除？ |
| 版本号/日期 | 如有版本号引用，是否更新？ |
| 截图/GIF | 功能截图是否还是最新 UI？大改版后需更新 |
| 下载链接 | 百度网盘/夸克网盘链接是否有效？ |
| 构建说明 | 环境要求、命令是否有变化？ |
| 项目结构 | 目录描述是否和当前代码一致？ |
| 致谢/参考 | 新增的第三方库是否已列出？ |

**与 release notes 对比检查：**
- README 是**功能全景描述**（长期有效），release notes 是**单版本增量**（仅本次变更）
- release notes 中的新功能如果足够重要，应该在 README 中体现
- 避免 README 和 release notes 有**重复的逐条列举**——README 概括性描述，release notes 细节列举
- 检查 README 中是否有**已过时的描述**（如仍提到已删除的功能）

**更新 GitHub 仓库描述：**
```bash
gh repo edit --description "简短描述（一句话，会显示在 GitHub 项目列表）"
```

**更新 GitHub 仓库主页/网站链接：**
```bash
gh repo edit --homepage "https://example.com"
```

如需更新 README 内容，直接编辑 `README.md` 文件。改动和其他代码一起提交（步骤 7 的 commit）。

### 13. 调整后续计划
根据当前实现进度，移除已完成的计划，补充新发现的需求。

---

## Release notes 格式规范

### 1. 更新内容
按版本号倒序排列。合并模式下新版本内容在上、当前版本线原有内容在下；新建模式只写当前版本。

### 2. 网盘下载地址
**必须包含**，app 内的检查更新功能会自动解析这些链接：
```
**下载说明**：
- 百度网盘：https://pan.baidu.com/s/xxx?pwd=xxx
- 夸克网盘：https://pan.quark.cn/s/xxx（暂无则写"暂无"）
```

### 3. APK 直接下载
创建 Release 时必须上传 APK 文件，app 内的检查更新功能会从 assets 中解析 APK 下载链接。

## 关键规则
- **每次必须先询问版本号和发布模式**，不能自动选择
- 更新内容**必须来自 git log**，不能自己编造
- **⚠️ 合并模式：release 的 tag 必须是小版本号**（如 v0.6.6），不是大版本号
  - 原因：`UpdateChecker` 从 tag 解析版本号，tag 必须与实际发布版本一致
- 合并模式：新内容在上、旧内容在下，**当前版本线原有内容不能改变**
- 合并模式：**同一版本线内中间发布的小版本 release 必须删除；上一版本线不能删除**
- 新建模式：**上一版本线的最后一个 release 和 APK 必须保留**；当前版本线不应已有旧补丁，若存在同名 release/tag 则停止并询问
- **禁止全局删除旧 release APK**；不要为了清理空间删除上一版本线
- **`releases/latest` 必须指向本次新版本**；如果指向旧版本，优先用 `gh release edit <新tag> --latest` 显式标记新版本，仍不对才把旧 release 标为 prerelease；两种情况都保留 APK 和下载计数
- **必须上传 APK 文件**到 Release assets，否则 app 内直接下载更新无法使用
- **必须包含网盘地址**，否则 app 内检查更新无法显示网盘下载选项
- **每次发布必须检查 README.md**：功能描述、下载链接、构建说明是否最新；与 release notes 比对确认无重复/冲突
- 每步完成后向用户确认，不要一口气全部执行完
