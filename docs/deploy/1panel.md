# 在 1Panel 上部署 LITV 服务端

LITV 服务端是**单个 Go 二进制**（管理台的静态文件通过 `go:embed` 打进这个二进制），
只依赖一个 SQLite 文件和一个数据目录，运行期额外需要 `ffmpeg`。
所以它在 1Panel 上的形态很简单：**一个容器 + 一个端口 + 一个数据目录**，前面挂 1Panel 的 OpenResty 做 HTTPS 反代。

仓库为此准备了四个文件：

| 文件 | 作用 |
|---|---|
| `Dockerfile` | 多阶段构建：编管理台 → 放进 `server/internal/web/www` → 编 `litvd` → 运行时镜像带 ffmpeg |
| `.dockerignore` | 把 android/iOS/产物/运行时数据挡在构建上下文外 |
| `docker-compose.yml` | 单服务编排，映射 28027 与 `./data` |
| `config/config.example.yaml` | 容器版配置模板（路径都在 `/app/data` 下） |

> 与飞牛 fnOS 版的关键差异：fnOS 靠统一网关的 Unix Socket 提供管理台身份；
> 1Panel 没有网关，管理台走**同一个 TCP 端口的密码登录**。`auth.admin_password`
> 建议**留空**——首次打开管理台时会让你自己设一个（哈希存进数据库），比把明文写在
> YAML 里、或者从安装脚本的终端输出里抄一串随机值都稳妥；想固定用某个口令也可以直接填。
> `server.gateway_socket` 则**必须留空**，否则会去 bind 一个不存在的 socket。

---

## 1. 前置条件

- 1Panel ≥ 1.10（用到「编排」与「网站 → 反向代理」）
- 服务器已装 Docker（1Panel 安装时默认带）；**x86_64 或 arm64 都可**（镜像是多阶段构建，架构跟随宿主机）
- 磁盘：程序约 120 MB，数据按使用量（时移 + 录制最吃空间，见 §7）
- 可选：一个已解析到服务器的域名（做 HTTPS 用；纯内网用 IP 也能跑）

---

## 2. 上传代码，准备数据目录

```bash
# 放哪儿都行，示例用 /opt/litv
git clone <你的仓库地址> /opt/litv
cd /opt/litv

# 数据目录：数据库、缓存、录制、时移、config.yaml 全在这里
mkdir -p data
cp config/config.example.yaml data/config.yaml

# 必改：管理台密码；顺手确认 gateway_socket 是空串
vi data/config.yaml

# 容器内以 uid 10001 运行，宿主机目录要对得上，否则启动就报数据库不可写
chown -R 10001:10001 data
```

`data/config.yaml` 里至少确认三处：

```yaml
server:
  gateway_socket: ""        # 1Panel 没有飞牛网关，必须留空
  prefix: ""                # 留空 = 管理台在根路径 https://域名/
auth:
  admin_password: ""        # 留空 = 首次打开管理台时自己设；填了就固定用它
  dev_mode: false           # 千万别开：开了等于无鉴权管理员
```

> `prefix` 就是管理台的挂载路径。留空最省事（根路径，反代不用改写）；
> 想挂在子路径就填 `/litv`，那管理台是 `https://域名/litv/`，反代与客户端地址都要跟着带 `/litv`。

---

## 3. 启动容器

### 方式 0：一键脚本（最快，SSH 一条命令）

```bash
# 先落盘 + 校验再执行；非交互（无 tty）环境必须带 --yes
curl -fsSL -o /tmp/litv-install.sh https://raw.githubusercontent.com/ybd156/litv/main/scripts/install.sh
curl -fsSL -o /tmp/litv-install.sh.sha256 https://raw.githubusercontent.com/ybd156/litv/main/scripts/SHA256SUMS
( cd /tmp && grep ' scripts/install.sh$' litv-install.sh.sha256 | sed 's#scripts/install.sh#litv-install.sh#' | sha256sum -c - ) \
  && bash /tmp/litv-install.sh --yes
```

它会：检查 docker/compose → 建 `/opt/litv/data` 并把属主改成 10001 → **生成一份 `config.yaml`
（管理密码留空，首次打开管理台时自己设）**（已存在则不覆盖）→ 写编排 → **装一个 `litv` 管理命令**
→ 拉镜像 → 启动 → 等健康检查，最后把访问地址和常用命令打印出来。
`litv` 管理命令从固定的发布 tag（`LITV_CLI_TAG`，默认 `v<所装版本>` 或 `v0.1.24`）下载，
并用同 tag 的 `scripts/SHA256SUMS` 校验（`LITV_CLI_SHA256` 可覆盖）；校验不通过时不安装管理命令。
`docker compose pull/up` 失败会回滚到之前的编排文件。

