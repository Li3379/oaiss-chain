@echo off
setlocal enabledelayedexpansion

:: =============================================
:: OAISS CHAIN - Windows start-all script
:: Usage: scripts\start-all.bat [options]
::   --with-fabric    start Fabric network too
::   --skip-frontend  skip frontend dev server
::   --skip-backend   skip backend dev server
::   --infra-only     start infra only
:: =============================================

for %%I in ("%~dp0..\..") do set "PROJECT_ROOT=%%~fI"
cd /d "%PROJECT_ROOT%"
set "SCRIPT_DIR=%~dp0"

set "WITH_FABRIC=false"
set "SKIP_FRONTEND=false"
set "SKIP_BACKEND=false"
set "INFRA_ONLY=false"

:parse_args
if "%~1"=="" goto :args_done
if "%~1"=="--with-fabric" (
    set "WITH_FABRIC=true"
    shift
    goto :parse_args
)
if "%~1"=="--skip-frontend" (
    set "SKIP_FRONTEND=true"
    shift
    goto :parse_args
)
if "%~1"=="--skip-backend" (
    set "SKIP_BACKEND=true"
    shift
    goto :parse_args
)
if "%~1"=="--infra-only" (
    set "INFRA_ONLY=true"
    shift
    goto :parse_args
)
echo [ERROR] Unknown argument: %~1
exit /b 1

:args_done

set "ENV_ARG="
if exist "%PROJECT_ROOT%\.env" (
    set "ENV_ARG=--env-file "%PROJECT_ROOT%\.env""
    for /f "usebackq tokens=1,* delims==" %%a in ("%PROJECT_ROOT%\.env") do (
        set "line=%%a"
        if not "!line!"=="" if not "!line:~0,1!"=="#" (
            set "%%a=%%b"
        )
    )
)

:: Resolve a POSIX shell for bootstrap-fabric.sh.
:: MUST be Git for Windows' bash, NOT System32\bash.exe: the latter is the WSL
:: launcher, which cannot take a Windows path and splits the script path on
:: spaces. This repo path ("OAISS CHAIN") contains a space, so the WSL route
:: used to die with `bash: "/mnt/c/.../OAISS: No such file or directory` (127).
set "FABRIC_SHELL="
for /f "delims=" %%I in ('where git.exe 2^>nul') do (
    if not defined FABRIC_SHELL call :try_fabric_shell "%%~dpI..\bin\bash.exe"
    if not defined FABRIC_SHELL call :try_fabric_shell "%%~dpI..\usr\bin\bash.exe"
    if not defined FABRIC_SHELL call :try_fabric_shell "%%~dpIbash.exe"
)
if not defined FABRIC_SHELL (
    for /f "delims=" %%I in ('where bash.exe 2^>nul') do (
        echo "%%I" | findstr /i "System32" >nul || (
            if not defined FABRIC_SHELL set "FABRIC_SHELL=%%I"
        )
    )
)
goto :fabric_shell_done

:try_fabric_shell
:: %1 = candidate path relative to git.exe's dir; ~f expands "cmd\..\bin" away.
if defined FABRIC_SHELL goto :eof
if exist "%~f1" set "FABRIC_SHELL=%~f1"
goto :eof

:fabric_shell_done

echo.
echo ========================================
echo  OAISS CHAIN Start
echo ========================================
echo.

:: ============================================================
:: 1. Infrastructure (MySQL, Redis, S3 LocalStack, ML)
:: ============================================================
echo [START] Starting infra services...
docker compose %ENV_ARG% -f "%PROJECT_ROOT%\deploy\compose\docker-compose.infra.yml" up -d
if errorlevel 1 (
    echo [ERROR] Failed to start infra services
    exit /b 1
)

echo [START] Waiting for MySQL...
set /a MYSQL_WAIT=0
:wait_mysql
docker inspect --format="{{.State.Health.Status}}" oaiss-mysql 2>nul | findstr "healthy" >nul
if not errorlevel 1 goto :mysql_ready
set /a MYSQL_WAIT+=1
if !MYSQL_WAIT! GEQ 60 (
    echo [WARN] MySQL did not become healthy within 180 seconds, continuing anyway
    goto :mysql_ready
)
ping -n 3 127.0.0.1 >nul
goto :wait_mysql
:mysql_ready
echo [START] MySQL is ready

