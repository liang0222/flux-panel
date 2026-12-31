#!/bin/sh
# Alpine 默认使用 ash；在解释 Bash 语法前补齐 Bash 并重新执行。
if [ -z "${BASH_VERSION:-}" ]; then
  if ! command -v bash >/dev/null 2>&1; then
    if [ "$(id -u)" = 0 ] && command -v apk >/dev/null 2>&1; then
      apk add --no-cache bash curl ca-certificates || exit 1
    elif [ "$(id -u)" = 0 ] && command -v apt-get >/dev/null 2>&1; then
      apt-get -o DPkg::Lock::Timeout=60 update &&
        DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l apt-get -o DPkg::Lock::Timeout=60 \
          install -y --no-install-recommends bash curl ca-certificates || exit 1
    else
      echo '请以 root 运行，或先安装 Bash。支持 Alpine apk 和 Debian/Ubuntu apt-get。' >&2
      exit 1
    fi
  fi
  exec bash "$0" "$@"
fi

# 在面板自己的 Compose 目录运行，使用 Compose v2/v5、Python 3 和 OpenSSL。
# 优先使用邻接模板；内置同版本模板允许单文件分发。所有来源均校验固定摘要。
COMPOSE_REPO=liang0222/flux-panel
COMPOSE_REF=${FLUX_COMPOSE_REF:-refs/tags/2.0.7-beta-r25}
PANEL_HEALTH_TIMEOUT=${FLUX_PANEL_HEALTH_TIMEOUT:-270}
PANEL_IMAGE_SOURCE=${FLUX_PANEL_IMAGE_SOURCE:-auto}
PANEL_ARCHIVE_VERSION=2.0.7-beta-r25

panel_error() { echo "❌ $*" >&2; return 1; }

panel_apt_supported() (
  local ID=''
  [[ -r /etc/os-release ]] && . /etc/os-release
  ((EUID == 0)) && [[ $ID == debian || $ID == ubuntu ]] && command -v apt-get >/dev/null
)

panel_apk_supported() (
  local ID=''
  [[ -r /etc/os-release ]] && . /etc/os-release
  ((EUID == 0)) && [[ $ID == alpine ]] && command -v apk >/dev/null
)

panel_install_packages() {
  local mode="$1" alpine=0 local_docker=1 docker_openrc=0
  panel_apk_supported && alpine=1
  [[ -z ${DOCKER_HOST:-}${DOCKER_CONTEXT:-} ]] || local_docker=0
  if ((alpine && local_docker)) && command -v docker >/dev/null; then
    [[ $(docker context show 2>/dev/null) == default ]] || local_docker=0
  fi
  local packages=()
  command -v python3 >/dev/null || packages+=(python3)
  if [[ $mode == install ]]; then
    command -v openssl >/dev/null || packages+=(openssl)
  fi
  command -v curl >/dev/null || packages+=(curl)
  if [[ ! -s /etc/ssl/certs/ca-certificates.crt && ! -s /etc/ssl/cert.pem ]]; then
    packages+=(ca-certificates)
  fi
  if ! command -v docker >/dev/null; then
    if ((alpine)); then
      if ((local_docker)); then
        packages+=(docker docker-openrc)
        docker_openrc=1
      else
        packages+=(docker-cli)
      fi
    else
      [[ -z ${DOCKER_HOST:-}${DOCKER_CONTEXT:-} ]] ||
        { panel_error '已指定 Docker 连接目标，请先安装对应的 Docker CLI。'; return 1; }
      packages+=(docker.io)
    fi
  fi
  if ((alpine && local_docker && docker_openrc == 0)) && [[ $mode != uninstall && ! -x /etc/init.d/docker ]]; then
    packages+=(docker-openrc)
  fi
  if ((alpine && local_docker)) && [[ $mode != uninstall ]] && {
    ! command -v rc-service >/dev/null || ! command -v rc-update >/dev/null
  }; then
    packages+=(openrc)
  fi
  if ((alpine)) && { ! command -v docker >/dev/null || ! panel_compose_supported docker compose; }; then
    packages+=(docker-cli-compose)
  fi
  if (("${#packages[@]}")); then
    if [[ $mode == uninstall ]] || { ((alpine == 0)) && ! panel_apt_supported; }; then
      panel_error "缺少依赖：${packages[*]}。Debian / Ubuntu / Alpine 请用 root 运行安装；其他环境请先安装这些依赖。"
      return 1
    fi
    echo "⬇️ 正在安装依赖：${packages[*]}"
    if ((alpine)); then
      apk add --no-cache "${packages[@]}" </dev/null ||
        { panel_error '依赖安装失败，请检查 Alpine 的 main 和 community 软件源及上方错误后重试。'; return 1; }
    else
      apt-get -o DPkg::Lock::Timeout=60 update &&
        DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l apt-get -o DPkg::Lock::Timeout=60 \
        install -y --no-upgrade --no-install-recommends "${packages[@]}" </dev/null ||
        { panel_error '依赖安装失败，请检查 APT 软件源及上方错误后重试。'; return 1; }
    fi
    hash -r
  fi
  if ((alpine && local_docker)) && [[ $mode != uninstall ]]; then
    command -v rc-service >/dev/null && command -v rc-update >/dev/null ||
      { panel_error 'Alpine 主机需要运行 OpenRC，容器环境请连接已有 Docker 服务。'; return 1; }
    rc-update add docker default ||
      { panel_error 'Docker 开机启动配置失败。'; return 1; }
    if ! docker info >/dev/null 2>&1; then
      rc-service docker start || { panel_error 'Docker 服务启动失败。'; return 1; }
      local attempt
      for ((attempt = 0; attempt < 15; attempt++)); do
        docker info >/dev/null 2>&1 && break
        sleep 1
      done
    fi
    [[ -S /var/run/docker.sock ]] && docker info >/dev/null 2>&1 ||
      { panel_error 'Alpine Docker 服务未就绪，或缺少 /var/run/docker.sock。'; return 1; }
  elif ((local_docker)) && [[ $mode != uninstall ]] && ! docker info >/dev/null 2>&1 && command -v systemctl >/dev/null; then
    # Docker CLI 可能已预装但守护进程尚未启动。安装和更新都应自动拉起本机服务。
    systemctl start docker || { panel_error 'Docker 服务启动失败。'; return 1; }
    local attempt
    for ((attempt = 0; attempt < 15; attempt++)); do
      docker info >/dev/null 2>&1 && break
      sleep 1
    done
    docker info >/dev/null 2>&1 || { panel_error 'Docker 服务启动后仍未就绪。'; return 1; }
  fi
}

