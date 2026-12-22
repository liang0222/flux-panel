#!/bin/sh

# Alpine 默认使用 ash。先补齐 Bash，再进入下面的事务式安装流程。
if [ -z "${BASH_VERSION:-}" ]; then
  if ! command -v bash >/dev/null 2>&1; then
    if [ "$(id -u)" = 0 ] && command -v apk >/dev/null 2>&1; then
      apk add --no-cache bash curl ca-certificates flock || exit 1
    elif [ "$(id -u)" = 0 ] && command -v apt-get >/dev/null 2>&1; then
      apt-get -o DPkg::Lock::Timeout=60 update &&
        DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l apt-get -o DPkg::Lock::Timeout=60 \
          install -y --no-install-recommends bash curl ca-certificates util-linux || exit 1
    else
      echo '❌ 请以 root 运行，或先安装 Bash。支持 Alpine apk 和 Debian/Ubuntu apt-get。' >&2
      exit 1
    fi
  fi
  exec bash "$0" "$@"
fi

# 发布任务会用构建产物核对脚本内固定的 SHA-256；镜像站只负责传输。
AGENT_REPO="liang0222/flux-panel"
AGENT_RELEASE_TAG="2.0.7-beta-r22"
INSTALL_DIR="/etc/flux_agent"
SERVICE_DIR="/etc/systemd/system"
OPENRC_CONF_DIR="/etc/conf.d"
OPENRC_PIDFILE="/run/flux_agent.pid"
MEM_LIMIT="${FLUX_AGENT_MEMLIMIT:-512MiB}"

