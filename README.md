# flux-panel转发面板 哆啦A梦转发面板

# 赞助商
<p align="center">
  <a href="https://vps.town" style="margin: 0 20px; text-align:center;">
    <img src="./doc/vpstown.png" width="300">
  </a>

  <a href="https://whmcs.as211392.com" style="margin: 0 20px; text-align:center;">
    <img src="./doc/as211392.png" width="300">
  </a>
</p>


本项目基于 [go-gost/gost](https://github.com/go-gost/gost) 和 [go-gost/x](https://github.com/go-gost/x) 两个开源库，实现了转发面板。
---
## 特性

- 支持按 **隧道账号级别** 管理流量转发数量，可用于用户/隧道配额控制
- 支持 **TCP** 和 **UDP** 协议的转发
- 支持两种转发模式：**端口转发** 与 **隧道转发**
- 可针对 **指定用户的指定隧道进行限速** 设置
- 支持配置 **单向或双向流量计费方式**，灵活适配不同计费模型
- 提供灵活的转发策略配置，适用于多种网络场景


## 本仓库改动

本仓库是 `flux-panel` 的改动版（分支 `feat/port-traffic-ranking`），在保留原有功能的基础上新增：

- **端口流量排行**：每 5 分钟采集各端口转发流量，支持今天 / 近 3 天 / 近 7 天 / 近 30 天排行，历史保留 31 天。
- **仪表盘实时速率**：基于节点上报增量的 10 秒滑动窗口，展示总速率、上下行占比、最忙端口与最高用户，2 秒刷新。
- **手机浏览器**：管理员可从首页右上角或「我的 → 流量排行」查看端口统计。r23、r24 的入口在「我的」。旧版缺少菜单时，可在登录后将地址末尾的 `/dashboard` 换成 `/flow-ranking`。转发导入、用户权限和节点监控支持窄屏与横屏。
- **批量删除转发**：在「转发管理」点击「批量删除」，勾选多条转发或按用户、隧道全选。点击「删除所选」核对明细后确认。面板自动分批处理，每批最多 100 条。删除失败的条目会保留勾选，方便重试。

![实时速率](docs/port-flow-ranking/dashboard-realtime-card.png)

![端口流量排行](docs/port-flow-ranking/ranking-today.png)

> 实现说明、测试与踩坑记录见 [docs/port-flow-ranking](docs/port-flow-ranking/README.md)。

## 部署流程

面板镜像和 Linux 节点均使用 `2.0.7-beta-r25`，支持 `amd64` 和 `arm64`。批量导入单次最多处理 100 条，新版节点使用批量下发，旧节点兼容模式速度较慢。已有部署请先备份配置和 SQLite，再升级面板并验证健康状态。使用 r23 节点时，升级面板即可使用批量删除。

### 面板端

#### 首次安装

在 Debian 或 Ubuntu 服务器上，以 root 进入存放面板配置的空目录。用下面的命令安装，选 `1`，两个端口提示直接回车即可。脚本会自动补齐缺少的依赖。Alpine 使用下方专用命令。

```bash
curl -q -fsSL --proto '=https' --proto-redir '=https' https://raw.githubusercontent.com/liang0222/flux-panel/refs/tags/installer-2.0.7-beta-r25.1/panel_install.sh -o panel_install.sh && FLUX_PANEL_PUBLIC=1 bash panel_install.sh
```

**国内服务器一键安装（面板端）**

通过 jsDelivr 下载脚本。首次安装选 `1`，已有面板在原安装目录执行并选 `2`。

```bash
curl -q -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 5 --max-time 15 https://cdn.jsdelivr.net/gh/liang0222/flux-panel@installer-2.0.7-beta-r25.1/panel_install.sh -o panel_install.sh && FLUX_PANEL_PUBLIC=1 bash panel_install.sh
```

面板依赖由系统 APT 或 APK 软件源提供。安装器优先从 Docker Hub 拉取发布镜像，失败时自动改从 GitHub Release 下载对应架构的前后端镜像包（约 200 MiB），校验 SHA-256 后导入。Alpine 使用软件仓库提供的 Docker Compose，其他系统缺少兼容版本时会从 GitHub 下载。

首次安装如果发现旧 Compose 容器、同名面板容器或 `sqlite_data` / `backend_logs` 命名卷，脚本会列出冲突资源并询问是否清理。输入 `y` 会停止并删除列出的容器及命名卷，数据无法恢复。输入其他内容会保留旧资源并退出，确认归属后再重试。旧项目含 MySQL 等其他服务时，先使用 `FLUX_PANEL_PROJECT` 指定新项目名，再决定是否清理仍冲突的命名卷。

**Alpine 一键安装（面板端）**

在启用 `main` 和 `community` 软件源的 Alpine 3.22 及以上版本主机上运行。脚本会补齐 Bash、Python、OpenSSL、Docker 和 Compose，通过 OpenRC 配置 Docker 开机启动。

```sh
apk add --no-cache curl ca-certificates && curl -q -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 5 --max-time 15 https://cdn.jsdelivr.net/gh/liang0222/flux-panel@installer-2.0.7-beta-r25.1/panel_install.sh -o panel_install.sh && FLUX_PANEL_PUBLIC=1 sh panel_install.sh
```

安装完成后打开 `http://服务器IP:6366/`。如果改过前端端口，用实际端口替换 `6366`。防火墙或云安全组有入站限制时，只需允许访问来源连接前端端口。后端默认继续监听本机 `127.0.0.1:6365`。

`FLUX_PANEL_PUBLIC=1` 允许通过服务器 IPv4 访问前端。用 HTTPS 反代或只需本机访问时，命令末尾使用 `bash panel_install.sh` 即可，前端会监听 `127.0.0.1`。长期公网使用请配置 HTTPS。

#### 面板端手动部署（不使用一键脚本）

手动部署适用于需要自己管理 Docker Compose、端口和数据目录的 Debian 或 Ubuntu 服务器。先安装 Docker Engine 和 Compose v2，再执行下面的命令。脚本不会接管旧容器或旧命名卷，手动部署请使用新的空目录，或者先确认现有 Compose 项目归属。

```bash
set -eu
mkdir -p /opt/flux-panel
cd /opt/flux-panel
VERSION=2.0.7-beta-r25

curl -q -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 10 --max-time 60 \
  "https://cdn.jsdelivr.net/gh/liang0222/flux-panel@${VERSION}/deploy/docker-compose.registry.yml" \
  -o docker-compose.yml
curl -q -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 10 --max-time 60 \
  "https://cdn.jsdelivr.net/gh/liang0222/flux-panel@${VERSION}/deploy/.env.example" \
  -o .env.example
cp .env.example .env

JWT_SECRET="$(openssl rand -hex 32)"
INITIAL_ADMIN_PASSWORD="$(openssl rand -hex 24)"
sed -i "s/^JWT_SECRET=.*/JWT_SECRET=${JWT_SECRET}/" .env
sed -i "s/^INITIAL_ADMIN_PASSWORD=.*/INITIAL_ADMIN_PASSWORD=${INITIAL_ADMIN_PASSWORD}/" .env
sed -i 's/^FRONTEND_BIND_IP=.*/FRONTEND_BIND_IP=0.0.0.0/' .env
chmod 600 .env

docker compose -f docker-compose.yml --env-file .env config --quiet
docker compose -f docker-compose.yml --env-file .env pull
docker compose -f docker-compose.yml --env-file .env up -d --wait
docker compose -f docker-compose.yml --env-file .env ps
curl -fsS http://127.0.0.1:6365/flow/test
printf '\n登录账号：admin_user\n初始密码：%s\n' "$INITIAL_ADMIN_PASSWORD"
```

默认前端地址是 `http://服务器IP:6366/`，后端只监听 `127.0.0.1:6365`。外部节点通过前端地址连接时，节点地址填写 `http://服务器IP:6366`。需要让节点直连后端时，编辑 `.env` 的 `BACKEND_BIND_IP`，只填写节点可达且已限制防火墙来源的地址，然后执行 `docker compose ... up -d --wait` 重新创建容器。首次登录后立即修改初始密码。

#### 首次登录

默认管理员账号是 `admin_user`。首次安装会生成随机密码，在服务器的面板安装目录执行：

```bash
sed -n 's/^INITIAL_ADMIN_PASSWORD=//p' .env
```

使用输出的密码登录后，在面板内修改密码。沿用旧 SQLite 数据库时，继续使用原管理员账号和密码。`.env` 中的初始密码只用于创建首个管理员。

#### 升级已有面板

更新前先备份 SQLite 和安装目录中的配置。安装器 `installer-2.0.7-beta-r25.1` 修复了 Docker 返回挂载顺序变化时误报部署文件已变更的问题。更新入口支持从 `/root` 等目录运行，选择 `2` 后会根据现有前后端容器的标签自动定位安装目录，并使用原来的 `docker-compose.yml` 和 `.env`。当前更新目标为 `2.0.7-beta-r25`，保留已有端口、监听地址和数据。

```bash
curl -q -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 5 --max-time 60 https://raw.githubusercontent.com/liang0222/flux-panel/refs/tags/installer-2.0.7-beta-r25.1/panel_install.sh -o panel_install.sh && bash panel_install.sh
```

国内服务器可将上述地址换成 `https://cdn.jsdelivr.net/gh/liang0222/flux-panel@installer-2.0.7-beta-r25.1/panel_install.sh`。脚本内的镜像版本和 Compose 摘要固定到 r25。

**遇到“拉取镜像失败”** 时，先用上面的命令下载新版脚本。默认沿用 `.env` 中的自定义镜像。若要将之前的本地热修或固定版本切回发布版，在下载脚本的目录执行以下命令并选 `2`。此命令直接使用 GitHub 镜像包，更新成功后移除 `FLUX_BACKEND_IMAGE` 和 `FLUX_FRONTEND_IMAGE` 两项覆盖。需要优先尝试 Docker Hub 时，将 `github` 换成 `release`。

```bash
FLUX_PANEL_IMAGE_SOURCE=github bash panel_install.sh
```

旧版脚本提示“当前目录缺少现有 Compose 或 .env”时，可先用 `docker inspect -f '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' springboot-backend` 查看原安装目录，进入该目录后重新执行更新。若原目录中的配置已经丢失，需要先恢复原配置。手动部署、IPv6、备份和回滚见[部署指南](deploy/README.md)。

<details>
<summary>已有面板仅监听本机时，开放前端 IP 访问</summary>

在 `panel_install.sh`、`docker-compose.yml` 和 `.env` 所在的安装目录执行。命令会核验容器归属，只重建前端，并保存 IPv4 监听地址。

```bash
bash <<'BASH'
set -e
umask 077
source ./panel_install.sh
panel_init
work=$(mktemp -d "$PANEL_DIR/.flux-panel-access.XXXXXX")
panel_lock || { rmdir -- "$work"; exit 1; }
trap 'rm -f -- "$work/docker-compose" "$work/containers.json" "$work/old.env" "$work/new.env"; rmdir -- "$work" "$PANEL_DIR/.flux-panel.lock"' EXIT
panel_prepare_dependencies update "$work"
panel_identify_existing "$work"
cp -p -- "$PANEL_ENV" "$work/old.env"
sed '/^FRONTEND_BIND_IP=/d' "$PANEL_ENV" > "$work/new.env"
printf '\nFRONTEND_BIND_IP=0.0.0.0\n' >> "$work/new.env"
mv -- "$work/new.env" "$PANEL_ENV"
if ! panel_compose "$PANEL_FILE" "$PANEL_ENV" up -d --no-deps --no-build --pull never --wait frontend; then
  mv -- "$work/old.env" "$PANEL_ENV"
  panel_compose "$PANEL_FILE" "$PANEL_ENV" up -d --no-deps --no-build --pull never --wait frontend
  exit 1
fi
BASH
```

</details>

### 节点端

1. 打开「网站配置 → 节点连接的面板地址」（旧版叫「面板后端地址」）。如果节点服务器和你的浏览器使用同一个地址访问面板，点「使用当前面板地址」，再保存。外部节点用 `https://面板域名` 或 `http://服务器IP:6366`（自定义前端端口请替换）。仅同机使用时可填 `127.0.0.1:6365`。自建反向代理需转发 `/flow/test`、`/flow/upload`、`/flow/config` 和 `/system-info`（WebSocket）。
2. 在「节点监控」新增节点，点击「安装」。把复制的命令粘贴到节点服务器执行。
3. 回到「节点监控」，确认节点显示在线。

面板和节点装在同一台服务器时，如果配置的后端地址不可达，安装脚本会检查本机 Docker 面板并验证节点密钥。验证通过后，节点直接连接本机后端，无需开放后端公网端口。

也可以在节点服务器手动运行安装器，选 `1` 后按提示填写面板地址和节点密钥：

```bash
(curl -q -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 5 --max-time 15 -o ./install.sh https://raw.githubusercontent.com/liang0222/flux-panel/refs/tags/2.0.7-beta-r25/install.sh || curl -q -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 5 --max-time 15 -o ./install.sh https://cdn.jsdelivr.net/gh/liang0222/flux-panel@2.0.7-beta-r25/install.sh) && bash ./install.sh
```

**国内服务器一键安装（节点端）**

通过 jsDelivr 下载脚本，节点二进制优先走 jsDelivr 压缩包，再回退到其他下载源。运行后选 `1`，填写节点能访问的面板地址（如 `http://面板公网IP:6366`）和对应的节点密钥。

```bash
curl -q -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 5 --max-time 15 https://cdn.jsdelivr.net/gh/liang0222/flux-panel@2.0.7-beta-r25/install.sh -o install.sh && FLUX_AGENT_DOWNLOAD=mirror bash install.sh
```

**Alpine 一键安装（节点端）**

在 Alpine 主机上运行下面的命令，选 `1` 安装。脚本会自动补齐 Bash、curl、证书和 flock，创建 OpenRC 节点服务并启用开机启动。节点使用静态 Linux 二进制，兼容 Alpine 的 musl 环境。

```sh
apk add --no-cache curl ca-certificates && curl -q -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 5 --max-time 15 https://cdn.jsdelivr.net/gh/liang0222/flux-panel@2.0.7-beta-r25/install.sh -o install.sh && FLUX_AGENT_DOWNLOAD=mirror sh install.sh
```

Alpine 使用 `rc-service flux_agent status` 查看状态、`rc-service flux_agent restart` 重启。节点日志保存到 `/var/log/flux_agent.log`，内存设置保存在 `/etc/conf.d/flux_agent`。安装、更新和卸载沿用同一个菜单，更新会保留节点身份、连接配置和转发规则。

通用命令从 GitHub 下载脚本失败时自动改用 jsDelivr。安装器先检查面板地址和节点密钥。国内模式优先从 jsDelivr 下载对应架构的 gzip 压缩包，自动解压后核对脚本内固定的 SHA-256。CDN 不可用时依次尝试其他下载源。普通模式优先使用 [GitHub Release](https://github.com/liang0222/flux-panel/releases/tag/2.0.7-beta-r25)。下载过程显示进度和具体错误，失败时保留已有节点服务。

节点压缩包由发布流水线自动生成并保存到独立的 `agent-版本号` 标签，每个文件小于 20 MB，供 jsDelivr 分发。流水线会从公网 CDN 下载两个架构的文件，与构建产物逐字节比较，通过后才公开 Release。r21 及以上版本的节点会把当前 GOST 服务监听端口报告给面板，分配隧道和转发端口时会跳过这些端口。已有面板可以直接使用新版节点脚本，旧节点仍可连接，但需升级节点端才能启用运行端口检查。

已有节点因地址填错而离线时，在「网站配置」保存正确地址，再回「节点监控」复制原节点的安装命令，在原节点服务器执行即可。菜单 `2` 只升级程序，会继续使用原地址。

节点连不上时，在节点服务器测试配置地址的 `/flow/test`，应返回 `test`。这一步只检查 HTTP 连通性，节点在线以「节点监控」为准。旧版面板和节点请成套使用。原版 `bqlpfy/flux-panel` 的 `2.0.7-beta` 后端使用 URL 参数认证，当前 fork 的节点使用 `X-Node-Secret` 请求头。服务日志用 `journalctl -u flux_agent -n 50 --no-pager` 查看。

#### 节点端手动安装（不使用安装器）

下面命令适用于 Debian、Ubuntu 和其他使用 systemd 的 Linux 节点。它直接下载经过 gzip 压缩的节点二进制，解压后用 SHA-256 校验，再创建 systemd 服务。`PANEL_ADDR` 填面板地址，`NODE_SECRET` 填「节点监控」中复制的节点密钥。

```bash
set -eu
apt-get update
DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends curl ca-certificates gzip python3

VERSION=2.0.7-beta-r25
PANEL_ADDR='http://面板公网IP:6366'
NODE_SECRET='从节点监控复制的密钥'
curl -fsS "$PANEL_ADDR/flow/test" | grep -qx test
printf 'X-Node-Secret: %s\n' "$NODE_SECRET" | \
  curl -fsS "$PANEL_ADDR/flow/upload" -H @- -H 'Content-Type: application/json' --data-binary '[]' | grep -qx ok
case "$(uname -m)" in
  x86_64) ARCH=amd64 ;;
  aarch64|arm64) ARCH=arm64 ;;
  *) echo '不支持的节点架构' >&2; exit 1 ;;
esac
BASE="https://cdn.jsdelivr.net/gh/liang0222/flux-panel@agent-${VERSION}"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf -- "$TMP_DIR"' EXIT
curl -fL --connect-timeout 10 --max-time 300 "$BASE/gost-$ARCH.gz" -o "$TMP_DIR/flux_agent.gz"
curl -fL --connect-timeout 10 --max-time 60 "$BASE/SHA256SUMS" -o "$TMP_DIR/SHA256SUMS"
gzip -dc "$TMP_DIR/flux_agent.gz" > "$TMP_DIR/flux_agent"
EXPECTED="$(awk -v name="gost-$ARCH" '$2 == name { print $1; exit }' "$TMP_DIR/SHA256SUMS")"
test "$EXPECTED" != ""
printf '%s  %s\n' "$EXPECTED" "$TMP_DIR/flux_agent" | sha256sum -c -

install -d -m 700 /etc/flux_agent
install -m 0755 "$TMP_DIR/flux_agent" /etc/flux_agent/flux_agent
python3 - "$PANEL_ADDR" "$NODE_SECRET" <<'PY'
import json
import os
from pathlib import Path
import sys

config = {"addr": sys.argv[1], "secret": sys.argv[2]}
path = Path('/etc/flux_agent/config.json')
path.write_text(json.dumps(config, ensure_ascii=False) + '\n', encoding='utf-8')
os.chmod(path, 0o600)
PY
test -e /etc/flux_agent/gost.json || printf '{}\n' > /etc/flux_agent/gost.json
chmod 600 /etc/flux_agent/gost.json

cat > /etc/systemd/system/flux_agent.service <<'UNIT'
[Unit]
Description=Flux Agent Proxy Service
After=network-online.target
Wants=network-online.target

[Service]
WorkingDirectory=/etc/flux_agent
ExecStart=/etc/flux_agent/flux_agent
Environment="GOMEMLIMIT=512MiB"
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable --now flux_agent
systemctl is-active --quiet flux_agent
systemctl status flux_agent --no-pager
```

手动升级只替换二进制，不要覆盖 `config.json`、`device.id` 或 `gost.json`。先下载并校验新二进制，再执行下面命令：

```bash
systemctl stop flux_agent
install -m 0755 /path/to/verified/flux_agent /etc/flux_agent/flux_agent
systemctl start flux_agent
systemctl is-active --quiet flux_agent
journalctl -u flux_agent -n 50 --no-pager
```

Alpine 使用 OpenRC 时，把上面的二进制和 `config.json` 步骤完成后，创建 `/etc/init.d/flux_agent`：

```sh
cat > /etc/init.d/flux_agent <<'EOF'
#!/sbin/openrc-run
name="Flux Agent Proxy Service"
description="Flux Agent proxy node"
command="/etc/flux_agent/flux_agent"
directory="/etc/flux_agent"
pidfile="/run/flux_agent.pid"
supervisor=supervise-daemon
respawn_delay=5
respawn_max=5
respawn_period=60
export FLUX_AGENT_MEMLIMIT
output_log=/var/log/flux_agent.log
error_log=/var/log/flux_agent.log
EOF
chmod 0755 /etc/init.d/flux_agent
printf 'export FLUX_AGENT_MEMLIMIT="512MiB"\n' > /etc/conf.d/flux_agent
rc-update add flux_agent default
rc-service flux_agent start
rc-service flux_agent status
```

## 免责声明

本项目仅供个人学习与研究使用，基于开源项目进行二次开发。  

使用本项目所带来的任何风险均由使用者自行承担，包括但不限于：  

- 配置不当或使用错误导致的服务异常或不可用；  
- 使用本项目引发的网络攻击、封禁、滥用等行为；  
- 服务器因使用本项目被入侵、渗透、滥用导致的数据泄露、资源消耗或损失；  
- 因违反当地法律法规所产生的任何法律责任。  

本项目为开源的流量转发工具，仅限合法、合规用途。  
使用者必须确保其使用行为符合所在国家或地区的法律法规。  

**作者不对因使用本项目导致的任何法律责任、经济损失或其他后果承担责任。**  
**禁止将本项目用于任何违法或未经授权的行为，包括但不限于网络攻击、数据窃取、非法访问等。**  

如不同意上述条款，请立即停止使用本项目。  

作者对因使用本项目所造成的任何直接或间接损失概不负责，亦不提供任何形式的担保、承诺或技术支持。  


请务必在合法、合规、安全的前提下使用本项目。  

---
## ⭐ 喝杯咖啡！（USDT）

| 网络       | 地址                                                                 |
|------------|----------------------------------------------------------------------|
| BNB(BEP20) | `0x755492c03728851bbf855daa28a1e089f9aca4d1`                          |
| TRC20      | `TYh2L3xxXpuJhAcBWnt3yiiADiCSJLgUm7`                                  |
| Aptos      | `0xf2f9fb14749457748506a8281628d556e8540d1eb586d202cd8b02b99d369ef8`  |

[![Star History Chart](https://api.star-history.com/svg?repos=bqlpfy/flux-panel&type=Date)](https://www.star-history.com/#bqlpfy/flux-panel&Date)