panel_compose_supported() {
  local config_help up_help
  config_help=$("$@" config --help 2>/dev/null) && up_help=$("$@" up --help 2>/dev/null) &&
    [[ $config_help == *--format* && $up_help == *--wait-timeout* ]]
}

panel_prepare_dependencies() {
  local mode="$1" work="$2" arch expected file url source
  panel_install_packages "$mode" || return 1
  command -v python3 >/dev/null && ( [[ $mode != install ]] || command -v openssl >/dev/null ) ||
    { panel_error '无法运行所需的 Python 3 或 OpenSSL。'; return 1; }
  docker info >/dev/null 2>&1 ||
    { panel_error '无法连接 Docker 服务，请检查守护进程、Docker context 和当前用户权限。'; return 1; }
  PANEL_COMPOSE=(docker compose)
  panel_compose_supported "${PANEL_COMPOSE[@]}" && return 0
  [[ $(uname -s) == Linux ]] || { panel_error '请安装支持 JSON 配置及等待健康检查的 Docker Compose。'; return 1; }
  case $(uname -m) in
    x86_64) arch=x86_64; expected=cf2713394ca63900da5d00e0be12045634cea93a504e1ab2f2ae24eed7f2d359 ;;
    aarch64|arm64) arch=aarch64; expected=e169103deb35aa6633a78eca0a2a0658275d573dd689a33c839c71badfa00cce ;;
    *) panel_error '此架构需要预装支持 JSON 配置及等待健康检查的 Docker Compose。'; return 1 ;;
  esac
  file="$work/docker-compose"
  url="https://github.com/docker/compose/releases/download/v5.8.1/docker-compose-linux-$arch"
  echo '⬇️ 正在下载并校验本次面板操作所需的 Docker Compose。'
  local -a sources=("$url" "https://ghproxy.net/$url" "https://ghfast.top/$url")
  for source in "${sources[@]}"; do
    rm -f -- "$file" || return 1
    if curl -fsSL --proto '=https' --proto-redir '=https' --retry 1 --connect-timeout 10 --max-time 180 \
      -o "$file" "$source" && [[ $(panel_sha256 "$file") == "$expected" ]]; then
      chmod 700 "$file"
      PANEL_COMPOSE=("$file")
      panel_compose_supported "${PANEL_COMPOSE[@]}" && return 0
    fi
  done
  rm -f -- "$file"
  panel_error 'Compose 下载或 SHA-256 校验失败。'
  return 1
}

panel_init() {
  PANEL_DIR=$(cd -- "${1:-.}" && pwd -P) || return 1
  PANEL_FILE="$PANEL_DIR/docker-compose.yml"
  PANEL_ENV="$PANEL_DIR/.env"
  if [[ -L $PANEL_FILE || -L $PANEL_ENV ]]; then
    panel_error '请在 Compose 和 .env 普通文件所在目录运行。'
    return 1
  fi
  [[ $PANEL_HEALTH_TIMEOUT =~ ^[1-9][0-9]{0,3}$ ]] || panel_error '健康检查时间配置无效。'
}

