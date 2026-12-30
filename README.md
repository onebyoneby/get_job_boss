# Get Jobs（工作无忧）

一个运行在本机的招聘网站自动化求职工具：用真实 Chrome 浏览器扫码登录，按配置自动检索岗位、过滤不合适的机会、批量打招呼、发送图片简历，并在本地管理页面中查看进度、日志、投递记录与数据分析。
<img width="2023" height="1050" alt="image" src="https://github.com/user-attachments/assets/337a4470-f6ea-4988-9f14-251134afb5f4" />


<img width="2468" height="1246" alt="image" src="https://github.com/user-attachments/assets/6e264fc4-d842-4a08-8b06-93589f6076ed" />

## 功能概览

- **Boss 直聘扫码登录**：点击“打开扫码登录”后弹出浏览器二维码页，扫码成功后自动更新登录状态并保存 Cookie，无需手工复制 Cookie。
- **自动检索与投递**：按“城市 × 关键词”依次搜索、滚动加载岗位、按条件过滤、去重入库、自动打招呼与发送图片简历。
- **可配置搜索间隔**：每个关键词搜索完成后按设定基准停顿（默认 10 秒，实际在基准的 50%~100% 之间随机），降低连续请求触发风控的概率。
- **岗位过滤**：岗位方向、薪资上限、学历、黑名单（公司/岗位/招聘者）、不活跃 HR、已投递/同公司去重。
- **投递行为配置**：AI 生成打招呼语（OpenAI 兼容接口）、默认打招呼语、向已沟通 Boss 重复发送消息、图片简历。
- **投递分析**：岗位统计图表、筛选、CSV 导出、岗位详情查看、拉黑、单岗位投递、手动补录状态。
- **实时日志**：通过 SSE 实时推送投递进度与日志。
- **本地数据存储**：SQLite 单文件保存配置、岗位、投递状态与 Cookie；浏览器使用持久化 profile 保存登录态。

> 界面当前仅开放 **Boss 直聘**，猎聘 / 智联招聘 / 51job 显示“暂未开放”（源码与后端仍保留对应实现）。

## 快速开始

详细步骤见 [INSTALL.md](INSTALL.md)，页面操作见 [USAGE.md](USAGE.md)。

运行环境：**JDK 21**、**Node.js 20+（含 corepack）**、**Google Chrome**、Git。

```powershell
# Windows PowerShell（先在系统里配置好 JDK 21）
.\start-local.ps1
```

```bash
# macOS / Linux
export JAVA_HOME=/path/to/jdk-21
cp -n db/getjobs.db.template db/getjobs.db
chmod +x gradlew
./gradlew bootRun
```

首次启动会自动下载依赖、装配 Patchright 驱动、安装前端依赖并构建管理页面，耗时几分钟；启动后浏览器会自动打开管理页面：

- 管理页面：`http://127.0.0.1:9527`（或 `http://localhost:6866`）
- 健康检查：`http://127.0.0.1:9527/api/health`

## 技术栈

| 层次 | 技术 |
|---|---|
| 语言 / 框架 | Java 21 + Spring Boot 3.5 |
| 浏览器自动化 | Patchright（反检测版 Playwright）驱动本机 Chrome |
| 持久层 | MyBatis-Plus + SQLite（`db/getjobs.db`） |
| 前端 | Next.js 16（静态导出）+ React 19 + Tailwind CSS |
| 构建 | Gradle（Kotlin DSL）+ pnpm / corepack |
| 日志 | Logback（`target/logs/get-jobs.log`） |

## 目录结构

```text
get_jobs/
├── build.gradle.kts              # 构建、Patchright 装配、前端构建
├── start-local.ps1               # Windows 一键启动脚本
├── bin/kill-services.bat         # 结束占用 9527 / 6866 的进程
├── db/getjobs.db.template        # 脱敏后的空数据库模板（表结构 + 下拉字典）
├── front/                        # Next.js 管理端源码
├── src/main/java/com/getjobs/
│   ├── application/              # 控制器、服务、实体、Mapper、启动初始化
│   └── worker/                   # 浏览器管理、平台自动化、任务编排
├── src/main/resources/
│   ├── application.yaml          # 端口、数据源、日志配置
│   └── defaults/page-config.json # 新库首次启动的默认页面配置
├── src/test/java/                # 单元测试
├── INSTALL.md                    # 安装说明
└── USAGE.md                      # 操作说明
```

## 数据与隐私

以下内容只应保存在本地，已被 `.gitignore` 排除，请勿提交或上传到公开仓库：

- `db/getjobs.db`：包含登录 Cookie、个人配置、投递记录与岗位数据
- `browser-data/`：Chrome 持久化目录，包含登录态
- `target/`、`build/`、`front/node_modules/`、`front/.next/`、`src/main/resources/dist/`：构建与日志产物
- 页面「环境配置」中填写的 API Key 会保存在本地数据库 `config` 表中

## 主要 API

| 分组 | 接口 |
|---|---|
| Boss 任务 | `POST /api/boss/start`、`POST /api/boss/execute`、`POST /api/boss/stop`、`GET /api/boss/status` |
| Boss 检索（只读列表） | `POST /api/boss/preview`（可传 `keywords=词1,词2` 临时覆盖关键词） |
| Boss 登录 | `POST /api/boss/login`、`GET /api/boss/login-status`、`POST /api/boss/logout` |
| Boss 配置 | `GET/PUT /api/boss/config` |
| Boss 数据与分析 | `GET /api/boss/list`、`GET /api/boss/stats`、`POST /api/boss/backfill-details` |
| Boss 单岗位投递 | `POST /api/boss/deliver/one?jobUrl=...` |
| 实时进度 | `GET /api/boss/stream`（SSE） |
| 通用配置 | `GET/POST /api/config`、`GET /api/health` |

## 重要说明

- 本项目定位为**本机运行的个人辅助工具**，不适合部署到服务器（招聘平台会识别机房 IP）。
- 自动化操作存在触发平台风控或账号限制的风险，请合理设置搜索间隔与投递数量，遇到验证码时请在浏览器中人工完成；使用风险由使用者自行承担。
- 请遵守目标平台的服务条款与当地法律法规，仅将本工具用于个人求职。
- 许可证：PolyForm Noncommercial 1.0.0，禁止商业用途；版权与上游署名声明见 [LICENSE](LICENSE)。
# get_job_boss
