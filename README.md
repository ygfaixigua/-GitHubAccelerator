# GitHub 加速器（Android）

一个免 root 的安卓端 GitHub 自动加速工具。核心思路：

> 通过 `VpnService` 建立一条**只路由假 DNS 地址**（10.111.222.3/32）的隧道，
> 系统所有 DNS 查询进入隧道后：
> - GitHub 相关域名 → 回答当前最快的节点 IP（手机直连，无任何代理中转）
> - 其他域名 → 原样转发给上游 DNS（223.5.5.5），完全不受影响
>
> 除 DNS 外的所有流量不经过本应用，省电、安全。

## 功能

- 一键开关加速，无需 root
- 节点列表启动时自动联网更新（阿里 DoH，国内可直连），之后每 6 小时自动刷新一次
- 覆盖 `github.com` 及全部 GitHub 子域（含 `*.github.io` 用户主页按需解析）
- 内置兜底节点表，联网失败也能用
- 手动"立即更新加速节点"按钮

## 如何获得 APK（不需要本地任何开发环境）

**方式一：Actions Artifact（最简单）**

1. 在 GitHub 上新建一个仓库（Public 即可）
2. 把本项目全部文件推送上去（`.github/workflows/build.yml` 必须包含）：

   ```bash
   git init
   git add .
   git commit -m "init"
   git branch -M main
   git remote add origin https://github.com/<你的用户名>/<仓库名>.git
   git push -u origin main
   ```

3. 打开仓库页面 → **Actions** 标签 → 点击最新一次运行 → 页面底部 **Artifacts**
4. 下载 `GitHubAccelerator-APK`（内含 debug 和签名 release 两个 APK），传到手机安装

**方式二：Release 下载（推荐，手机浏览器可直接下载）**

```bash
git tag v1.0
git push origin v1.0
```

打上 `v*` 标签后，CI 会自动构建并创建 GitHub Release，以后手机直接访问
`https://github.com/<你的用户名>/<仓库名>/releases` 即可下载 APK，无需登录。

## 关于签名

- 未配置签名密钥时，CI 会自动生成一把临时密钥签名 release 包——**每次构建签名不同**，覆盖安装前需先卸载旧版
- 想固定签名：本地生成 keystore 后 base64 上传为仓库 Secret：

  ```bash
  keytool -genkeypair -v -keystore release.keystore -alias ghaccel \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass 你的密码 -keypass 你的密码 \
    -dname "CN=GHAccel"
  base64 -w0 release.keystore   # 输出内容粘贴到 Secrets → RELEASE_KEYSTORE_BASE64
  ```

## 版本更新

发新版本时改 `app/build.gradle.kts` 里的 `versionCode` / `versionName`，再打新标签即可。

## 本地编译（可选）

需要 JDK 17 + Gradle 8.7（或 Android Studio）：

```bash
gradle assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

## 使用说明

1. 安装后打开 App，点击「开启加速」，系统会弹出 VPN 连接请求，点允许
2. 通知栏出现"加速运行中"即生效，浏览器/GitHub App/命令行 git 全部自动加速
3. 如某天节点失效，点「立即更新加速节点」或重启加速即可

## 已知限制

- 应用内硬编码 DoH（如 Chrome 自带的安全 DNS）会绕过系统 DNS，加速对该类应用不生效
- 需要 Android 5.0+（minSdk 21）
- 节点 IP 来自公共 DNS 解析结果，极端情况下个别 IP 可能仍偏慢，更新一次节点通常可解决

## 目录结构

```
app/src/main/java/com/ghaccel/app/
  Dns.kt          极简 DNS 编解码 + IPv4/UDP 组包
  IpUpdater.kt    节点获取/缓存/按需 DoH 解析
  GhVpnService.kt VPN 服务：DNS 拦截与应答核心
  MainActivity.kt 界面：开关、更新、状态展示
```
