#!/usr/bin/env bash
#
# relay mTLS 证书生成脚本（openssl + keytool）。详细说明见 docs/mtls.md
#
#   首次生成（CA + server + agent）：
#     ./scripts/gen-certs.sh init <server主机名或IP> [更多主机名/IP...]
#     例：./scripts/gen-certs.sh init relay.linux.company.com 10.1.2.3
#
#   续期（沿用已有 CA，两端 truststore 不用换）：
#     ./scripts/gen-certs.sh renew-server <server主机名或IP> [...]
#     ./scripts/gen-certs.sh renew-agent
#
# 环境变量（可选）：
#   OUT_DIR=./certs          输出目录
#   CA_DAYS=3650             CA 有效期
#   LEAF_DAYS=730            server/agent 证书有效期
#   SERVER_CN=relay-server   需与 agent 配置 relay.agent.expected-server-cn 一致
#   AGENT_CN=relay-agent     需与 server 配置 relay.server.agent-listener.allowed-cn 一致
#
set -euo pipefail
# Git Bash (Windows) 会把 "/CN=..." 当成路径改写，这里关掉；macOS/Linux 上无影响
export MSYS_NO_PATHCONV=1

OUT_DIR=${OUT_DIR:-./certs}
CA_DAYS=${CA_DAYS:-3650}
LEAF_DAYS=${LEAF_DAYS:-730}
SERVER_CN=${SERVER_CN:-relay-server}
AGENT_CN=${AGENT_CN:-relay-agent}

die() { echo "ERROR: $*" >&2; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || die "'$1' not found in PATH"; }
need openssl
need keytool

CA_DIR="$OUT_DIR/ca"
SERVER_DIR="$OUT_DIR/server"
AGENT_DIR="$OUT_DIR/agent"
PASS_FILE="$OUT_DIR/passwords.env"

randpass() { openssl rand -hex 16; }

load_or_create_passwords() {
  if [[ -f "$PASS_FILE" ]]; then
    # shellcheck disable=SC1090
    source "$PASS_FILE"
  fi
  SERVER_P12_PASSWORD=${SERVER_P12_PASSWORD:-$(randpass)}
  AGENT_P12_PASSWORD=${AGENT_P12_PASSWORD:-$(randpass)}
  TRUSTSTORE_PASSWORD=${TRUSTSTORE_PASSWORD:-$(randpass)}
  umask 077
  cat > "$PASS_FILE" <<EOF
# relay keystore 密码。把对应的值填进 server.yml / agent.yml（建议用环境变量），然后从这里删除或妥善保管。
SERVER_P12_PASSWORD=$SERVER_P12_PASSWORD
AGENT_P12_PASSWORD=$AGENT_P12_PASSWORD
TRUSTSTORE_PASSWORD=$TRUSTSTORE_PASSWORD
EOF
  umask 022
}

# 1) 自建 CA：只用来签发 relay 的两张证书，私钥离线保管
create_ca() {
  [[ -f "$CA_DIR/ca.key" ]] && die "CA already exists at $CA_DIR (use renew-server / renew-agent, or delete $OUT_DIR to start over)"
  mkdir -p "$CA_DIR"
  echo "==> creating private CA ($CA_DAYS days)"
  openssl req -x509 -new -sha256 -days "$CA_DAYS" -nodes \
    -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
    -keyout "$CA_DIR/ca.key" -out "$CA_DIR/ca.crt" \
    -subj "/CN=Relay Private CA" \
    -addext "basicConstraints=critical,CA:TRUE,pathlen:0" \
    -addext "keyUsage=critical,keyCertSign,cRLSign" \
    -addext "subjectKeyIdentifier=hash"
  chmod 600 "$CA_DIR/ca.key"
}

# 2) truststore：只包含这个 CA。两端各放一份
create_truststore() {
  echo "==> creating truststore.p12 (contains only the private CA)"
  for dir in "$SERVER_DIR" "$AGENT_DIR"; do
    mkdir -p "$dir"
    rm -f "$dir/truststore.p12"
    keytool -importcert -noprompt -alias relay-ca -file "$CA_DIR/ca.crt" \
      -keystore "$dir/truststore.p12" -storetype PKCS12 -storepass "$TRUSTSTORE_PASSWORD" >/dev/null 2>&1 \
      || die "keytool failed to create $dir/truststore.p12"
  done
}

