@echo off
rem Headless player that measures REAL latency to a host started with run-host.sh / run-host.cmd.
rem Usage: run-player.cmd <host-ip> [port=7777] [seconds=30] [label=<host>-real]
rem Env: SIM_DELAY_MS=N adds N ms SIMULATED latency each way (default 0 = real network only).
rem      PLAYER_ARGS extra NetLatencyClient args.  BUILD=0 skips the Maven build.
rem Output: bench\net-latency-summary.csv and bench\net-reveals.csv
setlocal
cd /d "%~dp0"
set HOST=%~1
if "%HOST%"=="" (
  echo usage: run-player.cmd ^<host-ip^> [port] [seconds] [label]
  exit /b 2
)
set PORT=%~2
if "%PORT%"=="" set PORT=7777
set SECS=%~3
if "%SECS%"=="" set SECS=30
set LABEL=%~4
if "%LABEL%"=="" set LABEL=%HOST%-real
if "%SIM_DELAY_MS%"=="" set SIM_DELAY_MS=0
if not "%BUILD%"=="0" (
  call mvnw-local.cmd -q -DskipTests install || exit /b 1
)
if not exist bench mkdir bench
java -cp "client\target\classes;common\target\classes" aoi.client.NetLatencyClient --host %HOST% --port %PORT% --seconds %SECS% --label %LABEL% --out-dir bench --sim-delay-ms %SIM_DELAY_MS% %PLAYER_ARGS%