**默认只绑 `127.0.0.1`**（对外交给 1Panel 反代），所以默认不会把端口暴露到公网。

跑起来会**让你选版本**（列出 GHCR 上的版本，回车=最新，也可以直接输 `0.1.24`）：

```bash
# 只想看有哪些版本（先按上面的方式把脚本落盘到 /tmp/litv-install.sh 并校验）
bash /tmp/litv-install.sh --list

# 指定版本 + 指定端口 + 装完就开自动升级（每天 04:30 检查一次）
bash /tmp/litv-install.sh --version 0.1.24 --port 28027 --auto-upgrade daily --yes

# 想让局域网直接访问（不经反代）：加 --public，绑 0.0.0.0
bash /tmp/litv-install.sh --public --yes
```

参数一览：

| 参数 | 作用 | 默认 |
|---|---|---|
| `--version <x.y.z>` | 装哪个版本 | **最新正式版**（有终端时会列出来让你选，回车=最新） |
| `--list` | 只列出可用版本 | — |
| `--dir <路径>` | 安装目录 | `/opt/litv` |
| `--port <端口>` | 宿主端口 | `28027` |
| `--localhost` / `--public` | 绑 `127.0.0.1` / `0.0.0.0` | `127.0.0.1` |
| `--auto-upgrade <daily\|HH:MM\|off>` | 自动升级时间（`weekly` 已不支持，会直接报错） | `off` |
| `--yes` | 不问直接装 | 交互确认 |

脚本是幂等的：重复执行不会覆盖已有 `config.yaml` 和密码。

> ⚠️ 如果你用的是**旧的 raw 地址**，可能被 CDN 缓存住旧版本脚本。要绝对确定拿到的是某次提交的脚本，
> 用提交号固定 URL：`https://raw.githubusercontent.com/ybd156/litv/<提交号>/scripts/install.sh`。

### 方式 A：直接拉 GitHub 上的镜像（推荐，服务器不用编译）

镜像由 `.github/workflows/docker-image.yml` 在 GitHub Actions 里构建并推到 `ghcr.io/ybd156/litv`
（推 `v*` tag 才会同时推「版本号 + `latest`」；main 推送与手动触发只推 `edge` 与 `sha-<short>`，不会覆盖已发布版本或 `latest`）。

1Panel → **应用** → **编排** → **创建编排**，编排内容用仓库里的 **`docker-compose.image.yml`**
（若你用的是自己的 fork，把里面的 `ghcr.io/ybd156/litv` 换成你自己的仓库地址）。

命令行等价写法：

```bash
cd /opt/litv
docker compose -f docker-compose.image.yml up -d
# 锁定版本（推荐，升级时手改这一处）：
LITV_VERSION=0.1.24 docker compose -f docker-compose.image.yml up -d
```

> 镜像目前是 **public**（匿名可拉，2026-11-28 实测），服务器不用登录。
> 若哪天改成 private：要么去 GitHub 仓库 → **Packages** → 该镜像 → **Package settings** 改回 public，
> 要么先在服务器上 `docker login ghcr.io`（token 勾 `read:packages`）。
>
> 只发布了 `linux/amd64`。ARM NAS（飞牛 ARM 机型）见文末「验证边界」。

### 方式 B：1Panel 编排，从源码构建（有完整构建机时用）

1Panel → **应用** → **编排** → **创建编排**：

- 名称：`litv`
- 源码目录：`/opt/litv`（即上面 clone 的位置）
- 编排内容：直接粘贴仓库里的 `docker-compose.yml`
- 点「确认」，首次会自动 `build` 出 `litv-server:0.1.24`

> 构建期间要装 npm 依赖并编译 Go，视机器性能约 3–8 分钟；1Panel 的编排日志里能看到进度。

### 方式 C：先在本机构建，再 `docker load` 到服务器（服务器性能弱、又不能拉 ghcr 时用）

```bash
# 在有 Docker 的机器上，仓库根目录
docker build -t litv-server:0.1.24 --build-arg VERSION=0.1.24 .
docker save litv-server:0.1.24 | gzip > litv-server.tar.gz
# 传到服务器后
gunzip -c litv-server.tar.gz | docker load
```

然后把 `docker-compose.yml` 里的 `build:` 段删掉，只留 `image:`，用 1Panel 编排启动。

### 方式 D：命令行从源码构建（排查用）

```bash
cd /opt/litv && docker compose up -d --build && docker compose logs -f
```