agent_prepare_dependencies() {
  local mode="$1"
  local packages=()
  if [[ -f /etc/alpine-release ]] && command -v apk >/dev/null; then
    if [[ $mode != uninstall ]]; then
      command -v curl >/dev/null || packages+=(curl)
      command -v gzip >/dev/null || packages+=(gzip)
      [[ -s /etc/ssl/cert.pem || -s /etc/ssl/certs/ca-certificates.crt ]] || packages+=(ca-certificates)
      command -v flock >/dev/null || packages+=(flock)
    fi
    if [[ $mode != uninstall ]] && {
      ! command -v rc-service >/dev/null || ! command -v rc-update >/dev/null ||
      ! command -v supervise-daemon >/dev/null
    }; then
      packages+=(openrc)
    fi
    if (( ${#packages[@]} )); then
      [[ $EUID == 0 && $mode != uninstall ]] || {
        echo "❌ 缺少依赖：${packages[*]}，请使用 root 安装后重试。" >&2
        return 1
      }
      echo "⬇️ 正在安装 Alpine 依赖：${packages[*]}"
      apk add --no-cache "${packages[@]}" || return 1
      hash -r
    fi
  elif [[ $mode != uninstall ]]; then
    # Debian/Ubuntu 精简系统可能缺少下载、证书或安装互斥所需的依赖。
    command -v curl >/dev/null || packages+=(curl)
    command -v gzip >/dev/null || packages+=(gzip)
    if [[ ! -s /etc/ssl/certs/ca-certificates.crt && ! -s /etc/ssl/cert.pem ]]; then
      packages+=(ca-certificates)
    fi
    command -v flock >/dev/null || packages+=(util-linux)
    if (( ${#packages[@]} )); then
      [[ $EUID == 0 ]] || {
        echo "❌ 缺少依赖：${packages[*]}，请使用 root 安装后重试。" >&2
        return 1
      }
      command -v apt-get >/dev/null 2>&1 || {
        echo "❌ 缺少依赖：${packages[*]}，请先手动安装。" >&2
        return 1
      }
      echo "⬇️ 正在安装节点依赖：${packages[*]}"
      apt-get -o DPkg::Lock::Timeout=60 update &&
        DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l apt-get -o DPkg::Lock::Timeout=60 \
          install -y --no-install-recommends "${packages[@]}" || return 1
      hash -r
    fi
  fi
  if [[ $mode != uninstall ]] && ! command -v curl >/dev/null; then
    echo '❌ 节点安装需要 curl。' >&2
    return 1
  fi
  if [[ $mode != uninstall ]] && ! command -v flock >/dev/null; then
    echo '❌ 节点安装需要 flock（util-linux / Alpine flock）。' >&2
    return 1
  fi
  agent_init_backend
}

agent_init_backend() {
  if [[ -z ${AGENT_INIT:-} ]]; then
    if [[ -f /etc/alpine-release ]] && command -v rc-service >/dev/null && command -v rc-update >/dev/null; then
      AGENT_INIT=openrc
    elif command -v systemctl >/dev/null; then
      AGENT_INIT=systemd
    elif command -v rc-service >/dev/null && command -v rc-update >/dev/null; then
      AGENT_INIT=openrc
    fi
  fi
  case ${AGENT_INIT:-} in
    systemd) command -v systemctl >/dev/null ;;
    openrc)
      if [[ $SERVICE_DIR == /etc/systemd/system ]]; then SERVICE_DIR=/etc/init.d; fi
      command -v rc-service >/dev/null && command -v rc-update >/dev/null &&
        command -v supervise-daemon >/dev/null
      ;;
    *) echo '❌ 当前系统需要 systemd 或 OpenRC 来管理节点服务。' >&2; return 1 ;;
  esac
}

agent_openrc_supervisor_running() {
  local pid exe
  [[ -r $OPENRC_PIDFILE ]] && read -r pid < "$OPENRC_PIDFILE" || return 1
  [[ $pid =~ ^[1-9][0-9]*$ ]] && kill -0 "$pid" 2>/dev/null || return 1
  exe=$(readlink "/proc/$pid/exe") || return 1
  [[ $exe == "$INSTALL_DIR/flux_agent" || ${exe##*/} == supervise-daemon ]]
}

agent_service_active() {
  if [[ $AGENT_INIT == openrc ]]; then
    rc-service flux_agent status >/dev/null 2>&1 && agent_openrc_supervisor_running
  else
    systemctl is-active --quiet flux_agent
  fi
}

agent_service_enabled() {
  if [[ $AGENT_INIT == openrc ]]; then
    rc-update show default 2>/dev/null | awk '$1 == "flux_agent" {found=1} END {exit !found}'
  else
    systemctl is-enabled --quiet flux_agent
  fi
}

agent_start_service() {
  # OpenRC 在当前进程树中启动监督进程，不能让节点继承安装互斥锁。
  if [[ $AGENT_INIT == openrc ]]; then rc-service flux_agent start 9>&-
  else systemctl start flux_agent 9>&-
  fi
}

agent_openrc_processes_stopped() {
  local process exe
  for process in /proc/[0-9]*; do
    [[ -d $process ]] || continue
    exe=$(readlink "$process/exe" 2>/dev/null) || continue
    if [[ $exe == "$INSTALL_DIR/flux_agent" ]]; then
      echo "❌ 旧节点进程仍在运行，操作已停止。请先检查 OpenRC 服务状态。" >&2
      return 1
    fi
  done
  return 0
}

agent_stop_service() {
  if [[ $AGENT_INIT == openrc ]]; then
    if agent_openrc_supervisor_running; then
      rc-service flux_agent stop || return 1
      [[ ! -e $OPENRC_PIDFILE ]] || {
        echo "❌ OpenRC 未清理节点监督进程。" >&2
        return 1
      }
    elif [[ -e $OPENRC_PIDFILE ]]; then
      rm -f -- "$OPENRC_PIDFILE"
    elif rc-service flux_agent status >/dev/null 2>&1; then
      echo "❌ OpenRC 显示服务运行中，但找不到可安全校验的节点进程。" >&2
      return 1
    fi
    agent_openrc_processes_stopped
  else
    systemctl stop flux_agent
  fi
}

agent_enable_service() {
  if [[ $AGENT_INIT == openrc ]]; then rc-update add flux_agent default; else systemctl enable flux_agent; fi
}

agent_disable_service() {
  if [[ $AGENT_INIT == openrc ]]; then rc-update del flux_agent default; else systemctl disable flux_agent; fi
}

agent_reload_service_manager() {
  if [[ $AGENT_INIT == systemd ]]; then systemctl daemon-reload; fi
}

agent_service_pid() {
  if [[ $AGENT_INIT == systemd ]]; then
    systemctl show -p MainPID --value flux_agent
    return
  fi
  local supervisor child children='' exe
  agent_openrc_supervisor_running || return 1
  [[ -r $OPENRC_PIDFILE ]] && read -r supervisor < "$OPENRC_PIDFILE" || return 1
  exe=$(readlink "/proc/$supervisor/exe") || return 1
  if [[ $exe == "$INSTALL_DIR/flux_agent" ]]; then
    printf '%s\n' "$supervisor"
    return
  fi
  # supervise-daemon 的 pidfile 记录监督进程，健康检查须核对它的实际节点子进程。
  [[ ${exe##*/} == supervise-daemon ]] || return 1
  read -r children < "/proc/$supervisor/task/$supervisor/children" || [[ -n $children ]] || return 1
  for child in $children; do
    if [[ $(readlink "/proc/$child/exe" 2>/dev/null) == "$INSTALL_DIR/flux_agent" ]]; then
      printf '%s\n' "$child"
      return
    fi
  done
  return 1
}

get_architecture() {
  case $(uname -m) in
    x86_64) echo amd64 ;;
    aarch64|arm64) echo arm64 ;;
    *) echo "❌ 当前系统架构没有受支持的节点二进制。" >&2; return 1 ;;
  esac
}

sha256_of() {
  if command -v sha256sum >/dev/null; then
    sha256sum < "$1" | cut -d ' ' -f 1
  else
    shasum -a 256 < "$1" | cut -d ' ' -f 1
  fi
}

download_agent() {
  local dest="$1" arch expected base source actual url host payload="$1.download"
  arch=$(get_architecture) || return 1
  case "$arch" in
    amd64) expected=14bb1420d30dce5afeecb55c212094343c71eedfa51310ce84c416b44aa58e7c ;;
    arm64) expected=f3d1fe07a6e42fa0ea76d48fdecb2cbcc62fae791c1a6ddb7a501a212cfda2a1 ;;
  esac
  expected=${FLUX_AGENT_SHA256:-$expected}
  [[ $expected =~ ^[0-9a-f]{64}$ ]] || {
    echo "❌ FLUX_AGENT_SHA256 必须是独立核验的 64 位小写十六进制摘要。" >&2; return 1;
  }
  base="${FLUX_AGENT_RELEASE_BASE:-https://github.com/${AGENT_REPO}/releases/download}"
  source="${base%/}/${AGENT_RELEASE_TAG}/gost-$arch"
  local -a sources=("$source")
  if [[ $source == https://github.com/* ]]; then
    local -a cdn_sources=(
      "https://cdn.jsdelivr.net/gh/${AGENT_REPO}@agent-${AGENT_RELEASE_TAG}/gost-$arch.gz"
      "https://fastly.jsdelivr.net/gh/${AGENT_REPO}@agent-${AGENT_RELEASE_TAG}/gost-$arch.gz"
    )
    sources+=("${cdn_sources[@]}")
    sources+=("https://ghproxy.net/$source" "https://ghfast.top/$source")
    if [[ ${FLUX_AGENT_DOWNLOAD:-} == mirror ]]; then
      sources=("${cdn_sources[@]}" "https://ghproxy.net/$source" "https://ghfast.top/$source" "$source")
    fi
  fi
  for url in "${sources[@]}"; do
    host="${url#https://}"
    host="${host%%/*}"
    rm -f -- "$dest" "$payload" || return 1
    echo "⬇️ 从 $host 下载节点二进制（$arch）…"
    if curl -q --proto '=https' --proto-redir '=https' -fL --progress-bar --connect-timeout 6 \
        --speed-limit 1024 --speed-time 20 --max-time 300 \
        -o "$payload" -- "$url" && [[ -s "$payload" ]]; then
      if [[ $url == *.gz ]]; then
        if ! gzip -dc -- "$payload" > "$dest"; then
          echo "⚠️ $host 返回的压缩包无效，尝试下一个可用下载源。" >&2
          continue
        fi
      else
        mv -- "$payload" "$dest" || return 1
      fi
      actual=$(sha256_of "$dest") || return 1
      if [[ $actual == "$expected" ]]; then
        rm -f -- "$payload" || return 1
        echo "✅ 节点二进制 SHA-256 校验通过。"
        return 0
      fi
      echo "⚠️ 节点二进制摘要不匹配，跳过该下载源。" >&2
    else
      echo "⚠️ $host 下载失败或超时，尝试下一个可用下载源。" >&2
    fi
  done
  rm -f -- "$dest" "$payload"
  echo "❌ 未取得通过摘要校验的节点二进制。" >&2
  return 1
}

# 显示菜单
show_menu() {
  echo "==============================================="
  echo "              管理脚本"
  echo "==============================================="
  echo "请选择操作："
  echo "1. 安装"
  echo "2. 更新"  
  echo "3. 卸载"
  echo "4. 退出"
  echo "==============================================="
}

# 检查并安装 tcpkill
check_and_install_tcpkill() {
  # 检查 tcpkill 是否已安装
  if command -v tcpkill &> /dev/null; then
    return 0
  fi
  
  # 限制可选依赖安装时间，避免软件源故障阻塞节点安装。
  if ! command -v timeout >/dev/null; then
    echo "⚠️ 未找到 timeout，跳过可选依赖 tcpkill 的自动安装。" >&2
    return 0
  fi
  local distro result=0
  local -a run=(timeout -k 5 45)
  if [[ $EUID -ne 0 ]]; then
    run+=(sudo)
  fi

  if [[ $(uname -s) == Darwin ]]; then
    if command -v brew &> /dev/null; then
      echo "正在安装可选依赖 tcpkill…"
      "${run[@]}" brew install dsniff &> /dev/null || result=$?
    fi
  else
    # 检测 Linux 发行版并安装对应的包
    if [ -f /etc/os-release ]; then
      . /etc/os-release
      distro=$ID
    elif [ -f /etc/redhat-release ]; then
      distro=rhel
    elif [ -f /etc/debian_version ]; then
      distro=debian
    else
      return 0
    fi

    echo "正在安装可选依赖 tcpkill…"
    case $distro in
      ubuntu|debian)
        { "${run[@]}" apt-get update && "${run[@]}" apt-get install -y dsniff; } &> /dev/null || result=$?
        ;;
      centos|rhel|fedora)
        if command -v dnf &> /dev/null; then
          "${run[@]}" dnf install -y dsniff &> /dev/null || result=$?
        elif command -v yum &> /dev/null; then
          "${run[@]}" yum install -y dsniff &> /dev/null || result=$?
        fi
        ;;
      alpine) "${run[@]}" apk add --no-cache dsniff &> /dev/null || result=$? ;;
      arch|manjaro) "${run[@]}" pacman -S --noconfirm dsniff &> /dev/null || result=$? ;;
      opensuse*|sles) "${run[@]}" zypper install -y dsniff &> /dev/null || result=$? ;;
      gentoo) "${run[@]}" emerge --ask=n net-analyzer/dsniff &> /dev/null || result=$? ;;
      void) "${run[@]}" xbps-install -Sy dsniff &> /dev/null || result=$? ;;
    esac
  fi

  if (( result != 0 )) || ! command -v tcpkill >/dev/null; then
    echo "⚠️ 可选依赖 tcpkill 未安装。节点服务可以继续运行。" >&2
  fi
  return 0
}