# 更新和卸载可从其他目录启动，部署路径取自两个既有面板容器的共同标签。
# 后续仍由 panel_identify_existing 核验项目、配置文件、服务和数据卷归属。
panel_resolve_existing_directory() {
  local mode="$1" locations directory
  local -a directories=()
  [[ $mode != install ]] || return 0
  # 当前目录存在部分配置时保留它作为明确目标，交给原有校验报告缺失项。
  [[ ! -e $PANEL_FILE && ! -e $PANEL_ENV ]] || return 0
  if ! locations=$(docker container inspect --format \
      '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' \
      springboot-backend vite-frontend 2>/dev/null); then
    panel_error '当前目录缺少现有 Compose 或 .env，且无法读取既有面板容器的安装目录。请在原安装目录重试。'
    return 1
  fi
  mapfile -t directories <<< "$locations"
  if [[ ${#directories[@]} != 2 || ${directories[0]} != /* || ${directories[0]} != "${directories[1]}" ]]; then
    panel_error '两个面板容器的安装目录标签缺失或不一致，请在原安装目录核对配置。'
    return 1
  fi
  directory=${directories[0]}
  if [[ ! -f $directory/docker-compose.yml || ! -f $directory/.env ]]; then
    panel_error "检测到的安装目录缺少 Compose 或 .env：$directory。请先恢复原配置。"
    return 1
  fi
  panel_init "$directory" || return 1
  printf '📂 已自动定位面板安装目录：%s\n' "$PANEL_DIR"
}

panel_lock() {
  if ! mkdir "$PANEL_DIR/.flux-panel.lock" 2>/dev/null; then
    panel_error '此目录已有面板操作在运行。如确认为异常退出，请先人工检查遗留锁和恢复目录。'
    return 1
  fi
}

panel_compose() {
  local file="$1" env_file="$2"
  shift 2
  # 始终使用明确的项目、路径及文件；部署参数来自指定 env 文件，避免 shell 值覆盖回滚/迁移配置。
  env -u JWT_SECRET -u FRONTEND_PORT -u BACKEND_PORT -u FRONTEND_BIND_IP -u BACKEND_BIND_IP \
    -u FRONTEND_BIND_IPV6 -u BACKEND_BIND_IPV6 -u FLUX_BACKEND_IMAGE -u FLUX_FRONTEND_IMAGE \
    -u PANEL_ALLOWED_ORIGINS -u FLUX_WEBSOCKET_LARGE_MESSAGE_SUPPORT_ENABLED \
    COMPOSE_PROFILES= COMPOSE_REMOVE_ORPHANS=false COMPOSE_IGNORE_ORPHANS=false \
    "${PANEL_COMPOSE[@]}" --project-name "$PANEL_PROJECT" --project-directory "$PANEL_DIR" \
    --env-file "$env_file" -f "$file" "$@"
}

panel_sha256() {
  if command -v sha256sum >/dev/null; then
    sha256sum < "$1" | cut -d ' ' -f 1
  else
    shasum -a 256 < "$1" | cut -d ' ' -f 1
  fi
}

# 内置模板以根目录 Compose 为准；部署测试校验两种模板的完整字节。
panel_embedded_compose() {
  local variant="$1"
  python3 -I -c '
import sys
variant = sys.argv[1]
text = sys.stdin.read()
if variant == "v6":
    lines = []
    for line in text.splitlines(keepends=True):
        lines.append(line)
        if "_BIND_IP-127.0.0.1}" in line:
            lines.append(line.replace("${BACKEND_BIND_IP-127.0.0.1}", "[${BACKEND_BIND_IPV6:-::1}]")
                             .replace("${FRONTEND_BIND_IP-127.0.0.1}", "[${FRONTEND_BIND_IPV6:-::1}]"))
        elif line == "    driver: bridge\n":
            lines.append("    enable_ipv6: true\n")
    text = "".join(lines)
sys.stdout.write(text)
' "$variant" <<'FLUX_COMPOSE_TEMPLATE'
services:
  backend:
    image: ${FLUX_BACKEND_IMAGE:-ahmadplayz721/flux-panel-backend:2.0.7-beta-r25}
    # SQLite 统计任务只允许单实例；同一数据卷不得再挂载给其他后端。
    scale: 1
    container_name: springboot-backend
    restart: unless-stopped
    environment:
      DB_PATH: /app/data/gost.db
      JWT_SECRET: ${JWT_SECRET:?请先在 .env 设置随机 JWT_SECRET（openssl rand -hex 32）}
      PANEL_ALLOWED_ORIGINS: ${PANEL_ALLOWED_ORIGINS:-}
      FLUX_WEBSOCKET_LARGE_MESSAGE_SUPPORT_ENABLED: ${FLUX_WEBSOCKET_LARGE_MESSAGE_SUPPORT_ENABLED:-true}
      INITIAL_ADMIN_PASSWORD: ${INITIAL_ADMIN_PASSWORD:-}
      LOG_DIR: /app/logs
      JAVA_OPTS: "-Xms64m -Xmx512m -XX:MaxMetaspaceSize=192m -XX:TrimNativeHeapInterval=15000 -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai"
    ports:
      - "${BACKEND_BIND_IP-127.0.0.1}:${BACKEND_PORT:-6365}:6365"
    volumes:
      - backend_logs:/app/logs
      - sqlite_data:/app/data
    networks:
      - gost-network
    stop_grace_period: 30s
    stop_signal: SIGTERM
    # 日志轮转：原配置使用默认 json-file 驱动且不限制大小（LogConfig.Config 为空），
    # 容器日志会随运行时间无限增长。生产实测 springboot-backend 的 json 日志已达 55MB
    # 且没有任何上限。10MB x 3 = 单容器最多 30MB，保留最近 3 份用于故障追踪。
    logging:
      driver: json-file
      options:
        max-size: "10m"
        max-file: "3"
    # 可选内存上限（默认注释，避免硬限制掩盖问题或触发 OOMKilled）：
    # 需同时保证 -Xmx512m + Metaspace 后仍有余量，建议不小于 900m。
    # mem_limit: 900m
    healthcheck:
      test: ["CMD", "sh", "-c", "wget --no-verbose --tries=1 --spider http://localhost:6365/flow/test || exit 1"]
      interval: 30s
      timeout: 10s
      retries: 5
      start_period: 60s

  frontend:
    image: ${FLUX_FRONTEND_IMAGE:-ahmadplayz721/flux-panel-frontend:2.0.7-beta-r25}
    container_name: vite-frontend
    restart: unless-stopped
    ports:
      - "${FRONTEND_BIND_IP-127.0.0.1}:${FRONTEND_PORT:-6366}:80"
    healthcheck:
      test: ["CMD", "wget", "--no-verbose", "--tries=1", "--spider", "http://127.0.0.1/"]
      interval: 10s
      timeout: 5s
      retries: 6
    depends_on:
      backend:
        condition: service_healthy
    networks:
      - gost-network
    logging:
      driver: json-file
      options:
        max-size: "10m"
        max-file: "3"


volumes:
  sqlite_data:
    name: sqlite_data
    driver: local
  backend_logs:
    name: backend_logs
    driver: local


networks:
  gost-network:
    driver: bridge
FLUX_COMPOSE_TEMPLATE
}

panel_download_compose() {
  local file="$1" variant="$2" name="docker-compose-$2.yml" expected actual url mirror script_dir compose_ref_path
  if [[ $variant == v4 ]]; then
    expected=${FLUX_COMPOSE_SHA256_V4:-1c6fa1b2917cb5761154db801b3e83bda757b429f50ee1e953c7b15e4a7175c2}
  else
    expected=${FLUX_COMPOSE_SHA256_V6:-b2b9bc91d71354518ea8402013cc7ba726d313f8fa74caa44c843d9a37377474}
  fi
  [[ $expected =~ ^[0-9a-f]{64}$ && $COMPOSE_REF =~ ^[A-Za-z0-9._/-]+$ ]] ||
    { panel_error 'Compose ref 或 SHA-256 无效。'; return 1; }
  script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
  if [[ -f $script_dir/$name ]] && cp -- "$script_dir/$name" "$file" &&
     actual=$(panel_sha256 "$file") && [[ $actual == "$expected" ]]; then
    return 0
  fi
  if panel_embedded_compose "$variant" > "$file" &&
     actual=$(panel_sha256 "$file") && [[ $actual == "$expected" ]]; then
    return 0
  fi
  url="https://raw.githubusercontent.com/$COMPOSE_REPO/$COMPOSE_REF/$name"
  compose_ref_path=${COMPOSE_REF#refs/tags/}
  compose_ref_path=${compose_ref_path#refs/heads/}
  local -a sources=(
    "$url"
    "https://cdn.jsdelivr.net/gh/$COMPOSE_REPO@$compose_ref_path/$name"
    "https://ghfast.top/$url"
  )
  for mirror in "${sources[@]}"; do
    rm -f -- "$file" || return 1
    if curl --proto '=https' --proto-redir '=https' -fsSL --connect-timeout 10 --max-time 45 \
        -o "$file" -- "$mirror" 2>/dev/null && actual=$(panel_sha256 "$file") && [[ $actual == "$expected" ]]; then
      return 0
    fi
  done
  panel_error '未取得通过固定 SHA-256 校验的 Compose 模板。'
}

# 根据两个原有容器的标签识别真实 Compose 项目。固定名称只用作初始查找。
# 从 Docker 取得的完整 JSON 只保存在 umask 077 的工作目录内，绝不输出到终端。
panel_identify_existing() {
  local work="$1" ids backend frontend
  [[ -f $PANEL_FILE && ! -L $PANEL_FILE && -f $PANEL_ENV && ! -L $PANEL_ENV ]] || { panel_error '当前目录缺少现有 Compose 或 .env。'; return 1; }
  docker container inspect springboot-backend vite-frontend > "$work/containers.json" 2>/dev/null ||
    { panel_error '需要找到两个既有面板容器才能核验归属。'; return 1; }
  PANEL_PROJECT=$(python3 -I - "$work/containers.json" "$PANEL_DIR" "$PANEL_FILE" <<'PY'
import json, re, sys
containers = json.load(open(sys.argv[1]))
expected = {'backend': '/springboot-backend', 'frontend': '/vite-frontend'}
projects = set()
for container in containers:
    labels = container['Config']['Labels'] or {}
    service = labels.get('com.docker.compose.service')
    assert expected.pop(service, None) == container['Name']
    assert labels.get('com.docker.compose.project.working_dir') == sys.argv[2]
    assert labels.get('com.docker.compose.project.config_files') == sys.argv[3]
    assert labels.get('com.docker.compose.oneoff', '').lower() == 'false'
    project = labels.get('com.docker.compose.project', '')
    assert re.fullmatch(r'[a-z0-9][a-z0-9_-]*', project)
    projects.add(project)
assert not expected and len(projects) == 1
print(projects.pop())
PY
  ) 2>/dev/null || { panel_error '容器标签与当前目录、配置或服务不匹配，未执行变更。'; return 1; }
  ids=$(docker ps -aq --filter "label=com.docker.compose.project=$PANEL_PROJECT" \
    --filter 'label=com.docker.compose.oneoff=False' --filter 'label=com.docker.compose.service=backend') || return 1
  backend=$(panel_container_id "$work" backend) || return 1
  [[ $ids == "${backend:0:12}" || $ids == "$backend" ]] || { panel_error '项目存在额外后端或归属变化。'; return 1; }
  ids=$(docker ps -aq --filter "label=com.docker.compose.project=$PANEL_PROJECT" \
    --filter 'label=com.docker.compose.oneoff=False' --filter 'label=com.docker.compose.service=frontend') || return 1
  frontend=$(panel_container_id "$work" frontend) || return 1
  [[ $ids == "${frontend:0:12}" || $ids == "$frontend" ]] || { panel_error '项目存在额外前端或归属变化。'; return 1; }
  ids=$(docker ps -aq --filter 'volume=sqlite_data') || return 1
  [[ $ids == "${backend:0:12}" || $ids == "$backend" ]] ||
    panel_error 'SQLite 数据卷未由现有后端独占，请确认单实例部署。'
}

panel_container_id() {
  python3 -I - "$1/containers.json" "$2" <<'PY'
import json, sys
for item in json.load(open(sys.argv[1])):
    if item['Config']['Labels']['com.docker.compose.service'] == sys.argv[2]:
        print(item['Id'])
        break
else:
    sys.exit(1)
PY
}

# 维护固定的 SQLite/日志卷命名和单后端约束。直接 Compose 部署保留同一约束。
panel_validate_model() {
  local file="$1" env_file="$2" model="$3"
  panel_compose "$file" "$env_file" config --format json > "$model" 2>/dev/null ||
    { panel_error 'Compose 配置解析失败，请检查模板和 .env。'; return 1; }
  python3 -I - "$model" <<'PY' 2>/dev/null || { panel_error '配置须为预期的双服务、命名卷及单个 SQLite 后端。'; return 1; }
import json, sys
model = json.load(open(sys.argv[1]))
services = model['services']
assert set(services) == {'backend', 'frontend'}
backend, frontend = services['backend'], services['frontend']
assert backend['container_name'] == 'springboot-backend' and frontend['container_name'] == 'vite-frontend'
for service in (backend, frontend):
    assert service.get('scale', 1) == service.get('deploy', {}).get('replicas', 1) == 1
    assert service.get('image') and not service.get('build') and not service.get('profiles')
assert backend['environment']['DB_PATH'] == '/app/data/gost.db'
assert len(backend['volumes']) == 2
assert {x['target']: x['source'] for x in backend['volumes'] if x['type'] == 'volume'} == {
    '/app/data': 'sqlite_data', '/app/logs': 'backend_logs',
}
assert all(model['volumes'][x]['name'] == x for x in ('sqlite_data', 'backend_logs'))
PY
}

panel_pick_variant() {
  if [[ -n ${FLUX_PANEL_VARIANT:-} ]]; then
    case $FLUX_PANEL_VARIANT in v4|v6) printf '%s\n' "$FLUX_PANEL_VARIANT"; return;; esac
    return 1
  fi
  # IPv6 on the host does not guarantee that the Docker bridge supports IPv6.
  # Existing upgrades choose the variant from inspected port bindings instead.
  echo v4
}

panel_port() {
  [[ $1 =~ ^[0-9]{1,5}$ ]] && (( 10#$1 >= 1 && 10#$1 <= 65535 ))
}

panel_new_env() {
  local file="$1" frontend backend secret initial_password frontend_bind
  case ${FLUX_PANEL_PUBLIC:-0} in
    0) frontend_bind=127.0.0.1 ;;
    1) frontend_bind=0.0.0.0 ;;
    *) panel_error 'FLUX_PANEL_PUBLIC 仅支持 0 或 1。'; return 1 ;;
  esac
  read -r -p '前端端口（默认 6366）: ' frontend || return 1
  read -r -p '后端端口（默认 6365）: ' backend || return 1
  frontend=${frontend:-6366}
  backend=${backend:-6365}
  if ! panel_port "$frontend" || ! panel_port "$backend" || ((10#$frontend == 10#$backend)); then
    panel_error '请输入两个不同的有效 TCP 端口。'; return 1
  fi
  frontend=$((10#$frontend))
  backend=$((10#$backend))
  secret=$(openssl rand -hex 32) && [[ $secret =~ ^[0-9a-f]{64}$ ]] || return 1
  initial_password=$(openssl rand -hex 24) && [[ $initial_password =~ ^[0-9a-f]{48}$ ]] || return 1
  (umask 077; printf 'JWT_SECRET=%s\nINITIAL_ADMIN_PASSWORD=%s\nFRONTEND_PORT=%s\nBACKEND_PORT=%s\nFRONTEND_BIND_IP=%s\n' \
    "$secret" "$initial_password" "$frontend" "$backend" "$frontend_bind" > "$file")
}

# 将现有运行容器的已发布端口迁移到新模板。保留 .env 的其他内容；只补旧模板忽略的绑定。
# Python 不打印任何密钥，也不执行 .env 文件中的内容。
panel_migrate_env() {
  local work="$1"
  python3 -I - "$work" "$PANEL_IMAGE_SOURCE" <<'PY' 2>/dev/null || { panel_error '端口、SQLite 卷或旧环境配置不符合标准拓扑，请先备份并核对部署。'; return 1; }
import ipaddress, json, pathlib, re, subprocess, sys
work = pathlib.Path(sys.argv[1])
model = json.loads((work / 'old-model.json').read_text())
containers = json.loads((work / 'containers.json').read_text())
env = (work / 'old.env').read_text()
replacements = {}
expected_ports = {}
dual_stack = False
for c in containers:
    role = c['Config']['Labels']['com.docker.compose.service']
    port_key = '6365/tcp' if role == 'backend' else '80/tcp'
    bindings = c['HostConfig']['PortBindings'] or {}
    assert list(bindings) == [port_key] and bindings[port_key]
    addresses = {}
    host_ports = set()
    for b in bindings[port_key]:
        host = ipaddress.ip_address(b['HostIp'] or '0.0.0.0')
        assert host.version not in addresses and not getattr(host, 'scope_id', None)
        addresses[host.version] = str(host) if b['HostIp'] else ''
        host_ports.add(int(b['HostPort']))
    assert len(host_ports) == 1 and 4 in addresses and all(1 <= p <= 65535 for p in host_ports)
    key = role.upper()
    published = str(host_ports.pop())
    replacements[f'{key}_PORT'] = published
    replacements[f'{key}_BIND_IP'] = addresses[4]
    expected_ports[role] = [[address, published] for address in addresses.values()]
    if 6 in addresses:
        replacements[f'{key}_BIND_IPV6'] = addresses[6]
        dual_stack = True
    if role == 'backend':
        mounts = {m['Destination']: m for m in c['Mounts']}
        for destination, name in (('/app/data', 'sqlite_data'), ('/app/logs', 'backend_logs')):
            assert mounts[destination]['Type'] == 'volume' and mounts[destination]['Name'] == name
if dual_stack:
    assert all(f'{s}_BIND_IPV6' in replacements for s in ('FRONTEND', 'BACKEND'))
backend = next(c for c in containers if c['Config']['Labels']['com.docker.compose.service'] == 'backend')
active_env = dict(kv.split('=', 1) for kv in backend['Config'].get('Env', []) if '=' in kv)
# 以实际容器环境为准。若运行配置偏离文件，先人工协调外部注入来源，避免无意改变认证。
rendered = str(model['services']['backend']['environment'].get('JWT_SECRET') or '')
original = active_env.get('JWT_SECRET', '')
# Compose config serializes literal dollar signs as $$ so its output can be parsed again.
assert rendered == original.replace('$', '$$')
secret = original.strip()
# 与后端最低长度、占位符及重复字符判据保持一致。旧脚本的 16 位值会轮换。
if len(secret.encode()) < 32 or len(set(secret)) < 2 or secret.lower() == 'change-me-to-a-random-string':
    replacements['JWT_SECRET'] = subprocess.check_output(['openssl', 'rand', '-hex', '32'], text=True).strip()
    assert re.fullmatch(r'[0-9a-f]{64}', replacements['JWT_SECRET'])
    (work / 'rotated').touch()
(work / 'expected-deployment.json').write_text(json.dumps({
    'ports': expected_ports,
    'new_secret': replacements.get('JWT_SECRET', original).replace('$', '$$'),
    'old_secret': rendered,
}))
# 只替换旧文件中的普通单行赋值。非标准 JWT 或端口配置需先人工迁移。
lines = env.splitlines(keepends=True)
pending = dict(replacements)
for i, line in enumerate(lines):
    match = re.match(r'^\s*(?:export\s+)?([A-Z][A-Z0-9_]*)\s*=\s*(.*)$', line)
    # 仅在显式选择发布版时，从待切换副本移除镜像覆盖，保留原配置供回滚。
    reset_image = sys.argv[2] != 'auto' and match and match[1] in ('FLUX_BACKEND_IMAGE', 'FLUX_FRONTEND_IMAGE')
    if match and (match[1] in replacements or reset_image):
        value = match[2]
        if value.startswith(("'", '"')):
            assert re.fullmatch(r"(['\"])(?:[^\\]|\\.)*\1(?:\s*#.*)?\s*", value)
        key = match[1]
        if reset_image:
            lines[i] = ''
            continue
        lines[i] = f'{key}={replacements[key]}\n'
        pending.pop(key, None)
with (work / 'new.env').open('w') as out:
    out.write(''.join(lines))
    if pending:
        out.write('\n# Flux 面板迁移：保留既有端口与绑定。\n')
        for key, value in pending.items():
            out.write(f'{key}={value}\n')
(work / 'variant').write_text('v6' if dual_stack else 'v4')
PY
}

# 更新和回滚的配置都须匹配从现有容器检查得到的端口和相应密钥。
panel_validate_migration() {
  python3 -I - "$1" "$2" "$3" <<'PY' 2>/dev/null || { panel_error '生成的配置与现有端口或预期认证设置不一致，未执行变更。'; return 1; }
import ipaddress, json, pathlib, sys
work = pathlib.Path(sys.argv[1])
expected = json.loads((work / 'expected-deployment.json').read_text())
services = json.loads((work / sys.argv[2]).read_text())['services']
for role, target in (('backend', 6365), ('frontend', 80)):
    actual = []
    for binding in services[role]['ports']:
        assert binding['target'] == target and binding['protocol'] == 'tcp'
        host = binding.get('host_ip') or ''
        actual.append([str(ipaddress.ip_address(host)) if host else '', str(binding['published'])])
    assert sorted(actual) == sorted(expected['ports'][role])
actual_secret = services['backend']['environment'].get('JWT_SECRET') or ''
assert actual_secret == expected[sys.argv[3] + '_secret']
PY
}

# Docker 原始错误可能包含代理凭据、签名下载地址或环境变量。
panel_image_error() {
  local message reason
  message=$(<"$1")
  case ${message,,} in
    *'no space left'*|*'disk quota exceeded'*) reason='磁盘空间或配额不足' ;;
    *'too many requests'*|*toomanyrequests*|*'rate limit'*|*429*) reason='镜像仓库限流 (429)' ;;
    *'access denied'*|*unauthorized*|*'authentication required'*|*forbidden*) reason='仓库拒绝访问或镜像不存在 (access denied)' ;;
    *'no matching manifest'*|*'no match for platform'*) reason='镜像不支持此平台' ;;
    *'manifest unknown'*|*'not found'*) reason='镜像或标签不存在' ;;
    *'no such host'*|*'server misbehaving'*|*'dial tcp: lookup'*) reason='DNS 解析失败' ;;
    *x509*|*certificate*) reason='TLS 证书校验失败' ;;
    *timeout*|*'deadline exceeded'*) reason='网络连接超时' ;;
    *'connection refused'*|*'connection reset'*|*'network is unreachable'*|*eof*) reason='网络连接失败或中断' ;;
    *) reason="Docker 返回错误码 $3" ;;
  esac
  echo "⚠️ $2失败：$reason。" >&2
}

