# 安装说明

本文说明如何在本机把 Get Jobs 跑起来。推荐使用 **Windows 10/11**；macOS / Linux 也可以按 Gradle 通用方式启动。

## 一、环境要求

| 组件 | 要求 | 说明 |
|---|---|---|
| JDK | **21**（必须） | `build.gradle.kts` 的 toolchain 锁定 Java 21，JDK 17 或更低都会编译失败 |
| Node.js | 20 或更高，带 `corepack` / `npm` | 用于安装 Patchright 驱动和构建前端 |
| Google Chrome | 已安装 | 浏览器自动化使用本机真实 Chrome（`channel=chrome`），不是内置 Chromium |
| Git | 任意较新版本 | 拉取代码 |
| 网络 | 可访问 Maven Central、npm、pnpm | 首次启动需要下载依赖；访问 Boss 等国内平台时请关闭境外代理 |
| 端口 | `9527`、`6866` 未被占用 | 后端 API 与管理页面端口 |

> 运行平台：本项目是**本机桌面工具**，不要部署到云服务器；机房 IP 会导致招聘平台不返回数据。

## 二、获取代码

```bash
git clone <你的 GitHub 仓库地址> get_jobs
cd get_jobs
```

也可以直接下载仓库 ZIP 并解压。

## 三、准备数据库

仓库自带 `db/getjobs.db.template`：里面只有表结构和城市/行业等下拉字典，不包含任何个人数据。

启动前需要把它复制为 `db/getjobs.db`：

### Windows（推荐）

直接运行 `start-local.ps1`，脚本会自动在 `db/getjobs.db` 不存在时从模板复制。

也可以手动执行：

```powershell
if (-not (Test-Path 'db/getjobs.db')) {
  Copy-Item 'db/getjobs.db.template' 'db/getjobs.db'
}
```

### macOS / Linux

```bash
cp -n db/getjobs.db.template db/getjobs.db
```

> **升级注意**：以后更新代码时，**不要覆盖或删除已有的 `db/getjobs.db` 和 `browser-data/`**，否则配置、投递记录和登录态都会丢失。建议定期停止服务后备份这两个路径。

## 四、启动服务

### Windows（PowerShell）

1. 确认 JDK 21 已安装，并让 `JAVA_HOME` 指向它。例如：

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13-hotspot"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
java -version   # 应显示 21.x
```

2. 在项目根目录启动：

```powershell
.\start-local.ps1
```

如果 PowerShell 提示脚本被禁止执行，可以临时使用：

```powershell
powershell -ExecutionPolicy Bypass -File .\start-local.ps1
```

或者直接运行 Gradle：

```powershell
.\gradlew.bat bootRun
```

### macOS / Linux

```bash
export JAVA_HOME=/path/to/jdk-21
export PATH="$JAVA_HOME/bin:$PATH"
chmod +x gradlew
./gradlew bootRun
```

### 首次启动会发生什么

1. Gradle 下载 Java 依赖（首次可能较慢）。
2. `installPatchrightDriver` 任务通过 npm 下载 `patchright-core` 并装配到 `build/patchright-driver`。
3. `buildFrontend` 任务检测到 `front/node_modules/next` 不存在时，通过 `corepack pnpm install` 安装前端依赖，然后执行 `next build` 并把产物复制到 `src/main/resources/dist`。
4. 启动 Spring Boot，自动打开管理页面，并初始化 Chrome 浏览器窗口。

如果缺少 `corepack`，先安装 Node.js 20+ 后执行：

```bash
corepack enable
```

如果前端依赖安装失败，可以手动执行：

```bash
cd front
corepack pnpm install
cd ..
./gradlew buildFrontend -PrebuildFrontend
```

如果 Patchright 驱动下载失败，检查 npm 网络后重新执行：

```bash
./gradlew installPatchrightDriver --rerun-tasks
```

## 五、访问与验证

启动成功后：

- 管理页面：`http://127.0.0.1:9527`（程序也会自动打开 `http://localhost:6866`，两个入口都可以访问管理页面）
- 健康检查：`http://127.0.0.1:9527/api/health`，返回 `UP` 即正常
- 运行日志：`target/logs/get-jobs.log`

首次启动会自动从 `src/main/resources/defaults/page-config.json` 写入一份**通用示例配置**；请到页面中改成你自己的关键词、城市、打招呼语等。

## 六、可选配置（AI 与企业微信通知）

不需要手动创建 `.env` 文件，所有配置都在管理页面中完成并保存到本地数据库：

1. 打开左侧「环境配置」：
   - **企业微信 Webhook**：填写群机器人 Webhook 地址，并打开右上角开关后才会推送消息。
   - **API 配置**：`API Base URL` 填任意 OpenAI 兼容接口地址（例如 `https://api.openai.com/v1`），再填写 `AI模型` 与 `API Key`。
2. 打开左侧「AI 配置」：
   - 填写「技能介绍」与「AI 提示词」（提示词支持 5 个 `%s` 占位符）。
   - 打开页面右上角的 AI 启用开关（或在 Boss 页面「AI 生成打招呼语」开关中开启）。

不配置 AI 也能正常使用：Boss 页面会使用「默认打招呼语」发送消息。

## 七、停止服务

- 在启动终端里按 `Ctrl + C`。
- 如果进程在后台运行、端口被占用，可以运行：

```powershell
.\bin\kill-services.bat
```

该脚本会结束占用 `9527` 和 `6866` 端口的进程，并清理 Next.js 开发锁。

## 八、更新代码

```bash
git pull
```

- 数据库结构变更会在启动时自动幂等升级（新增列），**不会清空已有配置**。
- 如果本次更新包含 `front/` 前端代码改动，需要强制重建管理页面后再启动：

```bash
./gradlew buildFrontend -PrebuildFrontend
./gradlew bootRun
```

## 九、常见问题

| 现象 | 原因与处理 |
|---|---|
| `Gradle requires JVM 17 or later... currently JVM 11` | `JAVA_HOME` 指向了旧 JDK，改成 JDK 21 |
| 启动报缺少 `db/getjobs.db` | 先执行 `Copy-Item db/getjobs.db.template db/getjobs.db`（Windows）或 `cp -n`（macOS/Linux） |
| 浏览器没有弹出管理页面 / 日志提示“未找到可用的管理页面” | `src/main/resources/dist` 为空，执行 `./gradlew buildFrontend -PrebuildFrontend` |
| 浏览器没有启动或报找不到 Chrome | 安装 Google Chrome；确认没有被其他程序占用 |
| 页面加载很慢或空白 | 关闭境外代理或 VPN 后重试 |
| 端口被占用 | 运行 `bin/kill-services.bat` 结束旧进程；端口可在 `src/main/resources/application.yaml` 和 `front/server.config.js` 中同时修改，修改后需重建前端 |
| 登录态失效 | 在页面重新扫码登录；确认 `db/getjobs.db` 与 `browser-data/` 没有被删除 |
| 投递无反应或提前停止 | 检查是否已扫码登录、是否配置了打招呼语、是否达到平台当日打招呼上限，或触发了平台安全验证 |

更多使用与风控注意事项见 [USAGE.md](USAGE.md)。
