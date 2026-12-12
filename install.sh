#!/bin/bash

# 发布任务会用构建产物核对脚本内固定的 SHA-256；镜像站只负责传输。
AGENT_REPO="liang0222/flux-panel"
AGENT_RELEASE_TAG="2.0.7-beta-r10"
INSTALL_DIR="/etc/flux_agent"
SERVICE_DIR="/etc/systemd/system"
MEM_LIMIT="${FLUX_AGENT_MEMLIMIT:-512MiB}"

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
  local dest="$1" arch expected base source actual url host
  arch=$(get_architecture) || return 1
  case "$arch" in
    amd64) expected=84eaf0fe578874f375d9a65feba30becf72c5a4a1e81d0c3a1b9404d97b8061a ;;
    arm64) expected=bdb3951ad2a950410dca5e61efe3ed38c51ea20c3da80f8194e52f18a3cf954f ;;
  esac
  expected=${FLUX_AGENT_SHA256:-$expected}
  [[ $expected =~ ^[0-9a-f]{64}$ ]] || {
    echo "❌ FLUX_AGENT_SHA256 必须是独立核验的 64 位小写十六进制摘要。" >&2; return 1;
  }
  base="${FLUX_AGENT_RELEASE_BASE:-https://github.com/${AGENT_REPO}/releases/download}"
  source="${base%/}/${AGENT_RELEASE_TAG}/gost-$arch"
  local -a sources=("$source")
  if [[ $source == https://github.com/* ]]; then
    sources+=("https://ghproxy.net/$source" "https://ghfast.top/$source")
    if [[ ${FLUX_AGENT_DOWNLOAD:-} == mirror ]]; then
      sources=("${sources[1]}" "${sources[2]}" "$source")
    fi
  fi
  for url in "${sources[@]}"; do
    host="${url#https://}"
    host="${host%%/*}"
    rm -f -- "$dest" || return 1
    echo "⬇️ 从 $host 下载节点二进制（$arch）…"
    if curl -q --proto '=https' --proto-redir '=https' -fsSL --connect-timeout 6 \
        --speed-limit 16384 --speed-time 15 --max-time 300 \
        -o "$dest" -- "$url" 2>/dev/null && [[ -s "$dest" ]]; then
      actual=$(sha256_of "$dest") || return 1
      if [[ $actual == "$expected" ]]; then
        echo "✅ 节点二进制 SHA-256 校验通过。"
        return 0
      fi
      echo "⚠️ 节点二进制摘要不匹配，跳过该下载源。" >&2
    else
      echo "⚠️ $host 下载失败或超时，尝试下一个可用下载源。" >&2
    fi
  done
  rm -f -- "$dest"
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
  local -a run=(timeout -k 5s 45s)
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

# 观察 PID 持续存活，避免把 systemd 的短暂 active 当作启动成功。
wait_for_agent() {
  local attempt pid last_pid= stable=0
  for ((attempt=0; attempt<20; attempt++)); do
    if systemctl is-active --quiet flux_agent &&
       pid=$(systemctl show -p MainPID --value flux_agent) && [[ $pid =~ ^[1-9][0-9]*$ ]]; then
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
  local svc="$SERVICE_DIR/flux_agent.service" dropdir="$SERVICE_DIR/flux_agent.service.d"
  local limit_file="$dropdir/99-flux-agent-memory.conf"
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
      if systemctl stop flux_agent; then
        if (( enabled_here )); then systemctl disable flux_agent || keep=1; fi
        agent_restore_file "$work/old-agent" "$INSTALL_DIR/flux_agent" || keep=1
        if ((write_config)); then agent_restore_file "$work/old-config" "$INSTALL_DIR/config.json" || keep=1; fi
        if ((write_gost)); then rm -f -- "$INSTALL_DIR/gost.json" || keep=1; fi
        if ((write_unit)); then agent_restore_file "$unit_work/old-unit" "$svc" || keep=1; fi
        if ((write_limit)); then agent_restore_file "$unit_work/old-limit" "$limit_file" || keep=1; fi
        systemctl daemon-reload || keep=1
      else
        keep=1
      fi
    fi
    if [[ $rc != 0 && $old_active == 1 ]] && (( changed || stopped )); then
      if ((keep == 0)); then
        { systemctl start flux_agent && wait_for_agent; } || keep=1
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
      echo "❌ 既有节点缺少预期的 systemd 单元。" >&2; exit 1
    fi
    write_unit=1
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
    chmod 0644 "$unit_work/unit" || exit 1
  elif [[ -n ${FLUX_AGENT_MEMLIMIT:-} ]] ||
       { ! grep -q 'GOMEMLIMIT=' "$svc" && ! grep -rqs 'GOMEMLIMIT=' "$dropdir"; }; then
    write_limit=1
    if [[ -e $limit_file || -L $limit_file ]]; then
      cp -pP -- "$limit_file" "$unit_work/old-limit" || exit 1
    fi
    printf '[Service]\nEnvironment="GOMEMLIMIT=%s"\n' "$MEM_LIMIT" > "$unit_work/limit" || exit 1
    chmod 0644 "$unit_work/limit" || exit 1
  fi

  if systemctl is-active --quiet flux_agent; then old_active=1; fi
  if [[ -f $svc ]] || ((old_active)); then
    stopped=1
    systemctl stop flux_agent || exit 1
  fi
  changed=1
  mv -f -- "$work/agent" "$INSTALL_DIR/flux_agent" || exit 1
  if ((write_config)); then mv -f -- "$work/config.json" "$INSTALL_DIR/config.json" || exit 1; fi
  if ((write_gost)); then mv -f -- "$work/gost.json" "$INSTALL_DIR/gost.json" || exit 1; fi
  if ((write_unit)); then mv -f -- "$unit_work/unit" "$svc" || exit 1; fi
  if ((write_limit)); then
    mkdir -p -- "$dropdir" && mv -f -- "$unit_work/limit" "$limit_file" || exit 1
  fi
  systemctl daemon-reload || exit 1
  if [[ $mode == install ]] && ! systemctl is-enabled --quiet flux_agent; then
    enabled_here=1
    systemctl enable flux_agent || exit 1
  fi
  systemctl start flux_agent && wait_for_agent || exit 1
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
  agent_transaction update || return 1
  echo "✅ 节点更新完成，服务已通过启动检查。"
}

# 卸载功能
uninstall_flux_agent() {
  echo "🗑️ 开始卸载 flux_agent..."
  
  read -p "确认卸载 flux_agent 吗？此操作将删除所有相关文件 (y/N): " confirm
  if [[ "$confirm" != "y" && "$confirm" != "Y" ]]; then
    echo "❌ 取消卸载"
    return 0
  fi

  # 停止并禁用服务
  if systemctl list-units --full -all | grep -Fq "flux_agent.service"; then
    echo "🛑 停止并禁用服务..."
    systemctl stop flux_agent 2>/dev/null
    systemctl disable flux_agent 2>/dev/null
  fi

  # 删除服务文件
  if [[ -f "${SERVICE_DIR}/flux_agent.service" ]]; then
    rm -f "${SERVICE_DIR}/flux_agent.service"
    echo "🧹 删除服务文件"
  fi

  # 删除安装目录
  if [[ -d "$INSTALL_DIR" ]]; then
    rm -rf "$INSTALL_DIR"
    echo "🧹 删除安装目录: $INSTALL_DIR"
  fi

  # 重载 systemd
  systemctl daemon-reload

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