# 镜像在版本标签创建后才构建，校验清单随节点包发布在独立版本标签上。
panel_archive_checksums() {
  curl -q -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 10 --max-time 45 \
    --retry 2 --max-filesize 1024 -o "$1" \
    "https://raw.githubusercontent.com/$COMPOSE_REPO/refs/tags/agent-$PANEL_ARCHIVE_VERSION/PANEL_SHA256SUMS" 2>/dev/null
}

panel_load_release_images() {
  local work="$1" platform arch expected revision url archive="$1/images.tar.gz" status role info
  platform=$(docker version --format '{{.Server.Os}}/{{.Server.Arch}}' 2>/dev/null) ||
    { panel_error '无法识别 Docker 服务端架构。'; return 1; }
  case $platform in
    linux/amd64|linux/arm64) arch=${platform#linux/} ;;
    *) panel_error 'GitHub 面板镜像包仅支持 Linux amd64 和 arm64。'; return 1 ;;
  esac
  panel_archive_checksums "$work/PANEL_SHA256SUMS" ||
    { panel_error 'GitHub 镜像包 SHA-256 清单下载失败。'; return 1; }
  expected=$(awk -v file="flux-panel-linux-$arch.tar.gz" '$2 == file {print $1}' "$work/PANEL_SHA256SUMS")
  revision=$(awk '$1 == "#" && $2 == "revision" {print $3}' "$work/PANEL_SHA256SUMS")
  [[ $expected =~ ^[a-f0-9]{64}$ && $revision =~ ^[a-f0-9]{40}$ ]] ||
    { panel_error 'GitHub 镜像包 SHA-256 清单格式错误。'; return 1; }
  url="https://github.com/$COMPOSE_REPO/releases/download/$PANEL_ARCHIVE_VERSION/flux-panel-linux-$arch.tar.gz"
  echo "⬇️ 正在从 GitHub 下载面板镜像包 $PANEL_ARCHIVE_VERSION ($arch)。"
  status=$(curl -q -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 10 --max-time 600 \
    --retry 1 -w '%{http_code}' -o "$archive" "$url" 2>/dev/null) ||
    { panel_error "GitHub 镜像包下载失败 (curl $?, HTTP ${status:-000})。"; return 1; }
  [[ $(panel_sha256 "$archive") == "$expected" ]] ||
    { panel_error 'GitHub 镜像包 SHA-256 校验失败。'; return 1; }
  echo '📦 校验通过，正在导入前后端镜像。'
  docker image load -i "$archive" > "$work/image.log" 2>&1 ||
    { panel_image_error "$work/image.log" '镜像导入' "$?"; return 1; }
  for role in backend frontend; do
    info=$(docker image inspect --format '{{.Os}}/{{.Architecture}} {{index .Config.Labels "org.opencontainers.image.revision"}}' \
      "ahmadplayz721/flux-panel-$role:$PANEL_ARCHIVE_VERSION" 2>/dev/null) &&
      [[ $info == "$platform $revision" ]] ||
      { panel_error "$role 镜像导入后平台或版本校验失败。"; return 1; }
  done
}

