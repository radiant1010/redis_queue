@echo off
setlocal
pushd "%~dp0.."

set "MODE=%~1"
if "%MODE%"=="" set "MODE=demo"

docker info >nul 2>&1
if errorlevel 1 (
    echo [ERROR] Docker is not running. Please start Docker Desktop first.
    popd
    exit /b 1
)

if /I "%MODE%"=="test" goto test

echo [INFO] Starting Redis container...
docker compose up -d --wait
if errorlevel 1 (
    echo [ERROR] Failed to start Redis container.
    popd
    exit /b 1
)

if "%QUEUE_OPS_TOKEN%"=="" set "QUEUE_OPS_TOKEN=dev-token"
set "PROFILES=demo"
if /I "%MODE%"=="database" set "PROFILES=database,demo"

echo [INFO] Starting Spring Boot app (profiles=%PROFILES%)
echo [INFO] Dashboard: http://127.0.0.1:8080/  (token: %QUEUE_OPS_TOKEN%)
call .\gradlew.bat bootRun --args="--spring.profiles.active=%PROFILES%"
goto end

:test
echo [INFO] Running full build and Testcontainers integration tests...
call .\gradlew.bat clean build --no-daemon

:end
set "EXIT_CODE=%errorlevel%"
popd
exit /b %EXIT_CODE%
