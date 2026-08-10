@echo off
setlocal

set JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-21.0.8.9-hotspot
set JAVAC="%JAVA_HOME%\bin\javac.exe"
set JAR_CMD="%JAVA_HOME%\bin\jar.exe"
set ANT=C:\tools\ant\apache-ant-1.10.15\bin\ant.bat

set CP=lib\ext\jogl\jogl-all.jar;lib\ext\jogl\gluegen-rt.jar;lib\ext\lwjgl\lwjgl-fat.jar;lib\ext\lwjgl\lwjgl-awt.jar;lib\ext\lwjgl\lwjgl-opengl-fat.jar;lib\ext\steamworks\steamworks4j.jar;lib\jglob.jar;lib\rxjava-1.1.5.jar;lib\sqlite-jdbc-3.42.0.0.jar

echo [1/6] Cleaning build output (keeping lib/ext)...
if exist build rmdir /s /q build
mkdir build\classes

echo [2/6] Ensuring external libs are present...
call %ANT% extlib/jogl extlib/lwjgl-gl extlib/steamworks 2>nul
if errorlevel 1 ( echo Failed to fetch external libs & exit /b 1 )

echo [3/6] Seeding pre-compiled jglob classes...
pushd build\classes
%JAR_CMD% xf ..\..\lib\jglob.jar
popd

echo [4/6] Collecting source files...
dir /s /b src\*.java > build\sources.txt

echo [5/6] Compile pass 1 (ordering errors suppressed)...
%JAVAC% -proc:full -source 15 -target 15 ^
  -cp "%CP%" -d build\classes @build\sources.txt 2>nul
echo Pass 1 complete. Running pass 2 to fix any ordering issues...

echo [6/6] Compile pass 2...
%JAVAC% -proc:full -source 15 -target 15 ^
  -cp "%CP%" -d build\classes @build\sources.txt
if errorlevel 1 (
    echo BUILD FAILED - errors above
    exit /b 1
)

echo Copying resources and packaging JAR...
call %ANT% jar
if errorlevel 1 ( echo JAR packaging failed & exit /b 1 )

echo.
echo Done. Output: build\hafen.jar
endlocal