panel_prepare_images() {
  local work="$1" role custom=0
  # 归档只可用于最终 Compose 配置中恰好匹配两个发布标签的部署。
  python3 -I - "$work/new-model.json" "$PANEL_ARCHIVE_VERSION" <<'PY' || custom=1
import json, sys
services = json.load(open(sys.argv[1]))['services']
sys.exit(any(services[role]['image'] != f'ahmadplayz721/flux-panel-{role}:{sys.argv[2]}'
             for role in ('backend', 'frontend')))
PY
  if ((custom)); then
    [[ $PANEL_IMAGE_SOURCE == auto ]] || { panel_error '目标配置仍有镜像覆盖，请核对 .env。'; return 1; }
    echo 'ℹ️ 正在使用自定义镜像。要切回发布版，可用 FLUX_PANEL_IMAGE_SOURCE=release bash panel_install.sh 重新更新。'
  elif [[ $PANEL_IMAGE_SOURCE == github ]]; then
    panel_load_release_images "$work"
    return $?
  fi
  echo '⬇️ 预拉取镜像，现有面板继续运行。'
  for role in backend frontend; do
    panel_compose "$work/new.yml" "$work/new.env" pull --quiet "$role" > "$work/image.log" 2>&1 && continue
    panel_image_error "$work/image.log" "$role 镜像拉取" "$?"
    ((custom == 0)) || return 1
    panel_load_release_images "$work"
    return $?
  done
}