启动成功的标志（`docker compose logs` 里）：

```
TCP 入口已启动  addr=[::]:28027 version=0.1.24
```

---

## 4. 反向代理 + HTTPS

1Panel → **网站** → **创建网站** → 类型选 **反向代理**：

- 主域名：你的域名
- 代理地址：`http://127.0.0.1:28027`
- 点「确认」，再去「HTTPS」里申请证书并开启

代理路径保持 `/` 就行：默认配置里 `server.prefix` 是空串，服务端所有路由（管理台 + API + 流）都挂在根路径上，
管理台就是 `https://域名/`。如果你想把它挂在子路径（例如和别的服务共用域名），
把 `prefix` 改成 `/litv`，再把下面 nginx 段的 `location /` 换成 `location /litv/`，客户端地址也要带 `/litv`。

直播是长连接，1Panel 的反代默认配置容易把它掐断，进「网站 → 配置文件」补上：

```nginx
location / {
    proxy_pass http://127.0.0.1:28027;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;

    # 直播流会挂很久；默认 60s 会让播放器每隔一分钟重连一次
    proxy_read_timeout 3600s;
    proxy_send_timeout 3600s;
    # TS/HLS 分片不能被缓冲，否则起播要多等一整个分片
    proxy_buffering off;
    proxy_request_buffering off;
    # 分片与录制文件下载
    client_max_body_size 0;
}
```

保存后 `nginx -t` 通过即可（1Panel 会自动 reload）。

> 客户端（Android / iOS）里填的服务器地址就是域名本身：`https://域名`（**不要**带 `/app/litv` 这类前缀）。
> 纯内网也可以直接填 `http://内网IP:28027`（不经过反代，`prefix` 为空时路径一致）。
> 如果你把 `prefix` 改成了 `/litv`，客户端和浏览器都要带 `/litv`。

---

## 5. 首次登录与初始化

1. 浏览器打开 `https://域名/` → **看到的是「先设一个管理密码」**（还没设过口令时）：
   自己输一个 ≥8 位的口令，设完直接进入，不用再登一次。
   - 口令的哈希存在数据库里，`config.yaml` 里的 `admin_password` 之后改不动它；
   - 忘了口令：停容器 → 删库里那一条 → 重启 → 页面会重新要求设置。
     ```bash
     docker compose stop
     docker run --rm -v /opt/litv/data:/d alpine sh -c \
       "apk add -q sqlite && sqlite3 /d/litv.db \"DELETE FROM kv WHERE k='auth.admin_password_hash';\""
     docker compose start
     ```
     宿主机上有 `sqlite3` 的话更简单：`sqlite3 /opt/litv/data/litv.db "DELETE FROM kv WHERE k='auth.admin_password_hash';"`。
2. **源管理**：添加你自己的直播源（LITV 不内置任何源）
3. **EPG**：填 XMLTV 地址，或让默认 URL 列表生效
4. **设备**：生成绑定码 → 客户端首次启动时输入（6 位）
5. 客户端「关于」页确认版本与服务端一致

> 先设口令再对外反代：初始化接口是未鉴权的，绑定 `127.0.0.1` 期间只有你自己能开到它。

---

## 6. 验收清单

```bash
# 1) 容器活着：API 探活 + 管理台首页 200
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:28027/api/v1/health
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:28027/

# 2) 版本号
docker exec litv /app/litvd -version

# 3) ffmpeg 在里面（remux / 录制 / 时移都要它）
docker exec litv /usr/bin/ffmpeg -version | head -1

# 4) 数据真的落在宿主机上
ls -l /opt/litv/data          # 应该有 litv.db、config.yaml、cache/…
```

播放侧：用一台设备绑定 → 打开任一自建源频道 → 能看到画面即通。
iOS 与只认 HLS 的播放器走 `/remux/` 路径，这条路依赖 ffmpeg，验收时**至少用 iOS 或网页播放器试一次**。

---

## 7. 数据、备份与容量

`data/` 下的内容全部可迁移：

```
data/config.yaml        配置（含签名密钥 secret；别泄露）
data/litv.db            SQLite：源、频道、设备、EPG、录制记录
data/cache/             环形缓冲落盘、转封装临时分片
data/timeshift/         时移分片（看过的台才有）
data/recordings/        录制文件（最占空间）
```

- 备份：停容器 → 打包 `data/` → 起容器（SQLite 是 WAL 模式，运行中直接拷可能拿到不一致快照）
- 清理：时移有 `max_segments`（默认 12 段 × 64 MB ≈ 768 MB/频道，只在被观看时产生）；
  录制不会自动删，靠管理台手动删或自己加 cron