echo [START] Waiting for Redis...
set /a REDIS_WAIT=0
:wait_redis
docker inspect --format="{{.State.Health.Status}}" oaiss-redis 2>nul | findstr "healthy" >nul
if not errorlevel 1 goto :redis_ready
set /a REDIS_WAIT+=1
if !REDIS_WAIT! GEQ 30 (
    echo [WARN] Redis did not become healthy within 90 seconds, continuing anyway
    goto :redis_ready
)
ping -n 3 127.0.0.1 >nul
goto :wait_redis
:redis_ready
echo [START] Redis is ready

echo [START] Waiting for S3 (LocalStack)...
set /a S3_WAIT=0
:wait_s3
docker inspect --format="{{.State.Health.Status}}" oaiss-s3 2>nul | findstr "healthy" >nul
if not errorlevel 1 goto :s3_ready
set /a S3_WAIT+=1
if !S3_WAIT! GEQ 60 (
    echo [WARN] S3 did not become healthy within 180 seconds, continuing anyway
    goto :s3_ready
)
ping -n 3 127.0.0.1 >nul
goto :wait_s3
:s3_ready
echo [START] S3 (LocalStack) is ready

echo [START] Waiting for ML Service...
set /a ML_WAIT=0
:wait_ml
docker inspect --format="{{.State.Health.Status}}" oaiss-ml-service 2>nul | findstr "healthy" >nul
if not errorlevel 1 goto :ml_ready
set /a ML_WAIT+=1
if !ML_WAIT! GEQ 30 (
    echo [WARN] ML Service did not become healthy within 60 seconds, continuing anyway
    goto :ml_skip
)
ping -n 3 127.0.0.1 >nul
goto :wait_ml
:ml_ready
echo [START] ML Service is ready
:ml_skip

if "%INFRA_ONLY%"=="true" (
    echo [START] Infra-only mode enabled
    goto :done
)

:: ============================================================
:: 2. Fabric network (optional)
::    NOTE: Labels MUST NOT be inside () blocks — cmd.exe breaks
::    goto-to-label inside parenthesized blocks.
:: ============================================================
if not "%WITH_FABRIC%"=="true" goto :skip_fabric

echo [START] Starting Fabric network...
docker compose %ENV_ARG% -f "%PROJECT_ROOT%\deploy\compose\docker-compose.fabric.yml" up -d
if errorlevel 1 (
    echo [WARN] Fabric start encountered stale network, retrying with --force-recreate...
    docker compose %ENV_ARG% -f "%PROJECT_ROOT%\deploy\compose\docker-compose.fabric.yml" up -d --force-recreate
    if errorlevel 1 (
        echo [ERROR] Failed to start Fabric network
        exit /b 1
    )
)

echo [START] Waiting for Fabric Orderer...
set /a ORDERER_WAIT=0
:wait_orderer
docker inspect --format="{{.State.Health.Status}}" orderer.example.com 2>nul | findstr "healthy" >nul
if not errorlevel 1 goto :orderer_ready
set /a ORDERER_WAIT+=1
if !ORDERER_WAIT! GEQ 30 (
    echo [WARN] Orderer did not become healthy within 60 seconds
    goto :orderer_ready
)
ping -n 3 127.0.0.1 >nul
goto :wait_orderer
:orderer_ready
echo [START] Orderer is ready

echo [START] Waiting for Fabric Peer...
set /a PEER_WAIT=0
:wait_peer
docker inspect --format="{{.State.Health.Status}}" peer0.org1.example.com 2>nul | findstr "healthy" >nul
if not errorlevel 1 goto :peer_ready
set /a PEER_WAIT+=1
if !PEER_WAIT! GEQ 30 (
    echo [WARN] Peer did not become healthy within 60 seconds
    goto :peer_ready
)
ping -n 3 127.0.0.1 >nul
goto :wait_peer
:peer_ready
echo [START] Peer is ready

echo [START] Waiting for Fabric CA...
set /a CA_WAIT=0
:wait_ca
docker inspect --format="{{.State.Health.Status}}" ca.org1.example.com 2>nul | findstr "healthy" >nul
if not errorlevel 1 goto :ca_ready
set /a CA_WAIT+=1
if !CA_WAIT! GEQ 30 (
    echo [WARN] Fabric CA did not become healthy within 60 seconds
    goto :ca_ready
)
ping -n 3 127.0.0.1 >nul
goto :wait_ca
:ca_ready
echo [START] Fabric CA is ready