# 将回滚固定在已运行的内容 ID，而不是可被 pull 覆盖的镜像标签。
panel_save_images() {
  local work="$1" token="${1##*.}" backend_tag frontend_tag
  backend_tag="flux-panel-rollback/backend:${token,,}"
  frontend_tag="flux-panel-rollback/frontend:${token,,}"
  python3 -I - "$work" "$backend_tag" "$frontend_tag" <<'PY' 2>/dev/null || return 1
import json, pathlib, re, subprocess, sys
work = pathlib.Path(sys.argv[1])
tags = dict(zip(('backend','frontend'), sys.argv[2:]))
for c in json.loads((work / 'containers.json').read_text()):
    role = c['Config']['Labels']['com.docker.compose.service']
    image = c['Image']
    assert re.fullmatch('sha256:[a-f0-9]{64}', image)
    subprocess.run(['docker','image','tag',image,tags[role]], check=True)
    with (work / 'rollback-tags').open('a') as f:
        f.write(tags[role] + '\n')
# 回滚时仍使用同一个 -f 绝对路径，以免改变 Compose 容器的 config_files 标签。
# config --format json already escapes literal dollar signs for round-tripping.
model = json.loads((work / 'old-model.json').read_text())
for role, tag in tags.items():
    model['services'][role]['image'] = tag
(work / 'rollback.yml').write_text(json.dumps(model))
stopped = [c['Config']['Labels']['com.docker.compose.service'] for c in json.loads((work / 'containers.json').read_text()) if not c['State']['Running']]
(work / 'old-stopped-services').write_text(''.join(x + '\n' for x in stopped))
PY
}

