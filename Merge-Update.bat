@echo off
setlocal

set GAME_DIR=%USERPROFILE%\Desktop\Misc\Hurricane
set DEV_JAR=%~dp0build\hafen.jar

echo [1/5] Fetching upstream changes...
git fetch origin master
if errorlevel 1 ( echo Failed to fetch & exit /b 1 )

echo [2/5] Merging into master...
git checkout master
git merge origin/master
if errorlevel 1 (
    echo Merge conflicts in master - resolve them, then re-run this script.
    exit /b 1
)

echo [3/5] Rebasing UI changes onto updated master...
git checkout ui-mods
git rebase master
if errorlevel 1 (
    echo.
    echo ============================================================
    echo  CONFLICT - Your UI changes conflict with the upstream update
    echo  Open the conflicted files, resolve the conflicts, then run:
    echo    git add ^<conflicted-file^>
    echo    git rebase --continue
    echo  Then run Build-Dev.bat to rebuild.
    echo ============================================================
    exit /b 1
)

echo [4/5] Rebase successful. Building...
call "%~dp0Build-Dev.bat"
if errorlevel 1 ( echo Build failed & exit /b 1 )

echo [5/5] Deploying to game folder...
if exist "%GAME_DIR%\hitboxes.db" (
    echo Deleting stale hitboxes.db...
    del /f /q "%GAME_DIR%\hitboxes.db"
)
copy /y "%DEV_JAR%" "%GAME_DIR%\hafen.jar" >nul
xcopy /s /y /q "%~dp0res\customclient" "%GAME_DIR%\res\customclient\" >nul

echo.
echo Done. UI changes are on top of the latest upstream.
endlocal