echo [START] Waiting for Fabric CLI...
set /a CLI_WAIT=0
:wait_cli
docker inspect --format="{{.State.Status}}" fabric-cli 2>nul | findstr "running" >nul
if not errorlevel 1 goto :cli_ready
set /a CLI_WAIT+=1
if !CLI_WAIT! GEQ 30 (
    echo [WARN] Fabric CLI did not become running within 60 seconds
    goto :cli_ready
)
ping -n 3 127.0.0.1 >nul
goto :wait_cli
:cli_ready
echo [START] Fabric CLI is ready

echo [START] Bootstrapping Fabric channel and chaincode...
if not defined FABRIC_SHELL (
    echo [ERROR] Git Bash not found; it is required to run bootstrap-fabric.sh
    echo [ERROR] Install Git for Windows or run scripts\start-all.sh from Git Bash
    exit /b 1
)

if not exist "%PROJECT_ROOT%\fabric-config\crypto\organizations" (
    echo [WARN] Fabric crypto materials not found, generating crypto...
    "%FABRIC_SHELL%" "%PROJECT_ROOT%\scripts\generate-fabric-crypto.sh"
)

:: Git Bash accepts the Windows path verbatim; no wslpath translation needed.
"%FABRIC_SHELL%" "%PROJECT_ROOT%\scripts\bootstrap-fabric.sh"
if errorlevel 1 (
    echo [ERROR] Fabric bootstrap failed
    exit /b 1
)
goto :after_fabric

:skip_fabric
echo [WARN] Fabric startup skipped

:after_fabric

:: ============================================================
:: 3. Backend (Spring Boot)
:: ============================================================
if "%SKIP_BACKEND%"=="true" (
    echo [WARN] Backend startup skipped
    goto :skip_backend
)

set "BACKEND_ARGS="
if "%WITH_FABRIC%"=="true" set "BACKEND_ARGS=--with-fabric"

echo [START] Starting backend (args: %BACKEND_ARGS%)...
cd /d "%PROJECT_ROOT%"
start "OAISS Backend" cmd /c "call "%SCRIPT_DIR%start-backend.bat" %BACKEND_ARGS%"
echo [START] Backend window launched, waiting for health...

set /a BACKEND_WAIT_COUNT=0
:wait_backend
ping -n 6 127.0.0.1 >nul
curl -sf http://localhost:8080/api/v1/actuator/health >nul 2>&1
if not errorlevel 1 goto :backend_ready
curl -sf http://localhost:8080/api/v1/actuator/health/liveness >nul 2>&1
if not errorlevel 1 goto :backend_ready
set /a BACKEND_WAIT_COUNT+=1
if !BACKEND_WAIT_COUNT! GEQ 24 (
    echo [ERROR] Backend did not become healthy within 120 seconds
    echo [ERROR] Check the OAISS Backend window for error details
    exit /b 1
)
goto :wait_backend

:backend_ready
echo [START] Backend is ready

:skip_backend

:: ============================================================
:: 4. Frontend (Vue 3)
:: ============================================================
if "%SKIP_FRONTEND%"=="true" (
    echo [WARN] Frontend startup skipped
    goto :skip_frontend
)

echo [START] Starting frontend...
cd /d "%PROJECT_ROOT%\oaiss-chain-frontend"
start "OAISS Frontend" cmd /c "npm run dev"
cd /d "%PROJECT_ROOT%"
echo [START] Frontend window started

:skip_frontend

:done
echo.
echo ========================================
echo  OAISS CHAIN services started
echo    Backend:  http://localhost:8080/api/v1
echo    Frontend: http://localhost:5173
echo    ML:       http://localhost:8001
echo    S3:       http://127.0.0.1:9004 (LocalStack S3 API)
if "%WITH_FABRIC%"=="true" (
    echo    Orderer:  gRPC 127.0.0.1:7050
    echo    Peer:     gRPC 127.0.0.1:7051
)
echo ========================================
echo.
echo Use scripts\stop-all.bat to stop all services.
echo.

endlocal & exit /b 0