# 排除健康探针、重启时间等会随时间变化的 inspect 字段。
panel_same_containers() {
  python3 -I - "$1/old-containers.json" "$1/containers.json" <<'PY' 2>/dev/null
import json, sys

def snapshot(path):
    fields = ('Id', 'Name', 'Image', 'Config', 'HostConfig', 'Mounts')
    with open(path) as source:
        containers = json.load(source)
    # Docker may list unchanged mounts in a different order on each inspect.
    # Compare the full records, including source and permissions, by destination.
    for container in containers:
        container['Mounts'].sort(key=lambda mount: mount['Destination'])
    return {c['Id']: [*(c[field] for field in fields), c['State']['Running']]
            for c in containers}

sys.exit(snapshot(sys.argv[1]) != snapshot(sys.argv[2]))
PY
}

panel_new_owner() {
  local project_conflicts name_conflicts volumes all_ids volume users user confirm
  # Docker 返回错误时立即停工，不把 daemon 不可达解释为“没有对象”。
  project_conflicts=$(docker ps -aq --filter "label=com.docker.compose.project=$PANEL_PROJECT") || return 1
  name_conflicts=$(docker ps -aq --filter 'name=^/(springboot-backend|vite-frontend)$') || return 1
  volumes=$(docker volume ls -q --filter 'name=^(sqlite_data|backend_logs)$') || return 1
  [[ -z ${project_conflicts}${name_conflicts}${volumes} ]] && return 0

  echo '⚠️ 新安装检测到可能属于旧部署的 Docker 资源：' >&2
  [[ -n $project_conflicts ]] && printf '  Compose 项目 %s 的容器 ID：%s\n' "$PANEL_PROJECT" "$project_conflicts" >&2
  [[ -n $name_conflicts ]] && printf '  同名面板容器 ID：%s\n' "$name_conflicts" >&2
  [[ -n $volumes ]] && printf '  历史命名卷：%s\n' "$volumes" >&2
  echo '选择“是”会停止并删除上面列出的容器，并删除这些命名卷。容器和卷中的数据不可恢复。' >&2
  read -r -p '确认清理列出的旧资源并继续安装？(y/N): ' confirm || return 1
  [[ $confirm == [yY] ]] || { panel_error '已保留旧资源，安装停止。'; return 1; }

  all_ids=$(printf '%s\n%s\n' "$project_conflicts" "$name_conflicts" | awk 'NF && !seen[$0]++')
  for volume in $volumes; do
    users=$(docker ps -aq --filter "volume=$volume") || return 1
    for user in $users; do
      case $'\n'$all_ids$'\n' in
        *$'\n'$user$'\n'*) ;;
        *) panel_error "命名卷 $volume 仍被未列出的容器 $user 使用，未执行清理。"; return 1 ;;
      esac
    done
  done
  if [[ -n $all_ids ]]; then
    docker rm -f $all_ids || { panel_error '旧容器清理失败，未继续安装。'; return 1; }
  fi
  for volume in $volumes; do
    docker volume rm "$volume" || { panel_error "命名卷 $volume 清理失败，未继续安装。"; return 1; }
  done

  project_conflicts=$(docker ps -aq --filter "label=com.docker.compose.project=$PANEL_PROJECT") || return 1
  name_conflicts=$(docker ps -aq --filter 'name=^/(springboot-backend|vite-frontend)$') || return 1
  volumes=$(docker volume ls -q --filter 'name=^(sqlite_data|backend_logs)$') || return 1
  [[ -z ${project_conflicts}${name_conflicts}${volumes} ]] ||
    { panel_error '清理后仍检测到冲突资源，未继续安装。'; return 1; }
}

panel_remove_containers() {
  local work="$1" backend frontend
  backend=$(panel_container_id "$work" backend) && frontend=$(panel_container_id "$work" frontend) || return 1
  docker stop --time 30 "$backend" "$frontend" && docker rm "$backend" "$frontend"
}

