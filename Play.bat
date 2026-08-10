@echo off
setlocal
set "CLIENT_DIR=%~dp0"
if not exist "%CLIENT_DIR%hafen.jar" if exist "%CLIENT_DIR%bin\hafen.jar" set "CLIENT_DIR=%CLIENT_DIR%bin\"
set "SESSION_JAR=.hurricane-run-%RANDOM%-%RANDOM%.jar"
pushd "%CLIENT_DIR%"
copy /b /y "hafen.jar" "%SESSION_JAR%" >nul
"C:\Program Files (x86)\Steam\steamapps\common\Haven\jre\bin\java.exe" -Dsun.java2d.uiScale.enabled=false -Dsun.java2d.win.uiScaleX=1.0 -Dsun.java2d.win.uiScaleY=1.0 -Xss8m -Xms1024m -Xmx4096m --add-exports java.base/java.lang=ALL-UNNAMED --add-exports java.desktop/sun.awt=ALL-UNNAMED --add-exports java.desktop/sun.java2d=ALL-UNNAMED -DrunningThroughSteam=false -jar "%SESSION_JAR%"
del /q "%SESSION_JAR%" >nul 2>&1
popd
endlocal
pause
