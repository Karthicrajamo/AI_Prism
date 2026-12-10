@echo off
rem Starts Prism (gateway on :8080 + mock providers alpha :9001 and beta :9002).
rem Frontend: in another window run  cd frontend ^&^& npm install ^&^& npm run dev
cd /d "%~dp0"
call mvnw.cmd spring-boot:run
