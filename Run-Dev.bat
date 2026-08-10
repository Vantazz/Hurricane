@echo off
setlocal

set JAVA="C:\Program Files\Eclipse Adoptium\jdk-21.0.8.9-hotspot\bin\java.exe"
set GAME_DIR=%USERPROFILE%\Desktop\Misc\Hurricane
set DEV_JAR=%~dp0build\hafen.jar

REM Copy freshly built JAR into the game directory (replaces the release one)
copy /y "%DEV_JAR%" "%GAME_DIR%\hafen.jar" >nul

REM Sync custom res files to the game directory.
REM Sync ALL of res\, not just customclient: gfx\ also carries custom resources
REM (sortbtn*, qlistbtn*, ...) that the client loads at startup. Syncing only
REM customclient left those stale in the game dir, and a source tree newer than
REM the installed release then died on startup with NoSuchResourceException.
xcopy /s /y /q "%~dp0res" "%GAME_DIR%\res\" >nul

echo Running from %GAME_DIR% with dev build...

pushd "%GAME_DIR%"
%JAVA% ^
  -Dsun.java2d.uiScale.enabled=false ^
  -Dsun.java2d.win.uiScaleX=1.0 ^
  -Dsun.java2d.win.uiScaleY=1.0 ^
  -Xss8m -Xms1024m -Xmx4096m ^
  --add-exports java.base/java.lang=ALL-UNNAMED ^
  --add-exports java.desktop/sun.awt=ALL-UNNAMED ^
  --add-exports java.desktop/sun.java2d=ALL-UNNAMED ^
  -DrunningThroughSteam=false ^
  -jar hafen.jar
popd

endlocal
