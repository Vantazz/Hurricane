@echo off
setlocal
set "SESSION_JAR=.hurricane-run-%RANDOM%-%RANDOM%.jar"
pushd "%~dp0"
set "SOURCE_JAR=hafen.jar"
if exist "hafen-update.jar" set "SOURCE_JAR=hafen-update.jar"
copy /b /y "%SOURCE_JAR%" "%SESSION_JAR%" >nul
java -Dsun.java2d.uiScale.enabled=false -Dsun.java2d.win.uiScaleX=1.0 -Dsun.java2d.win.uiScaleY=1.0 -Xss8m -Xms1024m -Xmx4096m --add-exports java.base/java.lang=ALL-UNNAMED --add-exports java.desktop/sun.awt=ALL-UNNAMED --add-exports java.desktop/sun.java2d=ALL-UNNAMED -DrunningThroughSteam=false -jar "%SESSION_JAR%"
del /q "%SESSION_JAR%" >nul 2>&1
if exist "hafen-update.jar" (
  copy /b /y "hafen-update.jar" "hafen.jar" >nul 2>&1
  if not errorlevel 1 del /q "hafen-update.jar" >nul 2>&1
)
popd
endlocal
