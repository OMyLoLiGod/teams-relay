#!/usr/bin/env bash
#
# relay 启停脚本（Linux / macOS 通用，兼容 macOS 自带的 bash 3.2）
#
#   relayctl.sh <server|agent> <start|stop|restart|status|logs>
#   relayctl.sh agent console        打开 Mac 本机管理控制台（macOS 上直接打开浏览器）
#
# 平时用 bin/server.sh 和 bin/agent.sh 即可，它们只是调用这个脚本。
#
# 目录约定（RELAY_HOME 默认是 bin/ 的上一级目录）：
#   $RELAY_HOME/relay.jar
#   $RELAY_HOME/server.yml | agent.yml     配置
#   $RELAY_HOME/server.env | agent.env     密码等环境变量（可选，KEY=VALUE，chmod 600）
#   $RELAY_HOME/certs/                     证书
#   $RELAY_HOME/logs/<mode>.out            控制台输出（每次 start 时旧的轮转为 .out.1）
#   $RELAY_HOME/run/<mode>.pid
#
# 可覆盖的环境变量（也可以写在 <mode>.env 里，例如 JAVA_HOME=/opt/jdk-21）：
#   RELAY_HOME  RELAY_JAR  RELAY_CONFIG  RELAY_ENV_FILE  JAVA_HOME  JAVA_OPTS
#   START_TIMEOUT(默认 60 秒)  STOP_TIMEOUT(默认 30 秒)
#   RELAY_CAFFEINATE=0         macOS 上 agent 默认用 caffeinate 阻止空闲休眠，设为 0 关闭
#   RELAY_ALLOW_ROOT=1         允许以 root 启动（默认拒绝）
#   RELAY_CONSOLE_PORT         agent 控制台端口（默认 8090，与 agent.yml 里的 server.port 一致）
#   RELAY_CONSOLE_TOKEN_FILE   控制台令牌文件（默认 ~/.relay/console-token）
#
# 以运行服务的普通用户执行（Linux 上是 botuser：su - botuser 之后再执行），不要用 root。
# 注意：和 systemd / launchd 二选一，不要同时用两种方式管理同一个进程。
#
set -u

MODE=${1:-}
CMD=${2:-}
case "$MODE" in server|agent) ;; *) sed -n '3,28p' "$0"; exit 2 ;; esac
case "$CMD" in start|stop|restart|status|logs|console) ;; *) sed -n '3,28p' "$0"; exit 2 ;; esac

BIN_DIR=$(cd "$(dirname "$0")" && pwd)
RELAY_HOME=${RELAY_HOME:-$(dirname "$BIN_DIR")}
JAR=${RELAY_JAR:-$RELAY_HOME/relay.jar}
CONFIG=${RELAY_CONFIG:-$RELAY_HOME/$MODE.yml}
ENV_FILE=${RELAY_ENV_FILE:-$RELAY_HOME/$MODE.env}
RUN_DIR=$RELAY_HOME/run
LOG_DIR=$RELAY_HOME/logs
PID_FILE=$RUN_DIR/$MODE.pid
OUT=$LOG_DIR/$MODE.out
JAVA_OPTS=${JAVA_OPTS:--Xms64m -Xmx256m}
START_TIMEOUT=${START_TIMEOUT:-60}
STOP_TIMEOUT=${STOP_TIMEOUT:-30}

say()  { echo "[relay $MODE] $*"; }
die()  { echo "[relay $MODE] ERROR: $*" >&2; exit 1; }

# 绝对路径（Windows Git Bash 下给 Java 用 C:/ 形式，仅用于本地测试）
abs_path() {
  local d b
  d=$(cd "$(dirname "$1")" 2>/dev/null && { pwd -W 2>/dev/null || pwd; }) || return 1
  b=$(basename "$1")
  printf '%s/%s\n' "$d" "$b"
}

find_java() {
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA="$JAVA_HOME/bin/java"
  elif [ "$(uname -s)" = Darwin ] && /usr/libexec/java_home -v 21+ >/dev/null 2>&1; then
    JAVA="$(/usr/libexec/java_home -v 21+)/bin/java"
  elif command -v java >/dev/null 2>&1; then
    JAVA=$(command -v java)
  else
    die "java not found (set JAVA_HOME to a JDK 21+)"
  fi
  local major
  # "21.0.2" -> 21；老式的 "1.8.0_482" -> 8
  major=$("$JAVA" -version 2>&1 | head -1 | sed -E 's/.*version "(1\.)?([0-9]+).*/\2/')
  case "$major" in ''|*[!0-9]*) die "cannot determine java version of $JAVA" ;; esac
  [ "$major" -ge 21 ] || die "JDK 21+ required, $JAVA is version $major"
}

