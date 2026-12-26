# Tiktok Spark Flow

单用户抖音「续火花」管理工具。通过 Playwright 操作抖音创作者中心，支持扫码登录、同步会话、维护好友名单、发送文字或原生大火花、每日定时执行和失败重试。

**生产环境使用 Docker Compose 部署，本地开发用于调试代码和页面操作。** 容器内通过 noVNC 查看和操作浏览器，本地开发通常直接查看 Chromium 窗口。

> [!WARNING]
> 项目未实现后端接口鉴权，也未设置 VNC 密码。标准 Compose 配置将管理页发布到宿主机所有网络接口的 80 端口，管理页可访问 API 和远程桌面。请限制在可信网络内使用，勿直接暴露到公网。仅在本机访问时，建议使用[本机限定部署](#本机限定部署)。

> [!IMPORTANT]
> 首次生成配置时，**每日自动任务和真实发送均已开启**，默认在北京时间 `00:01` 发送普通文字 `🔥`，当天不重复发送。已有部署沿用保存的配置。首次登录后，请先核对「运行配置」，再保存续火花名单。

本项目仅供个人学习与自动化辅助使用。请遵守抖音平台规则，避免高频或骚扰性操作。使用本项目所产生的风险由使用者自行承担。

## SparkFlow 管理台

![好友管理页面，左侧为好友列表，右侧为续火花名单和最近发送任务](docs/friends.png)

*截图使用模拟数据。*

在「好友管理」中搜索昵称，勾选头像左侧的复选框。右侧名单会随选择更新，点击「保存名单」后，群发和每日任务才会使用新名单。窄屏下，名单和最近任务位于好友列表下方。

| 入口 | 可以做什么 |
| --- | --- |
| 任务中心 | 查看任务进度，点击失败数查看详情。横向滚动可查看完整说明，右侧保留重试入口 |
| 发送历史 | 查看抖音接口已接受的发送记录 |
| 浏览器监控 | 查看实时画面，打开悬浮窗后可切换到其他页面 |
| 运行配置 | 在「每日任务」「浏览器」「邮件提醒」之间切换，点击「保存运行配置」一次保存所有分类的修改 |

## Docker Compose 部署

### 1. 构建后端 JAR

准备 JDK 17、Docker 和 Docker Compose。仓库包含 Maven Wrapper，无需单独安装 Maven。首次构建需要联网下载依赖和镜像。前端由 Docker 构建，部署机无需安装 Node.js。

在项目根目录执行对应平台的命令。

**Linux / macOS**

```bash
./mvnw clean package -DskipTests
```

**Windows PowerShell**

```powershell
.\mvnw.cmd clean package -DskipTests
```

[Dockerfile](Dockerfile) 直接复制 `target/*.jar`，并在构建镜像时单独准备 Linux x64 的 Playwright 驱动。**首次部署或修改后端源码、资源、依赖后都要重新打包**。仅执行 `docker compose up --build` 不会重新编译 Java 代码。发布包不启用 `local-playwright`。

### 2. 选择一种部署方式

#### 标准部署

适用于已限制网络访问的生产服务器。默认挂载项目目录下的 `data/` 和 `logs/`。

```bash
docker compose up -d --build
docker compose ps
```

在宿主机访问 [http://localhost](http://localhost)。从可信内网访问时，将 `localhost` 换成服务器地址。

#### 本机限定部署

在 Windows 上使用 Docker Desktop 验证生产镜像时，推荐使用 [docker-compose.local.yml](docker-compose.local.yml)。需要支持 `!override` 的 Docker Compose 版本。

```bash
docker compose -f docker-compose.yml -f docker-compose.local.yml up -d --build
docker compose -f docker-compose.yml -f docker-compose.local.yml ps
```

访问 [http://127.0.0.1](http://127.0.0.1)。此方式只监听本机 80 端口。Linux Chromium 使用独立的 `chromium-linux` 命名卷，首次使用需重新扫码。好友名单、任务、发送历史、运行配置和日志仍使用宿主机目录。

**两种方式选择其一。** 后续查看日志、更新和停止服务时沿用相同的 Compose 文件组合。不要同时运行读写同一份数据的本地 Java 后端和容器后端，以免争用浏览器资料或重复执行每日任务。

### 3. 验证与更新

以下命令用于标准部署。本机限定部署请将命令中的 `docker compose` 替换为 `docker compose -f docker-compose.yml -f docker-compose.local.yml`。

| 操作 | 命令 |
| --- | --- |
| 查看服务状态 | `docker compose ps` |
| 跟踪前后端日志 | `docker compose logs -f backend frontend` |
| 更新后端（先重新打包 JAR） | `docker compose up -d --build backend` |
| 仅更新前端 | `docker compose up -d --build --no-deps frontend` |
| 重新创建后端容器 | `docker compose up -d --build --force-recreate backend` |
| 停止并移除容器 | `docker compose down` |

打开管理页，确认能显示登录二维码或进入好友管理。容器已启动并不代表抖音已登录。需要查看容器内的浏览器时，按[浏览器与监控](#浏览器与监控)配置。

## 首次使用

1. **扫码登录**。用抖音 App 扫描管理页的二维码。登录状态保存在 Chromium 用户资料中。
2. **核对运行配置**。在「运行配置 → 每日任务」中关闭「每日自动任务」，选择「仅检查」并保存，便于先检查流程。
3. **保存名单**。在「好友管理」中点击「同步好友」，核对昵称和会话类型，勾选目标后点击「保存名单」。再次打开页面会优先读取本地缓存。
4. **检查单个会话**。点击「单独发送」，选择消息类型后点「仅检查会话」。原生大火花会额外检查表情能否唯一定位和点击，不会发送。
5. **检查整份名单**。在「运行配置 → 每日任务」中点击「立即测试」，确认弹窗显示「开始检查」。在「任务中心」核对进度和失败项。
6. **启用正式任务**。确认消息内容、执行时间和重复发送策略，切换到「真实发送」，启用每日自动任务并保存。

## 发送与任务

### 哪些按钮会发送消息

| 入口 | 作用 |
| --- | --- |
| 单独发送 → 仅检查会话 | 检查所选会话，不发送消息 |
| 单独发送 → 确认发送 | 向当前好友真实发送，受当天去重规则约束 |
| 好友管理 → 发送给已选好友 | 确认后创建**真实发送**任务，使用后端已保存的名单。即使运行配置为「仅检查」也会发送，请先保存名单并核对消息 |
| 运行配置 → 每日任务 → 立即测试 | 使用已保存的名单、消息和发送模式立刻执行一次。每日开关关闭时也能测试，不改变定时时间或开关 |
| 每日自动任务 | 按保存的时间和发送模式执行。选择「仅检查」时不发送消息。原生大火花还会核对会话标题、检查表情是否可点击并关闭面板 |
| 任务中心 → 重试失败好友 | 对原任务中的失败项创建新任务，沿用原消息和发送模式。重试前请确认这些好友是否已经通过其他任务补发 |

### 消息类型

- **文字**支持最多 100 个字符。直接输入 `🔥`  会按普通文字发送。
- **🔥 原生大火花**通过笑脸按钮打开表情面板，直接点击「续火花」发送，不附加文字，也不按 Enter。找不到唯一匹配项时停止发送。内部使用保留值 `【抖音原生大火花】` 表示这种消息。
- 单发在「单独发送」弹窗选择类型。批量和每日任务在「运行配置 → 每日任务 → 群发与定时消息」选择并保存。

### 调度、重试与历史

- 每日任务使用 **GMT+8**，每 15 秒检查一次。同一后端进程在设定分钟内只触发一次。如果已有任务排队、运行或等待登录与验证，本次自动触发会跳过。错过计划分钟不会自动补跑。
- 关闭「允许当天重复发送」后，同一昵称当天已有成功记录就会跳过。开启后，每次成功均单独记录。「立即测试」如果真实发送成功，也会影响当天后续任务。
- 批量和每日任务首轮结束后，对可重试的明确失败项**立即补发一次**。仍失败则等 **10 秒**再补发一次。每个任务最多补发两轮，已成功的好友不参与。单独发送不走这套自动补发流程。
- 当前自动补发范围为 HTTP 200 回执中的 `status_code=8610`、`success=false`、`FAIL` 或 `FAILED`。找不到好友、回执超时或需要人工身份验证时，不会据此自动补发。超时后请先核对聊天记录。
- 「任务中心」记录处理结果。标有「仅检查 · 未发送」的任务完成后不会写入发送历史。「发送历史」只记录程序根据抖音发送接口回执判定为已接受的请求，不等待聊天气泡，也不代表对方已收到或已读。
- 登录失效时，可通过「运行配置 → 邮件提醒」设置提醒邮箱和 SMTP，保存配置，并点击「发送测试邮件」验证。一次失效期间只提醒一次，重新登录后恢复提醒。

## 浏览器与监控

浏览器是否显示窗口、操作结束后是否关闭浏览器，由两个独立的配置控制。

| 配置 | 行为 |
| --- | --- |
| 有头运行 | 默认模式。容器内的 Chromium 窗口显示在 Xvfb 虚拟桌面上，本地开发时显示在本机桌面 |
| 无头运行 | Chromium 不创建可见窗口，noVNC 无法显示浏览器画面。切换模式会重建会话，可能需要重新扫码 |
| 常驻浏览器 | Docker 有头模式随服务启动 Chromium，任务结束后保留窗口。本地开发常驻模式请直接操作 Chromium。 |
| 仅执行任务时打开 | 扫码、登录检查、同步和发送按需启动 Chromium。批量任务期间复用会话，任务完成且没有扫码会话时关闭浏览器 |

**需要持续监控时，在 Docker 部署的管理台打开「运行配置 → 浏览器」，选择「有头运行」和「常驻浏览器」，保存后进入「浏览器监控」。** 可打开悬浮窗，切换到其他页面继续观察和操作。按需模式在操作完成后会关闭 Chromium，noVNC 此时只显示虚拟桌面。

[容器启动脚本](start.sh) 启动 Xvfb、x11vnc、websockify 和 Spring Boot。[Nginx](frontend/nginxconf/default.conf) 统一提供管理页和代理服务，无需单独对外发布下列内部端口。

| 访问路径 | 服务 |
| --- | --- |
| `/` | Vue 3 + Element Plus 管理页 |
| `/api/` | Spring Boot 后端，容器端口 `8080` |
| `/novnc/` | noVNC 页面及 WebSocket 连接，容器端口 `6080`，转发到 x11vnc 的 `5900` |

## 数据与备份

| 默认路径 | 内容 |
| --- | --- |
| `data/single-user-profile/` | Chromium 用户资料、登录状态和 Cookie。本机限定部署使用独立命名卷 |
| `data/friends.json` | 好友和会话缓存 |
| `data/friend-selection.json` | 已保存的续火花名单 |
| `data/send-tasks/` | 任务进度、结果及待重试信息 |
| `data/send-history/` | 发送历史 |
| `data/runtime-settings.json` | 每日计划、消息、浏览器模式、重复发送策略和邮件配置 |
| `logs/tiktok-sparkflow.log` | 后端日志 |

静态配置见 [application.yaml](src/main/resources/application.yaml)，包括目录、超时和批量发送间隔。管理页保存的运行配置独立持久化，重新构建镜像不会重置它。

后端启动时会恢复未完成的任务。在另一台机器上恢复数据前，请先确认任务状态和每日计划，避免两个实例重复执行。

备份前先停止服务，再复制 `data/`。本机限定部署若需保留登录状态，还要单独备份 `chromium-linux` 卷，避免执行 `docker compose down -v`。退出登录会清理浏览器资料。不要提交或公开 Cookie、二维码、私信、SMTP 凭据和日志。

## 本地开发与测试

本地开发用于调试 DOM 定位、Playwright 操作和前端交互。最终部署和 noVNC 验收请使用 Docker Compose。

### 后端

使用 JDK 17，在项目根目录启用 `local-playwright`，加载本地运行所需的完整 Playwright 驱动包。

```powershell
# Windows
.\mvnw.cmd spring-boot:run -Plocal-playwright
```

```bash
# Linux / macOS
./mvnw spring-boot:run -Plocal-playwright
```

### 前端

另开终端，使用与项目 Vite 版本兼容的 Node.js LTS 和 npm。

```bash
cd frontend
npm ci
npm run dev
```

访问 Vite 输出的地址，默认 [http://localhost:5173](http://localhost:5173)。[Vite 配置](frontend/vite.config.js) 将 `/api/` 转发到本机 `8080`，将 `/novnc/` 转发到本机 `6080`。直接启动 Java 和 Vite 不会启动 Xvfb、x11vnc 或 noVNC。本地调试建议使用有头 Chromium。

### 验证改动

以下命令在项目根目录执行。Windows PowerShell 将 `./mvnw` 换为 `.\mvnw.cmd`。

```bash
# 后端常规测试
./mvnw test

# 启用独立 Chromium 测试，验证模拟聊天页面的定位与交互
./mvnw -Plocal-playwright "-Dchat.dom.test=true" test

# 前端生产构建（先在 frontend 目录执行 npm ci）
npm --prefix frontend run build
```

模拟页面测试不代表抖音线上页面已验证。后端改动完成后重新打包发布 JAR，通过 Docker Compose 验证扫码、监控和「仅检查会话」。

## 常见问题

| 现象 | 排查方法 |
| --- | --- |
| 找不到 JAR，或部署后仍是旧逻辑 | 按上文重新构建后端 JAR，再构建后端镜像 |
| 浏览器资料被占用 | 检查是否有本地 Java 进程或旧容器正在使用同一份 Profile。先停止冲突进程，再重新创建后端容器 |
| 监控只有提示或空白桌面 | Docker 中确认已选择有头运行和常驻浏览器，检查后端日志中的浏览器启动结果 |
| `/novnc/` 返回 500 或 502 | 确认访问的是 Docker 管理页，检查前后端容器日志以及 websockify 是否已启动 |
| 任务没有按时执行 | 核对 GMT+8 时间、每日开关、已保存名单、同日发送记录，以及当时是否有未完成任务 |
| HTTP 200 但仍显示失败 | 检查 `data/send-tasks/` 对应任务文件里的失败详情。HTTP 状态只说明请求层结果，不能单独证明发送成功 |
