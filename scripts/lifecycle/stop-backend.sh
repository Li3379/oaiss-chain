#!/usr/bin/env bash
# OAISS CHAIN - 后端停止脚本
# 停止监听指定端口（默认 8080）的 Java 进程

set -euo pipefail

PORT=8080
while [[ $# -gt 0 ]]; do
  case "$1" in
    --port)
      if [[ $# -lt 2 ]]; then
        echo "缺少 --port 端口值"
        exit 1
      fi
      PORT="$2"
      shift 2
      ;;
    *)
      shift
      ;;
  esac
done

stopped=false

if command -v lsof >/dev/null 2>&1; then
  pids=$(lsof -ti "tcp:${PORT}" -sTCP:LISTEN 2>/dev/null || true)
  if [[ -n "${pids}" ]]; then
    for pid in $pids; do
      cmd=$(ps -p "$pid" -o comm= 2>/dev/null || true)
      if [[ "$cmd" == *java* ]]; then
        echo "[STOP] Stopping backend process $pid on port ${PORT}"
        kill "$pid" 2>/dev/null || true
        stopped=true
      fi
    done
  fi
fi

if [[ "$stopped" == false ]] && command -v netstat >/dev/null 2>&1; then
  pids=$(netstat -ano 2>/dev/null | grep ":${PORT}" | grep "LISTEN" | awk '{print $NF}' | sort -u || true)
  if [[ -n "${pids}" ]]; then
    for pid in $pids; do
      [[ -z "$pid" || "$pid" == "0" ]] && continue
      echo "[STOP] Stopping backend process $pid"
      if command -v taskkill >/dev/null 2>&1; then
        taskkill //F //PID "$pid" >/dev/null 2>&1 || true
      else
        kill "$pid" 2>/dev/null || true
      fi
      stopped=true
    done
  fi
fi

# Fallback: Windows tasklist (for WSL where lsof/netstat can't see Windows processes)
if [[ "$stopped" == false ]] && command -v tasklist.exe >/dev/null 2>&1; then
  # Use PowerShell CIM query to find Java processes with oaiss-chain in command line (replaces deprecated wmic)
  pids=$(powershell.exe -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" -ErrorAction SilentlyContinue | Where-Object { \$_.CommandLine -like '*oaiss-chain*' } | Select-Object -ExpandProperty ProcessId" 2>/dev/null | grep -oE '[0-9]+' || true)
  if [[ -z "${pids}" ]]; then
    # Broader fallback: find Java processes on port via netstat from Windows
    pids=$(cmd.exe /c "netstat -ano | findstr :${PORT} | findstr LISTENING" 2>/dev/null | awk '{print $NF}' | sort -u || true)
  fi
  if [[ -n "${pids}" ]]; then
    for pid in $pids; do
      [[ -z "$pid" || "$pid" == "0" ]] && continue
      # Verify it's a Java process before killing
      pname=$(tasklist.exe //FI "PID eq $pid" //FO CSV 2>/dev/null | grep -i java || true)
      if [[ -n "$pname" ]]; then
        echo "[STOP] Stopping Java process $pid via taskkill"
        taskkill.exe //F //PID "$pid" >/dev/null 2>&1 || true
        stopped=true
      fi
    done
  fi
fi

if [[ "$stopped" == false ]]; then
  echo "[STOP] No backend process is listening on :${PORT}"
  exit 0
fi

echo "[STOP] Backend stop command completed"
