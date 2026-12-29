@echo off
title PriNova AI Chatbot Server
cd /d "%~dp0"

if not exist out mkdir out

echo Compiling PriNova web backend...
javac -d out src\OllamaService.java src\PriNovaServer.java
if errorlevel 1 (
    echo.
    echo [ERROR] Compilation failed. Make sure JDK is installed.
    pause
    exit /b 1
)

echo.
echo Starting PriNova web server...
echo Open http://localhost:8080 in your browser.
echo.
java -cp out PriNovaServer
pause