panel_transaction() (
  umask 077
  local mode="$1" work='' changed=0 start_attempted=0 failed_rollback=0 rc=0 variant tag service
  panel_init && panel_resolve_existing_directory "$mode" && panel_lock || exit 1
  panel_finish() {
    rc=$?
    trap - EXIT
    trap '' INT TERM
    if ((rc != 0 && changed)); then
      echo '⚠️ 面板操作失败，正在恢复旧配置和运行状态。' >&2
      if [[ $mode == update ]]; then
        cp -- "$work/old.env" "$work/restore.env" && mv -f -- "$work/restore.env" "$PANEL_ENV" || failed_rollback=1
        if ((failed_rollback == 0 && start_attempted)); then
          if cp -- "$work/rollback.yml" "$work/restore.yml" && mv -f -- "$work/restore.yml" "$PANEL_FILE" &&
             panel_compose "$PANEL_FILE" "$PANEL_ENV" up -d --no-build --pull never --wait \
               --wait-timeout "$PANEL_HEALTH_TIMEOUT" >/dev/null 2>&1; then
            while IFS= read -r service; do
              panel_compose "$PANEL_FILE" "$PANEL_ENV" stop "$service" >/dev/null 2>&1 || failed_rollback=1
            done < "$work/old-stopped-services"
          else
            failed_rollback=1
          fi
        fi
        cp -p -- "$work/old.yml" "$work/restore-original.yml" &&
          mv -f -- "$work/restore-original.yml" "$PANEL_FILE" || failed_rollback=1
      else
        if ((start_attempted)); then
          panel_compose "$PANEL_FILE" "$PANEL_ENV" rm -s -f backend frontend >/dev/null 2>&1 || failed_rollback=1
        fi
        if ((failed_rollback == 0)); then
          rm -f -- "$PANEL_FILE" "$PANEL_ENV" || failed_rollback=1
        fi
      fi
    fi
    if ((failed_rollback)); then
      echo "❌ 自动回滚未完成，核对旧配置、镜像记录和运行状态：$work" >&2
    elif [[ -n $work ]]; then
      if [[ -f $work/rollback-tags && ( $rc == 0 || $start_attempted == 0 ) ]]; then
        while IFS= read -r tag; do
          docker image rm "$tag" >/dev/null 2>&1 || true
        done < "$work/rollback-tags"
      fi
      rm -rf -- "$work"
    fi
    rmdir -- "$PANEL_DIR/.flux-panel.lock" 2>/dev/null || true
    exit "$rc"
  }
  trap panel_finish EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  work=$(mktemp -d "$PANEL_DIR/.flux-panel.XXXXXX") || exit 1
  case $PANEL_IMAGE_SOURCE in
    auto|release|github) ;;
    *) panel_error 'FLUX_PANEL_IMAGE_SOURCE 仅支持 auto、release 或 github。'; exit 1 ;;
  esac
  if [[ $mode == install && ( -e $PANEL_FILE || -e $PANEL_ENV ) ]]; then
    panel_error '当前目录已有配置，请使用更新或在空目录安装。'
    exit 1
  fi
  panel_prepare_dependencies "$mode" "$work" || exit 1
  if [[ $mode == uninstall ]]; then
    panel_identify_existing "$work" || exit 1
    local confirm
    read -r -p "确认移除项目 $PANEL_PROJECT 的面板容器？保留卷和配置 (y/N): " confirm || exit 1
    [[ $confirm == [yY] ]] || exit 0
    # 再核验一次，且使用已核验的不可变容器 ID，绝不 down 其他服务、删除卷或镜像。
    panel_identify_existing "$work" && panel_validate_model "$PANEL_FILE" "$PANEL_ENV" "$work/model.json" &&
      panel_remove_containers "$work" || exit 1
    echo '✅ 已移除面板容器，保留两个命名卷、项目配置和镜像。'
    exit 0
  fi
  if [[ $mode == install ]]; then
    PANEL_PROJECT=${FLUX_PANEL_PROJECT:-flux-panel}
    [[ $PANEL_PROJECT =~ ^[a-z0-9][a-z0-9_-]*$ ]] || { panel_error 'Compose 项目名格式无效。'; exit 1; }
    panel_new_owner || exit 1
    variant=$(panel_pick_variant) || exit 1
    panel_new_env "$work/new.env" || exit 1
  else
    panel_identify_existing "$work" || exit 1
    cp -p -- "$PANEL_FILE" "$work/old.yml" && cp -- "$PANEL_ENV" "$work/old.env" &&
      chmod 600 "$work/old.env" || exit 1
    panel_validate_model "$PANEL_FILE" "$PANEL_ENV" "$work/old-model.json" &&
      panel_migrate_env "$work" || exit 1
    variant=$(<"$work/variant")
    cp -- "$work/containers.json" "$work/old-containers.json" || exit 1
    panel_save_images "$work" &&
      panel_validate_model "$work/rollback.yml" "$work/old.env" "$work/rollback-model.json" &&
      panel_validate_migration "$work" rollback-model.json old ||
      { panel_error '未能验证回滚配置及旧镜像，未执行变更。'; exit 1; }
  fi
  panel_download_compose "$work/new.yml" "$variant" &&
    panel_validate_model "$work/new.yml" "$work/new.env" "$work/new-model.json" || exit 1
  if [[ $mode == update ]]; then
    panel_validate_migration "$work" new-model.json new || exit 1
  fi
  panel_prepare_images "$work" || { panel_error '镜像准备失败，现有容器未修改。'; exit 1; }
  if [[ $mode == update ]]; then
    local saved_project="$PANEL_PROJECT"
    panel_identify_existing "$work" && [[ $saved_project == "$PANEL_PROJECT" ]] || exit 1
    cmp -s "$PANEL_FILE" "$work/old.yml" && cmp -s "$PANEL_ENV" "$work/old.env" &&
      panel_same_containers "$work" ||
      { panel_error '拉取镜像期间部署文件已变化，请重新执行。'; exit 1; }
  else
    panel_new_owner && [[ ! -e $PANEL_FILE && ! -L $PANEL_FILE && ! -e $PANEL_ENV && ! -L $PANEL_ENV ]] || exit 1
  fi
  changed=1
  chmod 644 "$work/new.yml" && mv -f -- "$work/new.yml" "$PANEL_FILE" &&
    chmod 600 "$work/new.env" && mv -f -- "$work/new.env" "$PANEL_ENV" || exit 1
  start_attempted=1
  panel_compose "$PANEL_FILE" "$PANEL_ENV" up -d --no-build --pull never --wait \
    --wait-timeout "$PANEL_HEALTH_TIMEOUT" >/dev/null 2>&1 ||
    { panel_error '面板未通过启动或健康检查。'; exit 1; }
  if [[ -f $work/rotated ]]; then
    echo '⚠️ 已轮换旧 JWT 密钥，请重新登录面板。'
  fi
  if [[ $mode == install ]]; then
    local front_port
    front_port=$(sed -n 's/^FRONTEND_PORT=//p' "$PANEL_ENV")
    if [[ ${FLUX_PANEL_PUBLIC:-0} == 1 ]]; then
      printf '✅ 面板已就绪。访问地址：http://服务器IP:%s/\n' "$front_port"
    else
      printf '✅ 面板已就绪。服务器本机访问：http://127.0.0.1:%s/\n' "$front_port"
    fi
    echo '管理员账号：admin_user'
    echo "在此目录查询初始密码：sed -n 's/^INITIAL_ADMIN_PASSWORD=//p' .env"
  else
    echo '✅ 面板更新完成，两个服务均通过健康检查。'
  fi
)

main() {
  local choice
  while true; do
    printf '%s\n' '1. 安装面板' '2. 更新面板' '3. 卸载面板（保留数据）' '4. 退出'
    read -r -p '请输入选项 (1-4): ' choice || return 1
    case "$choice" in
      1) panel_transaction install; return $? ;;
      2) panel_transaction update; return $? ;;
      3) panel_transaction uninstall; return $? ;;
      4) return 0 ;;
      *) echo '❌ 无效选项，请输入 1-4。' ;;
    esac
  done
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
  main "$@"
fi
