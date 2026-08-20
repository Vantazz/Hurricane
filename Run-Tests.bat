@echo off
setlocal

REM Runs the checks in src/haven/checks against whatever Build-Dev.bat last
REM produced. No JUnit, nothing to fetch: they are plain mains.
REM
REM Build first if you have edited anything -- this deliberately does NOT
REM rebuild, so that "the checks pass" always refers to the jar you are about
REM to play with rather than to a fresh compile of something else.

set JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-21.0.8.9-hotspot
set JAVA="%JAVA_HOME%\bin\java.exe"
set CLASSES=%~dp0build\classes

if not exist "%CLASSES%\haven\checks\Check.class" (
    echo Checks are not built. Run Build-Dev.bat first.
    exit /b 1
)

%JAVA% -cp "%CLASSES%;%~dp0build\classes-lib" haven.checks.Check
if errorlevel 1 (
    echo.
    echo CHECKS FAILED
    exit /b 1
)
endlocal