- 迁移到另一台机器：把 `data/` 整份搬过去，配置里的路径不用改（容器内绝对路径）

---

## 8. 排错

| 现象 | 原因与处理 |
|---|---|
| 容器起来就退出，日志 `数据库打开失败 … permission denied` | `data/` 属主不是 10001。`chown -R 10001:10001 data` |
| 登录一直提示"密码错误" | 用的是首次打开时设的那个口令吗？设过之后 `config.yaml` 里的 `admin_password` 就不再生效（库里哈希优先）。忘了就删 `kv` 里 `auth.admin_password_hash` 那条再重启（见 §5）。改配置后记得 `litv restart` |
| 管理台 404 | 访问路径与 `server.prefix` 不一致：`prefix` 为空时管理台就在 `http://IP:28027/`；填了 `/litv` 就必须访问 `/litv/` |
| 页面全黑（控制台一堆 `/app/litv/assets/*.js` 404 或返回 `text/html`） | 镜像的管理台静态前缀不对：`server.prefix` 为空就必须用 `ADMIN_BASE=/` 构建。`0.1.24` 之前的镜像固定在 `/app/litv/`，升级镜像或自己 `--build-arg ADMIN_BASE=/` 重build |
| 登录页写着「登录已失效 / 这是 Cloudflare 边缘部署」 | 旧镜像按「静态资源 base 是不是 `/`」推断部署形态，把自建 Docker 当成了边缘部署。新镜像只认一条：`GET /api/v1/health` 的 `version` 是 `"edge"` 才算边缘部署；本服务端报的是版本号（如 `0.1.24`）加 `identity`（`gateway` / `password`）。`docker compose pull && docker compose up -d` 升级重启后，文案会变成「未登录或登录已失效」，用 `auth.admin_password` 登录 |
| 反代 502 | 容器没起或端口没映射。`curl 127.0.0.1:28027/api/v1/health` 先确认后端活着 |
| 播放一分钟就断一次 | 反代 `proxy_read_timeout` 还是默认 60s，见 §4 |
| 起播慢、容易卡 | `proxy_buffering` 没关；或宿主机上行不够（`docker stats` 看网络） |
| iOS 黑屏、安卓正常 | `/remux/` 失败，基本是 ffmpeg 缺失或版本太老；`docker exec litv ffmpeg -version` |
| 节目单空 | EPG 地址没配或拉取失败；管理台 EPG 页看最近一次刷新结果 |
| 时间显示差 8 小时 | `server.timezone` 必须是 `Asia/Shanghai` 这类 IANA 名，不是 `+08:00` |
| 端口被占 | 服务端会自动顺延端口并写进日志，但容器映射的是 28027，建议改宿主端口不用顺延 |

---

## 9. 升级与自动升级

用一键脚本装的环境自带 `litv` 命令（在 `/usr/local/bin/litv`，也可以在安装目录里直接跑）：

```bash
litv list              # 远端有哪些版本，* 是当前版本
litv upgrade           # 升到最新
litv upgrade 0.1.25    # 升到指定版本
litv status            # 当前版本 + 健康状态
litv logs -n 200       # 最近日志
```

升级做的事：备份当前 `docker-compose.yml` → 改镜像 tag → `pull` → `up -d` → 最多等 90 秒健康检查。
**健康检查失败会自动回滚到旧版本**并把备份文件留着（`docker-compose.yml.bak.<旧版本>`），所以升级失败不会把你晾在线上。

### 自动升级

```bash
litv auto on           # 每天 04:30 检查一次（systemd timer）
litv auto on 02:15     # 自定义时间
litv auto on 04:30     # 每天 04:30；也接受 HH:MM 格式的具体时间
litv auto status
litv auto off
```

定时任务只做 `litv upgrade --auto`：**没有新版本就什么都不干**（不会重复重启）。没有 systemd 的机器会退化成 crontab。

> 手动装的环境（没用一键脚本）也能用：`# 用与安装脚本相同的固定 tag + SHA256SUMS 校验方式获取：
TAG=v0.1.24
curl -fsSL "https://raw.githubusercontent.com/ybd156/litv/${TAG}/scripts/litv" -o /opt/litv/litv
curl -fsSL "https://raw.githubusercontent.com/ybd156/litv/${TAG}/scripts/SHA256SUMS" -o /tmp/litv-SHA256SUMS
( cd /opt/litv && grep ' scripts/litv$' /tmp/litv-SHA256SUMS | sed 's#scripts/litv#litv#' | sha256sum -c - ) && chmod +x /opt/litv/litv`，
> 然后 `/opt/litv/litv upgrade`。