read_pid() {
  [ -f "$PID_FILE" ] && tr -d ' \n' < "$PID_FILE"
}

# 进程存在，并且确实是 relay 的这个模式（防止 PID 被系统复用后误杀别的进程）
is_running() {
  local pid cmdline
  pid=$(read_pid) || return 1
  [ -n "$pid" ] || return 1
  kill -0 "$pid" 2>/dev/null || return 1
  if cmdline=$(ps -p "$pid" -o command= 2>/dev/null); then
    case "$cmdline" in *relay*.jar*" $MODE"*) return 0 ;; *) return 1 ;; esac
  fi
  return 0   # ps 不支持 -o（如 Git Bash）时只能相信 kill -0
}

# 从配置里读 server.address / server.port（status 用）
http_endpoint() {
  local port addr
  port=$(awk '/^server:/{s=1;next} /^[^ #]/{s=0} s && /^[ ]+port:/{print $2; exit}' "$CONFIG" 2>/dev/null)
  addr=$(awk '/^server:/{s=1;next} /^[^ #]/{s=0} s && /^[ ]+address:/{print $2; exit}' "$CONFIG" 2>/dev/null)
  echo "http://${addr:-127.0.0.1}:${port:-8080}"
}

refuse_root() {
  if [ "$(id -u)" = 0 ] && [ "${RELAY_ALLOW_ROOT:-0}" != 1 ]; then
    die "do not run as root — switch to the service user first (e.g. su - botuser), then run: $0 $MODE $CMD"
  fi
}

do_start() {
  refuse_root
  if is_running; then
    say "already running (pid $(read_pid))"
    return 0
  fi
  rm -f "$PID_FILE"
  [ -f "$JAR" ] || die "jar not found: $JAR"
  [ -f "$CONFIG" ] || die "config not found: $CONFIG"
  mkdir -p "$RUN_DIR" "$LOG_DIR" || die "cannot create $RUN_DIR / $LOG_DIR (owned by another user?)"
  [ -w "$LOG_DIR" ] && [ -w "$RUN_DIR" ] || die "$LOG_DIR or $RUN_DIR is not writable by $(id -un) — was it started as root before? fix ownership first"

  # 先读 env 文件：里面可以设置 JAVA_HOME / JAVA_OPTS（cron 等非登录 shell 启动时尤其需要）
  if [ -f "$ENV_FILE" ]; then
    if [ -n "$(find "$ENV_FILE" -perm -004 2>/dev/null)" ]; then
      say "WARNING: $ENV_FILE is world-readable, run: chmod 600 $ENV_FILE"
    fi
    set -a
    # shellcheck disable=SC1090
    . "$ENV_FILE"
    set +a
    JAVA_OPTS=${JAVA_OPTS:--Xms64m -Xmx256m}
  fi
  find_java

  [ -f "$OUT" ] && mv -f "$OUT" "$OUT.1"
  local cfg jar
  cfg=$(abs_path "$CONFIG") || die "cannot resolve $CONFIG"
  jar=$(abs_path "$JAR") || die "cannot resolve $JAR"

  # 工作目录 = RELAY_HOME，配置里的相对路径（certs/...、锁文件等）都相对它
  cd "$RELAY_HOME" || die "cannot cd to $RELAY_HOME"
  # shellcheck disable=SC2086
  nohup "$JAVA" $JAVA_OPTS -jar "$jar" "$MODE" "--spring.config.additional-location=file:$cfg" \
      >> "$OUT" 2>&1 < /dev/null &
  local pid=$!
  echo "$pid" > "$PID_FILE"
  say "starting as $(id -un) (pid $pid, java: $JAVA), log: $OUT"

  if [ "$MODE" = agent ] && [ "$(uname -s)" = Darwin ] && [ "${RELAY_CAFFEINATE:-1}" != 0 ]; then
    # 进程活着期间阻止空闲休眠；进程退出 caffeinate 自动结束
    nohup /usr/bin/caffeinate -i -w "$pid" >/dev/null 2>&1 &
  fi

  local ok_pattern fail_pattern='Application run failed|APPLICATION FAILED TO START'
  if [ "$MODE" = server ]; then ok_pattern='Started RelayApplication'; else ok_pattern='connected to server'; fi

  local waited=0
  while [ "$waited" -lt "$START_TIMEOUT" ]; do
    if ! kill -0 "$pid" 2>/dev/null; then
      rm -f "$PID_FILE"
      echo "----- last lines of $OUT -----"; tail -n 30 "$OUT"
      die "process exited during startup"
    fi
    if grep -qE "$fail_pattern" "$OUT" 2>/dev/null; then
      echo "----- last lines of $OUT -----"; tail -n 30 "$OUT"
      do_stop >/dev/null 2>&1
      die "startup failed"
    fi
    if grep -qE "$ok_pattern" "$OUT" 2>/dev/null; then
      if [ "$MODE" = server ]; then
        say "started: $(grep -E 'agent listener|Netty started' "$OUT" | sed -E 's/.*: //' | tr '\n' ';' )"
      else
        say "started and connected to server"
      fi
      return 0
    fi
    sleep 1
    waited=$((waited + 1))
  done

  if [ "$MODE" = agent ] && grep -q 'Started RelayApplication' "$OUT" 2>/dev/null; then
    say "started, but NOT connected to server yet (it keeps retrying) — check: $0 $MODE logs"
    grep -E 'connection to .* failed' "$OUT" | tail -1
    return 0
  fi
  echo "----- last lines of $OUT -----"; tail -n 30 "$OUT"
  die "not ready after ${START_TIMEOUT}s (process still running, pid $pid)"
}

