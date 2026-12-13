@echo off
rem Starts Prism: gateway on :8080 + mock providers alpha :9001 and beta :9002.
rem Frontend: in another window run   cd frontend   then   npm run dev   (npm install the first time).
rem Keep this file with Windows (CRLF) line endings, or cmd misreads it.
setlocal
cd /d "%~dp0"
title Prism gateway

if not exist "%JAVA_HOME%\bin\java.exe" (
  echo [Prism] JAVA_HOME does not point to a JDK: "%JAVA_HOME%"
  echo [Prism] Install Java 21, set JAVA_HOME to its folder, then open a NEW window and try again.
  echo [Prism] On this PC: C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot
  pause
  exit /b 1
)

for %%P in (8080 9001 9002) do (
  netstat -ano | findstr /r /c:":%%P  *[^ ]*  *LISTENING" >nul && (
    echo [Prism] Port %%P is already in use: Prism is probably already running
    echo [Prism] in IntelliJ or another window. Stop it there first, then run this again.
    pause
    exit /b 1
  )
)

echo [Prism] Starting the gateway on http://localhost:8080 ...
call "%~dp0mvnw.cmd" spring-boot:run
exit /b %ERRORLEVEL%
