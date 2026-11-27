@echo off
setlocal enabledelayedexpansion

:: =============================================
:: OAISS CHAIN - Windows backend stop script
:: Usage: scripts\stop-backend.bat [--port <port>]
:: Stops the Java process listening on target port (default 8080)
:: =============================================

set "TARGET_PORT=8080"
if "%~1"=="--port" (
    if not "%~2"=="" set "TARGET_PORT=%~2"
)

powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$conn = Get-NetTCPConnection -LocalPort %TARGET_PORT% -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1; " ^
  "if (-not $conn) { Write-Output '[STOP] No backend process is listening on :%TARGET_PORT%'; exit 0 } " ^
  "$proc = Get-Process -Id $conn.OwningProcess -ErrorAction SilentlyContinue; " ^
  "if (-not $proc) { Write-Output ('[STOP] Port %TARGET_PORT% is owned by PID ' + $conn.OwningProcess + ', but the process no longer exists'); exit 0 } " ^
  "if ($proc.ProcessName -ne 'java') { Write-Output ('[STOP] Port %TARGET_PORT% is owned by PID ' + $proc.Id + ' (' + $proc.ProcessName + '), not java'); exit 0 } " ^
  "Write-Output ('[STOP] Stopping backend process ' + $proc.Id + ' on port %TARGET_PORT%'); " ^
  "Stop-Process -Id $proc.Id -Force; " ^
  "Write-Output '[STOP] Backend stop command completed'"

set "EXIT_CODE=%ERRORLEVEL%"
endlocal & exit /b %EXIT_CODE%
