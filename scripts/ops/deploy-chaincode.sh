#!/bin/bash
# Deploy carbon-chaincode to Fabric network
# Prerequisites: Fabric network running (docker compose -f docker-compose.fabric.yml up)
# Crypto materials generated (./scripts/generate-fabric-crypto.sh)
#
# Usage: ./scripts/deploy-chaincode.sh [VERSION] [SEQUENCE]
# VERSION is a label (default 1.2); SEQUENCE must be committed+1 on upgrades.
# bootstrap-fabric.sh computes both automatically — prefer running that.

set -e

# Git Bash / MSYS rewrites leading-slash args of native docker.exe into
# "D:/Program File/Git/..." — that corrupts /opt/gopath and /var/hyperledger
# paths handed to `docker exec`. Harmless no-op on real Linux.
export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL="*"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

# Safely load .env if present
if [[ -f "$PROJECT_ROOT/.env" ]]; then
    while IFS= read -r line || [[ -n "$line" ]]; do
        line="${line%$'\r'}"
        if [[ -n "$line" && ! "$line" =~ ^[[:space:]]*# && "$line" =~ ^([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]]; then
            export "${BASH_REMATCH[1]}=${BASH_REMATCH[2]}"
        fi
    done < "$PROJECT_ROOT/.env"
fi

CC_NAME="${FABRIC_CHAINCODE_NAME:-carbon-chaincode}"
CC_VERSION="${1:-${FABRIC_CHAINCODE_VERSION:-1.3}}"
CC_SEQUENCE="${2:-}"
CC_PATH="/opt/gopath/src/github.com/oaiss/chain/chaincode"
CHANNEL_NAME="${FABRIC_CHANNEL_NAME:-mychannel}"
ORDERER_ADDRESS="orderer.example.com:7050"
ORDERER_TLS_CA="/var/hyperledger/orderer/tls/ca.crt"
PEER_ADDRESS="peer0.org1.example.com:7051"
PEER_TLS_CA="/var/hyperledger/peer/tls/ca.crt"
CLI_CONTAINER="fabric-cli"
ORG_ADMIN_MSP="/var/hyperledger/organizations/peerOrganizations/org1.example.com/users/Admin@org1.example.com/msp"

echo "=== Deploying ${CC_NAME} v${CC_VERSION} (sequence: ${CC_SEQUENCE}) ==="

if grep -qi microsoft /proc/version 2>/dev/null && command -v docker.exe >/dev/null 2>&1; then
  DOCKER_BIN="docker.exe"
elif command -v docker >/dev/null 2>&1; then
  DOCKER_BIN="docker"
elif command -v docker.exe >/dev/null 2>&1; then
  DOCKER_BIN="docker.exe"
else
  echo "ERROR: docker or docker.exe not found in PATH"
  exit 1
fi

fabric_exec() {
  "$DOCKER_BIN" exec \
    -e HTTP_PROXY= \
    -e HTTPS_PROXY= \
    -e http_proxy= \
    -e https_proxy= \
    -e ALL_PROXY= \
    -e all_proxy= \
    -e NO_PROXY=localhost,127.0.0.1,peer0.org1.example.com,orderer.example.com \
    -e no_proxy=localhost,127.0.0.1,peer0.org1.example.com,orderer.example.com \
    "$@"
}

# ── sequence 必须严格递增（2026-11-22 / Phase 22）────────────────────────────
# 本脚本的 CC_SEQUENCE 默认值是 1，且**不会**自动递增。对已提交过 seq>=1 的网络，
# 用旧序号重提会被 Fabric 以 "sequence must be strictly increasing" 拒绝——
# 但脚本后面仍会打印成功横幅，**升级静默不发生**，运维以为改了其实没改。
# 因此在打包之前先读回已提交值，发现没有递增就直接退出并给出正确命令。
# 读不到（网络未起 / 首次部署 / CLI 容器不在）时放行：首次部署本就没有已提交值。
_committed_seq=""
if _cc_out=$(
  fabric_exec -e CORE_PEER_LOCALMSPID=Org1MSP -e CORE_PEER_MSPCONFIGPATH="${ORG_ADMIN_MSP}" \
    -e CORE_PEER_ADDRESS="${PEER_ADDRESS}" -e CORE_PEER_TLS_ENABLED=true \
    -e CORE_PEER_TLS_ROOTCERT_FILE="${PEER_TLS_CA}" \
    "${CLI_CONTAINER}" peer lifecycle chaincode querycommitted \
    --channelID "${CHANNEL_NAME}" --name "${CC_NAME}" 2>/dev/null
); then
  # 不用 grep|grep|head 管道：set -e 下 head 提前关闭会让上游 grep 收 SIGPIPE 退出非 0，
  # 变量被置空，守卫就静默失效（这正是它本该防的「静默不发生」）。
  _committed_seq=$(printf '%s\n' "${_cc_out}" | sed -n 's/.*Sequence: *\([0-9][0-9]*\).*/\1/p' | sed -n '1p')
fi

if [ -z "${CC_SEQUENCE}" ]; then
  if [ -n "${_committed_seq}" ]; then
    CC_SEQUENCE=$((_committed_seq + 1))
    echo "未指定 CC_SEQUENCE，检测到已提交 sequence=${_committed_seq}，自动递增为 ${CC_SEQUENCE}"
  else
    CC_SEQUENCE=1
    echo "未指定 CC_SEQUENCE，首次部署默认使用 sequence=1"
  fi
fi

if [ -n "${_committed_seq}" ] && [ "${CC_SEQUENCE}" -le "${_committed_seq}" ] 2>/dev/null; then
  echo "ERROR: CC_SEQUENCE=${CC_SEQUENCE} 不大于网络已提交值 ${_committed_seq}。" >&2
  echo "       Fabric 会以 'sequence must be strictly increasing' 拒绝，且本脚本仍会打印成功横幅。" >&2
  echo "       正确用法：bash scripts/ops/deploy-chaincode.sh ${CC_VERSION} $((_committed_seq + 1))" >&2
  exit 3
fi
[ -n "${_committed_seq}" ] && echo "已提交 sequence=${_committed_seq} → 本次提交 ${CC_SEQUENCE}（递增检查通过）"

# Step 1: Package chaincode
echo "1. Packaging chaincode..."
fabric_exec -e CORE_PEER_LOCALMSPID=Org1MSP \
  -e CORE_PEER_MSPCONFIGPATH=${ORG_ADMIN_MSP} \
  -e CORE_PEER_ADDRESS=${PEER_ADDRESS} \
  -e CORE_PEER_TLS_ROOTCERT_FILE=${PEER_TLS_CA} \
  ${CLI_CONTAINER} \
  peer lifecycle chaincode package ${CC_NAME}.tar.gz \
  --path ${CC_PATH} \
  --lang golang \
  --label ${CC_NAME}_${CC_VERSION}

# Step 2: Install chaincode on peer (idempotent: re-installing the same
# package ID returns 500 "already successfully installed", which is benign)
echo "2. Installing chaincode on peer0..."
INSTALL_OUTPUT=$(fabric_exec -e CORE_PEER_LOCALMSPID=Org1MSP \
  -e CORE_PEER_MSPCONFIGPATH=${ORG_ADMIN_MSP} \
  -e CORE_PEER_ADDRESS=${PEER_ADDRESS} \
  -e CORE_PEER_TLS_ROOTCERT_FILE=${PEER_TLS_CA} \
  ${CLI_CONTAINER} \
  peer lifecycle chaincode install ${CC_NAME}.tar.gz 2>&1) || {
    if printf '%s' "$INSTALL_OUTPUT" | grep -qi "already successfully installed"; then
      echo "   Chaincode package already installed on peer0 (skipping)"
    else
      printf '%s\n' "$INSTALL_OUTPUT"
      echo "ERROR: chaincode install failed"
      exit 1
    fi
  }
printf '%s\n' "$INSTALL_OUTPUT" | tail -3

# Step 3: Get package ID
echo "3. Querying installed chaincode..."
QUERY_INSTALLED_OUTPUT=$(fabric_exec -e CORE_PEER_LOCALMSPID=Org1MSP \
  -e CORE_PEER_MSPCONFIGPATH=${ORG_ADMIN_MSP} \
  -e CORE_PEER_ADDRESS=${PEER_ADDRESS} \
  -e CORE_PEER_TLS_ROOTCERT_FILE=${PEER_TLS_CA} \
  ${CLI_CONTAINER} \
  peer lifecycle chaincode queryinstalled)

PACKAGE_ID=$(printf '%s\n' "$QUERY_INSTALLED_OUTPUT" | grep -o "${CC_NAME}_${CC_VERSION}:[a-f0-9]*" | head -1)
echo "Package ID: ${PACKAGE_ID}"

if [ -z "${PACKAGE_ID}" ]; then
  echo "ERROR: Could not find package ID. Check queryinstalled output."
  printf '%s\n' "$QUERY_INSTALLED_OUTPUT"
  exit 1
fi

# Step 4: Approve chaincode for org
echo "4. Approving chaincode for Org1..."
fabric_exec -e CORE_PEER_LOCALMSPID=Org1MSP \
  -e CORE_PEER_MSPCONFIGPATH=${ORG_ADMIN_MSP} \
  -e CORE_PEER_ADDRESS=${PEER_ADDRESS} \
  -e CORE_PEER_TLS_ROOTCERT_FILE=${PEER_TLS_CA} \
  ${CLI_CONTAINER} \
  peer lifecycle chaincode approveformyorg \
  --channelID ${CHANNEL_NAME} \
  --name ${CC_NAME} \
  --version ${CC_VERSION} \
  --package-id ${PACKAGE_ID} \
  --sequence ${CC_SEQUENCE} \
  --tls \
  --cafile ${ORDERER_TLS_CA} \
  --orderer ${ORDERER_ADDRESS}

# Step 5: Commit chaincode to channel
echo "5. Committing chaincode to channel..."
fabric_exec -e CORE_PEER_LOCALMSPID=Org1MSP \
  -e CORE_PEER_MSPCONFIGPATH=${ORG_ADMIN_MSP} \
  -e CORE_PEER_ADDRESS=${PEER_ADDRESS} \
  -e CORE_PEER_TLS_ROOTCERT_FILE=${PEER_TLS_CA} \
  ${CLI_CONTAINER} \
  peer lifecycle chaincode commit \
  --channelID ${CHANNEL_NAME} \
  --name ${CC_NAME} \
  --version ${CC_VERSION} \
  --sequence ${CC_SEQUENCE} \
  --tls \
  --cafile ${ORDERER_TLS_CA} \
  --orderer ${ORDERER_ADDRESS} \
  --peerAddresses ${PEER_ADDRESS} \
  --tlsRootCertFiles ${PEER_TLS_CA}

# Step 6: Verify deployment
echo "6. Verifying deployment..."
fabric_exec -e CORE_PEER_LOCALMSPID=Org1MSP \
  -e CORE_PEER_MSPCONFIGPATH=${ORG_ADMIN_MSP} \
  -e CORE_PEER_ADDRESS=${PEER_ADDRESS} \
  -e CORE_PEER_TLS_ROOTCERT_FILE=${PEER_TLS_CA} \
  ${CLI_CONTAINER} \
  peer lifecycle chaincode querycommitted \
  --channelID ${CHANNEL_NAME} \
  --name ${CC_NAME} \
  --tls \
  --cafile ${ORDERER_TLS_CA}

echo ""
echo "=== ${CC_NAME} deployed successfully ==="
echo "Chaincode: ${CC_NAME}_${CC_VERSION}"
echo "Channel:   ${CHANNEL_NAME}"
echo "Sequence:  ${CC_SEQUENCE}"
echo ""
echo "Test invocation:"
echo "docker exec ${CLI_CONTAINER} peer chaincode invoke -C ${CHANNEL_NAME} -n ${CC_NAME} -c '{\"function\":\"CreateCarbonReport\",\"Args\":[\"1\",\"test\"]}' --tls --cafile ${ORDERER_TLS_CA} --orderer ${ORDERER_ADDRESS}"
