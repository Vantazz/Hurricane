@echo off
setlocal

REM Copies the dev build into the game folder -- but refuses while the client
REM is running.
REM
REM Why the guard: the JVM reads classes out of hafen.jar lazily, for as long
REM as it is running. Replacing the jar underneath it does not "update" the
REM running client; it makes every class not yet loaded fail with
REM NoClassDefFoundError. That looks exactly like a broken build -- classes
REM plainly present in the jar reported as missing -- and it has already sent
REM one debugging session chasing a packaging bug that did not exist.

set GAME_DIR=%USERPROFILE%\Desktop\Misc\Hurricane
set DEV_JAR=%~dp0build\hafen.jar

if not exist "%DEV_JAR%" ( echo No build at %DEV_JAR% - run Build-Dev.bat first & exit /b 1 )
if not exist "%GAME_DIR%" ( echo Game folder %GAME_DIR% not found & exit /b 1 )

tasklist /fi "imagename eq java.exe" 2>nul | find /i "java.exe" >nul
if not errorlevel 1 (
    echo.
    echo  A java.exe is running - close the client before deploying.
    echo  Overwriting the jar under a live client breaks it in a way that
    echo  looks like a bad build. Nothing has been copied.
    echo.
    exit /b 1
)

if exist "%GAME_DIR%\hafen.jar" copy /y "%GAME_DIR%\hafen.jar" "%GAME_DIR%\hafen.jar.bak" >nul
if exist "%GAME_DIR%\hitboxes.db" (
    echo Deleting stale hitboxes.db...
    del /f /q "%GAME_DIR%\hitboxes.db"
)
copy /y "%DEV_JAR%" "%GAME_DIR%\hafen.jar" >nul
xcopy /s /y /q "%~dp0res\customclient" "%GAME_DIR%\res\customclient\" >nul

echo Deployed to %GAME_DIR%.
endlocal