do_stop() {
  local pid
  pid=$(read_pid)
  if ! is_running; then
    rm -f "$PID_FILE"
    say "not running"
    return 0
  fi
  say "stopping (pid $pid) ..."
  kill -TERM "$pid" 2>/dev/null
  local waited=0
  while kill -0 "$pid" 2>/dev/null; do
    if [ "$waited" -ge "$STOP_TIMEOUT" ]; then
      say "did not stop within ${STOP_TIMEOUT}s, sending SIGKILL"
      kill -KILL "$pid" 2>/dev/null
      sleep 1
      break
    fi
    sleep 1
    waited=$((waited + 1))
  done
  rm -f "$PID_FILE"
  say "stopped"
}

do_status() {
  if ! is_running; then
    say "not running"
    return 3
  fi
  local pid uptime owner
  pid=$(read_pid)
  uptime=$(ps -p "$pid" -o etime= 2>/dev/null | tr -d ' ')
  owner=$(ps -p "$pid" -o user= 2>/dev/null | tr -d ' ')
  say "running (pid $pid${owner:+, user $owner}${uptime:+, uptime $uptime})"
  if [ "$MODE" = server ]; then
    local url
    url="$(http_endpoint)/api/status"
    if command -v curl >/dev/null 2>&1; then
      echo "  $url"
      echo "  $(curl -s -m 5 "$url" || echo '(no response)')"
    fi
  else
    local last
    last=$(grep -E 'connected to server|disconnected from server|connection to .* failed' "$OUT" 2>/dev/null | tail -1)
    echo "  last connection event: ${last:-(none yet)}"
  fi
  return 0
}

# Mac 本机控制台：令牌由 agent 首次启动时生成（~/.relay/console-token，600），放在地址的 # 后面，不会发给服务器端
do_console() {
  [ "$MODE" = agent ] || die "console is only available on the agent (Linux server: open /admin/ via nginx, see README)"
  is_running || die "agent is not running: $BIN_DIR/agent.sh start"
  tf=${RELAY_CONSOLE_TOKEN_FILE:-$HOME/.relay/console-token}
  [ -r "$tf" ] || die "console token not found: $tf (is the console enabled? see README)"
  token=$(tr -d ' \r\n' < "$tf")
  url="http://127.0.0.1:${RELAY_CONSOLE_PORT:-8090}/admin/#token=$token"
  if [ "$(uname -s)" = Darwin ] && [ -z "${RELAY_NO_BROWSER:-}" ]; then
    open "$url" && say "opened the console in your browser"
  else
    say "open this URL in a browser on this machine (do not share it, it contains the console token):"
    echo "  $url"
  fi
}

case "$CMD" in
  start)   do_start ;;
  stop)    do_stop ;;
  restart) refuse_root; do_stop; do_start ;;
  status)  do_status ;;
  logs)    [ -f "$OUT" ] || die "no log yet: $OUT"; tail -n "${LINES:-200}" -f "$OUT" ;;
  console) do_console ;;
esac