# 签发一张叶子证书并打包成 PKCS12
#   $1 名称(server|agent)  $2 CN  $3 extendedKeyUsage  $4 SAN（可空）  $5 输出目录  $6 p12 密码
issue_leaf() {
  local name=$1 cn=$2 eku=$3 san=$4 dir=$5 pass=$6
  mkdir -p "$dir"
  local work="$OUT_DIR/.work-$name"
  rm -rf "$work"; mkdir -p "$work"; chmod 700 "$work"
  {
    echo "basicConstraints=critical,CA:FALSE"
    echo "keyUsage=critical,digitalSignature"
    echo "extendedKeyUsage=$eku"
    echo "subjectKeyIdentifier=hash"
    echo "authorityKeyIdentifier=keyid,issuer"
    [[ -n "$san" ]] && echo "subjectAltName=$san"
  } > "$work/ext.cnf"

  openssl req -new -nodes -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
    -keyout "$work/$name.key" -out "$work/$name.csr" -subj "/CN=$cn"
  openssl x509 -req -sha256 -days "$LEAF_DAYS" \
    -in "$work/$name.csr" -CA "$CA_DIR/ca.crt" -CAkey "$CA_DIR/ca.key" -CAcreateserial \
    -extfile "$work/ext.cnf" -out "$dir/$name.crt" 2>&1 | grep -v '^Certificate request self-signature ok' | grep -v '^subject=' || true
  [[ -f "$dir/$name.crt" ]] || die "signing $name certificate failed"

  openssl verify -CAfile "$CA_DIR/ca.crt" "$dir/$name.crt" >/dev/null || die "verification of $name.crt failed"

  rm -f "$dir/$name.p12"
  openssl pkcs12 -export -name "$name" \
    -inkey "$work/$name.key" -in "$dir/$name.crt" -certfile "$CA_DIR/ca.crt" \
    -out "$dir/$name.p12" -passout "pass:$pass"
  chmod 600 "$dir/$name.p12"
  rm -rf "$work"   # 私钥只存在于 p12 里
}

build_san() {
  [[ $# -ge 1 ]] || die "need at least one server hostname or IP (must match the host in relay.agent.server-url)"
  local parts=()
  for h in "$@"; do
    if [[ "$h" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ || "$h" == *:* ]]; then
      parts+=("IP:$h")
    else
      parts+=("DNS:$h")
    fi
  done
  local IFS=,
  echo "${parts[*]}"
}

issue_server() {
  local san; san=$(build_san "$@")
  echo "==> issuing server certificate CN=$SERVER_CN SAN=$san ($LEAF_DAYS days)"
  issue_leaf server "$SERVER_CN" serverAuth "$san" "$SERVER_DIR" "$SERVER_P12_PASSWORD"
}

issue_agent() {
  echo "==> issuing agent certificate CN=$AGENT_CN ($LEAF_DAYS days)"
  issue_leaf agent "$AGENT_CN" clientAuth "" "$AGENT_DIR" "$AGENT_P12_PASSWORD"
}

summary() {
  echo
  echo "Done. Files:"
  find "$OUT_DIR" -type f | sort | sed 's/^/  /'
  echo
  echo "Copy to Linux (server):  $SERVER_DIR/server.p12  $SERVER_DIR/truststore.p12"
  echo "Copy to Mac   (agent):   $AGENT_DIR/agent.p12    $AGENT_DIR/truststore.p12"
  echo "Keep offline:            $CA_DIR/ca.key  (needed only to renew certificates)"
  echo "Passwords:               $PASS_FILE"
  for f in "$SERVER_DIR/server.crt" "$AGENT_DIR/agent.crt"; do
    [[ -f "$f" ]] && echo "  $(basename "$f"): $(openssl x509 -in "$f" -noout -subject -enddate | tr '\n' ' ')"
  done
}

cmd=${1:-}
shift || true
case "$cmd" in
  init)
    [[ $# -ge 1 ]] || die "usage: $0 init <server-host-or-ip> [...]"
    mkdir -p "$OUT_DIR"
    load_or_create_passwords
    create_ca
    create_truststore
    issue_server "$@"
    issue_agent
    summary
    ;;
  renew-server)
    [[ -f "$CA_DIR/ca.key" ]] || die "CA not found in $CA_DIR"
    load_or_create_passwords
    issue_server "$@"
    summary
    ;;
  renew-agent)
    [[ -f "$CA_DIR/ca.key" ]] || die "CA not found in $CA_DIR"
    load_or_create_passwords
    issue_agent
    summary
    ;;
  *)
    sed -n '3,20p' "$0"
    exit 2
    ;;
esac
