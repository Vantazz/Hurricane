@echo off
setlocal

set GAME_DIR=%USERPROFILE%\Desktop\Misc\Hurricane
set DEV_JAR=%~dp0build\hafen.jar

REM Why this changed (2026-08-20):
REM   The old version rebased ui-mods onto master. ui-mods contains merge
REM   commits, so the rebase either flattens them or stops on every replayed
REM   commit, and it also refused to start at all whenever anything was
REM   uncommitted -- which is most of the time. It also merged origin/master
REM   into the local master first, which is 650+ commits stale and unused.
REM   What actually works is merging origin/master straight into ui-mods,
REM   which is what the branch history has always really done.

cd /d "%~dp0"

echo [1/6] Checking for uncommitted changes...
git diff --quiet && git diff --cached --quiet
if errorlevel 1 (
    echo.
    echo  You have uncommitted changes. A merge needs a clean tree.
    echo  Commit them first:    git add -A ^&^& git commit -m "WIP"
    echo  Or shelve them:       git stash -u
    echo.
    exit /b 1
)

echo [2/6] Fetching upstream...
git fetch origin master
if errorlevel 1 ( echo Failed to fetch & exit /b 1 )

echo [3/6] Tagging a fallback point...
for /f %%i in ('git rev-parse --abbrev-ref HEAD') do set BRANCH=%%i
git tag -f pre-merge-%%DATE:/=-%% >nul 2>&1
git tag -f pre-merge-backup
echo      ...back out with: git reset --hard pre-merge-backup

echo [4/6] Merging origin/master into %BRANCH%...
git merge origin/master --no-edit
if errorlevel 1 (
    echo.
    echo ============================================================
    echo  CONFLICT - upstream touched the same lines as your changes
    echo  Conflicted files:
    git diff --name-only --diff-filter=U
    echo.
    echo  Resolve them, keeping BOTH sides, then:
    echo    git add ^<file^>
    echo    git commit
    echo  Then run Build-Dev.bat.
    echo.
    echo  To abandon the merge entirely:  git merge --abort
    echo ============================================================
    exit /b 1
)

echo [5/6] Building...
call "%~dp0Build-Dev.bat"
if errorlevel 1 ( echo Build failed - the merge is committed, fix the build & exit /b 1 )

echo [6/6] Deploying to the game folder...
if not exist "%GAME_DIR%" ( echo Game folder %GAME_DIR% not found & exit /b 1 )
if exist "%GAME_DIR%\hafen.jar" copy /y "%GAME_DIR%\hafen.jar" "%GAME_DIR%\hafen.jar.bak" >nul
if exist "%GAME_DIR%\hitboxes.db" (
    echo Deleting stale hitboxes.db...
    del /f /q "%GAME_DIR%\hitboxes.db"
)
copy /y "%DEV_JAR%" "%GAME_DIR%\hafen.jar" >nul
xcopy /s /y /q "%~dp0res\customclient" "%GAME_DIR%\res\customclient\" >nul

echo.
echo Done. Your changes are on top of the latest upstream, built and deployed.
endlocal