# 安装参数只写到权限 600 的 JSON 文件。终端交互不回显密钥。
get_config_params() {
  if [[ -z "$SERVER_ADDR" || -z "$SECRET" ]]; then
    echo "请输入配置参数："

    if [[ -z "$SERVER_ADDR" ]]; then
      read -r -p "服务器地址: " SERVER_ADDR || return 1
    fi

    if [[ -z "$SECRET" ]]; then
      read -rs -p "密钥: " SECRET || return 1
      echo
    fi

    if [[ -z "$SERVER_ADDR" || -z "$SECRET" ]]; then
      echo "❌ 参数不完整，操作取消。"
      exit 1
    fi
  fi

  SERVER_ADDR="${SERVER_ADDR%/}"

  local host='([[:alnum:]_.-]+|\[[[:xdigit:]:.]+\])'
  local port='[0-9]{1,5}'
  local direct="^$host:$port$"
  local url="^https?://$host(:$port)?$"
  if ! [[ "$SERVER_ADDR" =~ $direct || "$SERVER_ADDR" =~ $url ]]; then
    echo "❌ 请输入 IP:端口、[IPv6]:端口或 HTTPS 面板地址。"
    exit 1
  fi
  if [[ -z $SECRET || ${#SECRET} -gt 256 || $SECRET =~ [[:cntrl:]] ]]; then
    echo "❌ 节点密钥缺失、过长或包含控制字符。" >&2
    exit 1
  fi
}

json_string() {
  local escaped="$1"
  escaped=${escaped//\\/\\\\}
  escaped=${escaped//\"/\\\"}
  printf '"%s"' "$escaped"
}

# 保留已有配置项，同时让节点服务继承 Go 软内存限制配置。
agent_write_openrc_conf() {
  local source="$1" destination="$2"
  if [[ -f $source ]]; then
    awk -v value="$MEM_LIMIT" '
      BEGIN { updated = 0 }
      /^[[:space:]]*(export[[:space:]]+)?FLUX_AGENT_MEMLIMIT=/ {
        if (!updated) print "export FLUX_AGENT_MEMLIMIT=\"" value "\""
        updated = 1
        next
      }
      { print }
      END {
        if (!updated) print "export FLUX_AGENT_MEMLIMIT=\"" value "\""
      }
    ' "$source" > "$destination"
  else
    printf 'export FLUX_AGENT_MEMLIMIT="%s"\n' "$MEM_LIMIT" > "$destination"
  fi
}

# 观察 PID 持续存活，避免把服务管理器的短暂 active 当作启动成功。
wait_for_agent() {
  local attempt pid last_pid= stable=0
  for ((attempt=0; attempt<20; attempt++)); do
    if agent_service_active &&
       pid=$(agent_service_pid) && [[ $pid =~ ^[1-9][0-9]*$ ]]; then
      if [[ $pid == "$last_pid" ]]; then
        stable=$((stable + 1))
        [[ $stable == 2 ]] && return 0
      else
        last_pid=$pid
        stable=0
      fi
    else
      last_pid=
      stable=0
    fi
    sleep 1
  done
  echo "❌ 节点进程未通过启动检查，请查看本机 flux_agent 日志。" >&2
  return 1
}

# 备份和临时文件位于同一文件系统，单个文件以 rename 原子替换。
agent_restore_file() {
  local backup="$1" destination="$2"
  if [[ -e $backup || -L $backup ]]; then
    mv -f -- "$backup" "$destination"
  else
    rm -f -- "$destination"
  fi
}

# 子 shell 的 EXIT trap 同时覆盖命令失败和 INT/TERM。回滚失败保留现场。
agent_transaction() (
  umask 077
  local mode="$1" work='' unit_work='' changed=0 stopped=0 old_active=0 enabled_here=0
  local write_config=0 write_gost=0 write_unit=0 write_limit=0 rc=0 keep=0
  local svc='' conf_file="$OPENRC_CONF_DIR/flux_agent" dropdir="$SERVICE_DIR/flux_agent.service.d"
  local limit_file="$dropdir/99-flux-agent-memory.conf"
  if [[ $AGENT_INIT == openrc ]]; then svc="$SERVICE_DIR/flux_agent"
  else svc="$SERVICE_DIR/flux_agent.service"
  fi
  command -v flock >/dev/null || { echo "节点安装需要 flock（util-linux）。" >&2; exit 1; }
  if [[ $mode == update && ! -f $INSTALL_DIR/flux_agent ]]; then
    echo "❌ flux_agent 未安装，请先选择安装。" >&2
    exit 1
  fi
  mkdir -p -- "$INSTALL_DIR" || exit 1
  exec 9>"$INSTALL_DIR/.install.lock" || exit 1
  flock -n 9 || { echo "❌ 同一节点有另一个安装操作正在运行。" >&2; exit 1; }
  agent_finish() {
    rc=$?
    trap - EXIT
    trap '' INT TERM
    if [[ $rc != 0 && $changed == 1 ]]; then
      echo "⚠️ 节点操作失败，正在恢复旧版本。" >&2
      if agent_stop_service; then
        if (( enabled_here )); then agent_disable_service || keep=1; fi
        agent_restore_file "$work/old-agent" "$INSTALL_DIR/flux_agent" || keep=1
        if ((write_config)); then agent_restore_file "$work/old-config" "$INSTALL_DIR/config.json" || keep=1; fi
        if ((write_gost)); then rm -f -- "$INSTALL_DIR/gost.json" || keep=1; fi
        if ((write_unit)); then agent_restore_file "$unit_work/old-unit" "$svc" || keep=1; fi
        if ((write_limit)); then
          if [[ $AGENT_INIT == openrc ]]; then
            agent_restore_file "$unit_work/old-limit" "$conf_file" || keep=1
          else
            agent_restore_file "$unit_work/old-limit" "$limit_file" || keep=1
          fi
        fi
        agent_reload_service_manager || keep=1
      else
        keep=1
      fi
    fi
    if [[ $rc != 0 && $old_active == 1 ]] && (( changed || stopped )); then
      if ((keep == 0)); then
        { agent_start_service && wait_for_agent; } || keep=1
      fi
    fi
    if ((keep)); then
      echo "❌ 节点自动回滚未完成，备份位于 $work 和 $unit_work。请先恢复旧服务。" >&2
    else
      if [[ -n $work ]]; then rm -rf -- "$work"; fi
      if [[ -n $unit_work ]]; then rm -rf -- "$unit_work"; fi
    fi
    exit "$rc"
  }
  trap agent_finish EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  work=$(mktemp -d "$INSTALL_DIR/.upgrade.XXXXXX") || exit 1
  unit_work=$(mktemp -d "$SERVICE_DIR/.flux-agent.XXXXXX") || exit 1
  if [[ ! $MEM_LIMIT =~ ^(off|[0-9]+(B|KiB|MiB|GiB|TiB)?)$ ]]; then
    echo "❌ GOMEMLIMIT 格式无效。" >&2; exit 1
  fi
  download_agent "$work/agent" || exit 1
  chmod 0755 "$work/agent" || exit 1
  if [[ -e $INSTALL_DIR/flux_agent || -L $INSTALL_DIR/flux_agent ]]; then
    cp -pP -- "$INSTALL_DIR/flux_agent" "$work/old-agent" || exit 1
  fi
  if [[ $mode == install ]]; then
    write_config=1
    if [[ -e $INSTALL_DIR/config.json || -L $INSTALL_DIR/config.json ]]; then
      cp -pP -- "$INSTALL_DIR/config.json" "$work/old-config" || exit 1
    fi
    printf '{\n  "addr": %s,\n  "secret": %s\n}\n' \
      "$(json_string "$SERVER_ADDR")" "$(json_string "$SECRET")" > "$work/config.json" || exit 1
    if [[ ! -e $INSTALL_DIR/gost.json && ! -L $INSTALL_DIR/gost.json ]]; then
      write_gost=1
      printf '{}\n' > "$work/gost.json" || exit 1
    fi
  fi
  if [[ ! -f $svc ]]; then
    if [[ $mode == update || -L $svc ]]; then
      echo "❌ 既有节点缺少预期的服务单元。" >&2; exit 1
    fi
    write_unit=1
    if [[ $AGENT_INIT == openrc ]]; then
      cat > "$unit_work/unit" <<EOF || exit 1
#!/sbin/openrc-run

name="Flux Agent Proxy Service"
description="Flux Agent proxy node"
command="$INSTALL_DIR/flux_agent"
directory="$INSTALL_DIR"
pidfile="$OPENRC_PIDFILE"
supervisor=supervise-daemon
respawn_delay=5
respawn_max=5
respawn_period=60
export FLUX_AGENT_MEMLIMIT
output_log=/var/log/flux_agent.log
error_log=/var/log/flux_agent.log
EOF
    else
      cat > "$unit_work/unit" <<EOF || exit 1
[Unit]
Description=Flux_agent Proxy Service
After=network.target

[Service]
WorkingDirectory=$INSTALL_DIR
ExecStart=$INSTALL_DIR/flux_agent
Environment="GOMEMLIMIT=$MEM_LIMIT"
Restart=on-failure

[Install]
WantedBy=multi-user.target
EOF
    fi
    if [[ $AGENT_INIT == openrc ]]; then chmod 0755 "$unit_work/unit" || exit 1
    else chmod 0644 "$unit_work/unit" || exit 1
    fi
  fi

  if [[ $AGENT_INIT == openrc ]]; then
    if [[ ! -f $conf_file ]] || [[ -n ${FLUX_AGENT_MEMLIMIT:-} ]] ||
       ! grep -q 'FLUX_AGENT_MEMLIMIT=' "$conf_file"; then
      write_limit=1
      if [[ -e $conf_file || -L $conf_file ]]; then
        cp -pP -- "$conf_file" "$unit_work/old-limit" || exit 1
      fi
      agent_write_openrc_conf "$conf_file" "$unit_work/limit" || exit 1
      if [[ -f $conf_file && ! -L $conf_file ]]; then
        chmod "$(stat -c '%a' "$conf_file")" "$unit_work/limit" || exit 1
      else
        chmod 0644 "$unit_work/limit" || exit 1
      fi
    fi
  elif (( ! write_unit )) && { [[ -n ${FLUX_AGENT_MEMLIMIT:-} ]] ||
       { ! grep -q 'GOMEMLIMIT=' "$svc" && ! grep -rqs 'GOMEMLIMIT=' "$dropdir"; }; }; then
    write_limit=1
    if [[ -e $limit_file || -L $limit_file ]]; then
      cp -pP -- "$limit_file" "$unit_work/old-limit" || exit 1
    fi
    printf '[Service]\nEnvironment="GOMEMLIMIT=%s"\n' "$MEM_LIMIT" > "$unit_work/limit" || exit 1
    chmod 0644 "$unit_work/limit" || exit 1
  fi

  if agent_service_active; then old_active=1; fi
  if [[ -f $svc ]] || ((old_active)); then
    stopped=1
    agent_stop_service || exit 1
  fi
  changed=1
  mv -f -- "$work/agent" "$INSTALL_DIR/flux_agent" || exit 1
  if ((write_config)); then mv -f -- "$work/config.json" "$INSTALL_DIR/config.json" || exit 1; fi
  if ((write_gost)); then mv -f -- "$work/gost.json" "$INSTALL_DIR/gost.json" || exit 1; fi
  if ((write_unit)); then mv -f -- "$unit_work/unit" "$svc" || exit 1; fi
  if ((write_limit)) && [[ $AGENT_INIT == openrc ]]; then
    mv -f -- "$unit_work/limit" "$conf_file" || exit 1
  elif ((write_limit)); then
    mkdir -p -- "$dropdir" && mv -f -- "$unit_work/limit" "$limit_file" || exit 1
  fi
  agent_reload_service_manager || exit 1
  if [[ $mode == install ]] && ! agent_service_enabled; then
    enabled_here=1
    agent_enable_service || exit 1
  fi
  agent_start_service && wait_for_agent || exit 1
)

agent_panel_request() {
  local panel_url="$1" path="$2"
  shift 2
  local curl_args=()
  [[ $panel_url == *://* ]] || panel_url="http://$panel_url"
  case "$panel_url" in
    http://127.0.0.1:*|http://localhost:*|http://\[::1\]:*) curl_args+=(--noproxy '*') ;;
  esac
  curl -q -fsS -m 6 "${curl_args[@]}" "$@" -- "$panel_url$path" 2>/dev/null
}

agent_panel_reachable() {
  [[ $(agent_panel_request "$1" /flow/test) == test ]]
}

agent_panel_accepts_secret() {
  # 空批次只验证节点密钥。通过标准输入传递请求头，避免密钥出现在进程参数中。
  [[ $(printf 'X-Node-Secret: %s\n' "$SECRET" |
    agent_panel_request "$1" /flow/upload -H @- -H 'Content-Type: application/json' \
      --data-binary '[]') == ok ]]
}

agent_use_local_panel() {
  local ports port address
  local template='{{if eq (index .Config.Labels "com.docker.compose.service") "backend"}}{{range (index .NetworkSettings.Ports "6365/tcp")}}{{if or (eq .HostIp "127.0.0.1") (eq .HostIp "0.0.0.0")}}{{println .HostPort}}{{end}}{{end}}{{end}}'
  command -v docker >/dev/null || return 1
  ports=$(env -u DOCKER_CONTEXT docker --host unix:///var/run/docker.sock container inspect \
    --format "$template" springboot-backend 2>/dev/null) || return 1
  IFS= read -r port <<< "$ports"
  [[ $port =~ ^[0-9]{1,5}$ ]] || return 1
  address="127.0.0.1:$port"
  agent_panel_reachable "$address" || return 1
  agent_panel_accepts_secret "$address" || return 1
  SERVER_ADDR=$address
  echo "✅ 检测到同机面板，节点将连接 $SERVER_ADDR。"
}

install_flux_agent() {
  agent_prepare_dependencies install || return 1
  get_config_params || return 1
  echo "正在检查面板连通性和节点认证：$SERVER_ADDR"
  if agent_panel_reachable "$SERVER_ADDR"; then
    if ! agent_panel_accepts_secret "$SERVER_ADDR"; then
      echo "❌ 面板可达，但节点认证失败。请核对节点密钥，并确认面板版本支持此节点。" >&2
      return 1
    fi
  elif ! agent_use_local_panel; then
    echo "❌ 面板不可达：$SERVER_ADDR。外部节点请填写浏览器可访问的面板地址（默认端口 6366）。" >&2
    return 1
  fi
  agent_transaction install || return 1
  echo "✅ 节点服务已启动，面板已接受节点密钥。请在节点监控确认在线状态。配置目录: $INSTALL_DIR"
  check_and_install_tcpkill
}

update_flux_agent() {
  agent_prepare_dependencies update || return 1
  agent_transaction update || return 1
  echo "✅ 节点更新完成，服务已通过启动检查。"
}

# 卸载功能
uninstall_flux_agent() {
  agent_prepare_dependencies uninstall || return 1
  echo "🗑️ 开始卸载 flux_agent..."
  
  read -p "确认卸载 flux_agent 吗？此操作将删除所有相关文件 (y/N): " confirm
  if [[ "$confirm" != "y" && "$confirm" != "Y" ]]; then
    echo "❌ 取消卸载"
    return 0
  fi

  local svc
  if [[ $AGENT_INIT == openrc ]]; then
    svc="$SERVICE_DIR/flux_agent"
  else
    svc="$SERVICE_DIR/flux_agent.service"
  fi
  if [[ -f $svc ]] || agent_service_active || agent_service_enabled; then
    echo "🛑 停止并禁用服务..."
    agent_stop_service || { echo "❌ 无法停止 flux_agent 服务。" >&2; return 1; }
    if agent_service_enabled; then
      agent_disable_service || { echo "❌ 无法禁用 flux_agent 服务。" >&2; return 1; }
    fi
  fi

  if [[ -f $svc || -L $svc ]]; then
    rm -f -- "$svc" || return 1
    echo "🧹 删除服务文件"
  fi
  if [[ $AGENT_INIT == openrc ]]; then
    rm -f -- "$OPENRC_CONF_DIR/flux_agent" || return 1
    agent_reload_service_manager || return 1
  fi

  # 删除安装目录
  if [[ -d "$INSTALL_DIR" ]]; then
    rm -rf "$INSTALL_DIR"
    echo "🧹 删除安装目录: $INSTALL_DIR"
  fi

  agent_reload_service_manager || return 1

  echo "✅ 卸载完成"
}

main() {
  local opt choice
  while getopts "a:s:" opt; do
    case $opt in
      a) SERVER_ADDR="$OPTARG" ;;
      s) SECRET="$OPTARG" ;;
      *) return 1 ;;
    esac
  done
  if [[ -n ${SERVER_ADDR:-} && -n ${SECRET:-} ]]; then
    install_flux_agent
    return
  fi
  while true; do
    show_menu
    read -r -p "请输入选项 (1-4): " choice || return 1
    case $choice in
      1) install_flux_agent; return $? ;;
      2) update_flux_agent; return $? ;;
      3) uninstall_flux_agent; return $? ;;
      4) return 0 ;;
      *) echo "❌ 无效选项，请输入 1-4" ;;
    esac
  done
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
  main "$@"
fi
