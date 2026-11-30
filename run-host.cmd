@echo off
rem Starts the AOI server for players on other computers (binds 0.0.0.0) and prints the addresses to use.
rem Usage: run-host.cmd [algo=distance|ray|all] [port=7777] [bots=300] [radius=150] [seed=42]
rem Allow inbound TCP <port> (and <port+1> for the latency view) in Windows Defender Firewall, and forward
rem them on your router for internet play. Set BUILD=0 to skip the Maven build.
setlocal
cd /d "%~dp0"
set ALGO=%~1
if "%ALGO%"=="" set ALGO=distance
set PORT=%~2
if "%PORT%"=="" set PORT=7777
set BOTS=%~3
if "%BOTS%"=="" set BOTS=300
set RADIUS=%~4
if "%RADIUS%"=="" set RADIUS=150
set SEED=%~5
if "%SEED%"=="" set SEED=42
if not "%BUILD%"=="0" (
  call mvnw-local.cmd -q -DskipTests install || exit /b 1
)
java -cp "common\target\classes;server\target\classes" aoi.server.ServerMain %BOTS% %RADIUS% %PORT% %SEED% --algo=%ALGO% --bind 0.0.0.0
