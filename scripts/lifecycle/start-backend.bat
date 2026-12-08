@echo off
chcp 65001 >nul 2>&1
setlocal enabledelayedexpansion

:: =============================================
:: OAISS CHAIN - Windows backend start script
:: Usage: scripts\start-backend.bat [options]
::   --with-fabric    use local,fabric profiles (default: auto-detect peer :7051)
::   --no-fabric      force mock chain even if Fabric is running
::   --port <port>    override server.port for side-by-side verification
::   --no-captcha     disable login captcha
:: =============================================

for %%I in ("%~dp0..\..") do set "PROJECT_ROOT=%%~fI"
cd /d "%PROJECT_ROOT%"

set "WITH_FABRIC=false"
set "FORCE_MOCK=false"
set "SERVER_PORT="
set "NO_CAPTCHA=false"

:parse_args
if "%~1"=="" goto :args_done
if "%~1"=="--with-fabric" ( set "WITH_FABRIC=true" & shift & goto :parse_args )
if "%~1"=="--no-fabric" ( set "FORCE_MOCK=true" & shift & goto :parse_args )
if "%~1"=="--no-captcha" ( set "NO_CAPTCHA=true" & shift & goto :parse_args )
if "%~1"=="--port" (
    if "%~2"=="" (
        echo [ERROR] Missing value for --port
        exit /b 1
    )
    set "SERVER_PORT=%~2"
    shift
    shift
    goto :parse_args
)
echo [ERROR] Unknown argument: %~1
exit /b 1

:args_done

rem ---------------------------------------------------------------
rem Auto-detect Fabric instead of relying on remembering --with-fabric.
rem
rem Incident 2026-12-02: Fabric was running (55 blocks, 12 reports genuinely
rem on chain) but the backend was started without --with-fabric, so Spring
rem wired MockBlockchainService (annotated @Profile("!fabric")). The mock
rem keeps no ledger, so reconciliation reported all 12 reports as
rem MISSING_ON_CHAIN -- the user saw "chain is broken, data does not match"
rem while the data actually matched perfectly. The backend was reading the
rem wrong place.
rem
rem Both processes were healthy, no page errors, all numbers self-consistent;
rem only reading chain facts back exposes it. So the decision is based on a
rem fact (is peer :7051 listening?) rather than on a flag someone must recall.
rem
rem Explicit --with-fabric / --no-fabric still override auto-detection.
rem
rem NOTE: keep this file ASCII-only in comments. cmd parses the whole batch
rem with the *initial* code page, so non-ASCII comment lines break parsing
rem before `chcp 65001` takes effect (observed: 'XXX' is not recognized).
rem ---------------------------------------------------------------
if "%WITH_FABRIC%"=="false" if "%FORCE_MOCK%"=="false" (
    for /f "tokens=5" %%p in ('netstat -ano ^| findstr ":7051" ^| findstr "LISTENING"') do (
        if not defined FABRIC_AUTODETECTED (
            set "FABRIC_AUTODETECTED=true"
            set "WITH_FABRIC=true"
        )
    )
)

if exist "%PROJECT_ROOT%\.env" (
    for /f "usebackq tokens=1,* delims==" %%a in ("%PROJECT_ROOT%\.env") do (
        set "line=%%a"
        if not "!line!"=="" if not "!line:~0,1!"=="#" (
            set "%%a=%%b"
        )
    )
)

if "%WITH_FABRIC%"=="true" (
    set "SPRING_PROFILES_ACTIVE=local,fabric"
    set "SPRING_ARGS=-Dspring-boot.run.profiles=local,fabric"
) else (
    set "SPRING_PROFILES_ACTIVE=local"
    set "SPRING_ARGS=-Dspring-boot.run.profiles=local"
    if not defined OAISS_ALLOW_MOCK_CHAIN set "OAISS_ALLOW_MOCK_CHAIN=true"
)

if not "%SERVER_PORT%"=="" (
    set "SPRING_ARGS=%SPRING_ARGS% -Dspring-boot.run.arguments=--server.port=%SERVER_PORT%"
)

if "%NO_CAPTCHA%"=="true" (
    set "SECURITY_CAPTCHA_ENABLED=false"
    set "SPRING_ARGS=%SPRING_ARGS% -Dapp.security.captcha.enabled=false"
)

rem ML_SERVICE_SECRET needs no -D flag: the .env loop above already exported it
rem as an environment variable of this process, and the app forked by
rem `mvn spring-boot:run` inherits it, so ${ML_SERVICE_SECRET:default} resolves.
rem
rem Two traps proven on 2026-12-02:
rem   1) %VAR% inside the same for/if block that sets VAR is always empty -> use !VAR!.
rem   2) A bare -D only reaches Maven's own JVM, never the forked application,
rem      so putting the secret there is equivalent to not setting it at all.

echo.
echo ========================================
echo  OAISS CHAIN Backend
echo  Profiles: %SPRING_PROFILES_ACTIVE%
if not "%SERVER_PORT%"=="" echo  Port: %SERVER_PORT%
if "%WITH_FABRIC%"=="true" (
    if defined FABRIC_AUTODETECTED (
        echo  Chain: FABRIC ^(auto-detected: peer :7051 is listening^)
    ) else (
        echo  Chain: FABRIC
    )
) else (
    echo  Chain: MOCK ^(no peer on :7051^) - reports already on chain will show as MISSING_ON_CHAIN
)
echo ========================================
echo.

set "PORT_TO_CHECK=8080"
if not "%SERVER_PORT%"=="" set "PORT_TO_CHECK=%SERVER_PORT%"

for /f "tokens=5" %%p in ('netstat -ano ^| findstr ":%PORT_TO_CHECK%" ^| findstr "LISTENING"') do (
    echo [WARN] Port %PORT_TO_CHECK% is already in use by PID %%p
    echo [WARN] Run scripts\stop-backend.bat first, then retry.
    endlocal
    exit /b 1
)

cd /d "%PROJECT_ROOT%\oaiss-chain-backend"
rem Must use !SPRING_ARGS!: it is assembled inside the if/else block above, so
rem %SPRING_ARGS% outside that block still reads the pre-block value (empty).
rem Consequence: profiles are lost and the backend falls back to defaults.
rem Same delayed-expansion trap as ML_SERVICE_SECRET above (2026-12-02).
call mvn spring-boot:run !SPRING_ARGS!

endlocal