源码构建部署的升级仍然是这样（`data/` 不受影响）：

```bash
cd /opt/litv && git pull
docker compose up -d --build     # 或用 1Panel 编排里的「重建」
```

**不要改 `auth.secret`**：改了之后所有已下发的播放地址立刻失效（客户端表现为 403）。

---

## 10. 卸载

```bash
# 卸载程序，保留数据（推荐，重装能接着用）
curl -fsSL -o /tmp/litv-uninstall.sh https://raw.githubusercontent.com/ybd156/litv/main/scripts/uninstall.sh
curl -fsSL -o /tmp/litv-uninstall.sh.sha256 https://raw.githubusercontent.com/ybd156/litv/main/scripts/SHA256SUMS
( cd /tmp && grep ' scripts/uninstall.sh$' litv-uninstall.sh.sha256 | sed 's#scripts/uninstall.sh#litv-uninstall.sh#' | sha256sum -c - ) \
  && bash /tmp/litv-uninstall.sh --yes

# 连 /opt/litv/data 一起删（数据库、配置、录播、时移缓存，不可恢复）
bash /tmp/litv-uninstall.sh --purge --yes

# 装在自定义目录、想保留镜像
curl -fsSL .../uninstall.sh | bash -s -- --dir /data/litv --keep-image
```

它做四件事：关掉自动升级（systemd timer / crontab）→ 停容器并删容器网络 →（默认）删本地镜像 →
删 `/usr/local/bin/litv`；最后按 `--purge` 决定删不删整个目录。无 tty 时必须显式 `--yes`，否则默认中止；
目标目录先做 `realpath -m` 规范化并拒绝符号链接，只接受 `/opt/litv`、`/srv/litv`、`~/.litv`、`~/litv` 等白名单安装根；
`.litv.conf` 按白名单逐行解析，不再 `source`。

安全护栏：只接受「目录里有 `docker-compose.yml` 且提到 `ghcr.io/ybd156/litv`」的路径，
并拒绝 `/`、`/opt`、`/usr` 这类系统目录；`--purge` 时还会再确认一次目录内容。
**1Panel 里建的反代它不动**，需要你自己去「网站 → 反向代理」删。

---

## 11. 本次交付的验证边界

- 已核对：`Dockerfile` 的构建步骤与 `packaging/fnos/build.sh` 的 embed 约定一致（`rm -rf` 旧的
  `server/internal/web/www` 再拷 `admin/dist`）；`config/config.example.yaml` 的全部键与
  `server/internal/config/config.go` 的 yaml tag 逐一对应；compose 的路径、端口、uid 与
  `Dockerfile` 一致。
- **镜像已在 GitHub Actions 里真实构建并推送**（2026-11-28）：
  `ghcr.io/ybd156/litv:0.1.24` 与 `:latest` 同 digest `sha256:098f12a1…a5e92a`，
  manifest 为 `linux/amd64`（另有 buildkit 的 attestation manifest），
  匿名拉取 `HEAD /v2/ybd156/litv/manifests/0.1.24` 返回 200 ⇒ 包是 public，服务器免登录可 pull。
  工作流：`.github/workflows/docker-image.yml`（run 46087667511，全套步骤 success，约 2.5 分钟）。
- 本机执行 `docker build` / `docker compose up` 的路径**仍未在本机验证**（本机没有 Docker）；
  上面这条 CI 构建是「镜像能构建出来」的证据，但「容器在你的 1Panel 上跑起来」还需要你那边首次启动。
- 目前只发布 `linux/amd64`。ARM NAS（飞牛 ARM 机型）需要把工作流里的
  `platforms` 改成 `linux/amd64,linux/arm64` 并加 QEMU 步骤，构建时间会涨到 25 分钟以上。
- 脚本类（`scripts/install.sh`、`scripts/litv`、`scripts/uninstall.sh`）：
  已过 `sh -n` 语法检查；`install.sh` 已在真实 1Panel 机器上跑通一次（拉镜像 → 启动 → 健康检查 → 打印密码）。
  **版本选择、自动升级、卸载这三条新路径没有在真实机器上跑过**——逻辑上，
  `litv list` 依赖 GHCR 匿名 token 拉 tag 列表（pull 已实测 200，tag 列表接口本次未单独验证）；
  `auto on` 需要 systemd；`uninstall.sh --purge` 的 `rm -rf` 只有护栏保护，请先不加 `--purge` 跑一次看输出。
