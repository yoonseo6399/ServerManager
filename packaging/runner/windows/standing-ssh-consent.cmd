@echo off
chcp 65001 >nul
if /I "%~1"=="allow" goto allow
if /I "%~1"=="revoke" goto action
if /I "%~1"=="status" goto action
goto usage
:allow
if "%~2"=="" goto usage
"%~dp0runtime\bin\java.exe" -jar "%~dp0server-manager.jar" --runner-standing-ssh-consent=allow "--public-key-file=%~2"
exit /b %errorlevel%
:action
"%~dp0runtime\bin\java.exe" -jar "%~dp0server-manager.jar" "--runner-standing-ssh-consent=%~1"
exit /b %errorlevel%
:usage
echo Usage: standing-ssh-consent.cmd allow public-key.pub ^| revoke ^| status
exit /b 2
