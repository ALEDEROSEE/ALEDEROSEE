@echo off
setlocal EnableExtensions DisableDelayedExpansion
title Instalar Jarvis completa
rem ---------------------------------------------------------------------------
rem  Instala Jarvis-completa.apk (la version que lee tus mensajes) en tu
rem  telefono Android conectado por USB. Descarga solo lo que necesita:
rem   - las herramientas oficiales de Android (adb), desde dl.google.com
rem   - la ultima Jarvis-completa.apk, desde GitHub
rem  Se guardan en %LOCALAPPDATA%\JarvisInstalador. No cambia nada mas en tu PC.
rem ---------------------------------------------------------------------------

set "PKG=com.alederosee.jarvis"
set "LISTENER=com.alederosee.jarvis/com.alederosee.jarvis.MessageListener"
set "APK_URL=https://github.com/ALEDEROSEE/ALEDEROSEE/releases/download/jarvis-latest/Jarvis-completa.apk"
set "TOOLS_URL=https://dl.google.com/android/repository/platform-tools-latest-windows.zip"
set "WORK=%LOCALAPPDATA%\JarvisInstalador"
if "%LOCALAPPDATA%"=="" set "WORK=%TEMP%\JarvisInstalador"
if not exist "%WORK%" mkdir "%WORK%"
cd /d "%WORK%" || goto :fallo_carpeta

echo.
echo  ==========================================================
echo     JARVIS - instalar la version completa (lee mensajes)
echo  ==========================================================
echo.
echo  Antes de seguir, en tu telefono:
echo   1. Ajustes ^> Acerca del telefono: toca 7 veces "Numero de
echo      compilacion" (en Xiaomi: "Version de MIUI" o "Version del SO")
echo      hasta que diga que ya eres desarrollador.
echo   2. Ajustes ^> Opciones de desarrollador (en Xiaomi: Ajustes
echo      adicionales ^> Opciones de desarrollador): activa
echo      "Depuracion USB". En Xiaomi activa tambien "Instalar via USB".
echo   3. Conecta el telefono a la PC con el cable USB.
echo.
pause

rem ------------------------------------------------------------ 1. adb
if exist "platform-tools\adb.exe" (
    echo  [1/4] Herramientas de Android: ya estaban descargadas.
) else (
    echo  [1/4] Descargando las herramientas de Android ^(unos 7 MB^)...
    call :descargar "%TOOLS_URL%" "platform-tools.zip" || goto :fallo_descarga
    echo        Descomprimiendo...
    powershell -NoProfile -ExecutionPolicy Bypass -Command "Expand-Archive -Force -LiteralPath 'platform-tools.zip' -DestinationPath '.'" >nul 2>&1
    if not exist "platform-tools\adb.exe" tar -xf "platform-tools.zip" >nul 2>&1
    del /q "platform-tools.zip" >nul 2>&1
    if not exist "platform-tools\adb.exe" goto :fallo_descarga
)
set "ADB=platform-tools\adb.exe"

rem ------------------------------------------------------------ 2. APK
echo  [2/4] Descargando la ultima Jarvis-completa.apk...
call :descargar "%APK_URL%" "Jarvis-completa.apk.part"
if errorlevel 1 (
    del /q "Jarvis-completa.apk.part" >nul 2>&1
    if exist "%~dp0Jarvis-completa.apk" (
        echo        No pude descargarla: uso la Jarvis-completa.apk que esta junto a este archivo.
        copy /y "%~dp0Jarvis-completa.apk" "Jarvis-completa.apk" >nul
    ) else if exist "Jarvis-completa.apk" (
        echo        No pude descargarla: uso la que descargue la vez anterior.
    ) else (
        goto :fallo_descarga
    )
) else (
    move /y "Jarvis-completa.apk.part" "Jarvis-completa.apk" >nul
)

rem ------------------------------------------------------------ 3. Telefono
echo  [3/4] Buscando tu telefono...
"%ADB%" start-server >nul 2>&1

:buscar
set "ESTADO="
set "CUANTOS=0"
for /f "skip=1 tokens=1,2" %%a in ('platform-tools\adb.exe devices') do (
    if "%%b"=="device" (
        set "ESTADO=listo"
        set /a CUANTOS+=1
    )
    if "%%b"=="unauthorized" if not defined ESTADO set "ESTADO=sin_permiso"
    if "%%b"=="offline" if not defined ESTADO set "ESTADO=desconectado"
)
if "%ESTADO%"=="listo" goto :hay_telefono
echo.
if "%ESTADO%"=="sin_permiso" (
    echo  Tu telefono esta conectado, pero falta tu permiso:
    echo  desbloquealo y en el aviso "Permitir depuracion USB?" marca
    echo  "Permitir siempre desde este ordenador" y toca "Permitir".
) else if "%ESTADO%"=="desconectado" (
    echo  El telefono no responde: desconecta el cable y vuelve a conectarlo.
) else (
    echo  No encuentro ningun telefono. Revisa:
    echo   - que "Depuracion USB" este activada ^(pasos 1 y 2 de arriba^);
    echo   - que el cable sirva para datos ^(algunos solo cargan^): prueba otro
    echo     cable u otro puerto USB;
    echo   - en el telefono, al conectar, elige "Transferencia de archivos";
    echo   - si aparece "Permitir depuracion USB?", toca "Permitir".
)
echo.
choice /c RS /n /m "  Pulsa R para reintentar o S para salir: "
if errorlevel 2 goto :salir
"%ADB%" kill-server >nul 2>&1
"%ADB%" start-server >nul 2>&1
goto :buscar

:hay_telefono
if %CUANTOS% GTR 1 (
    echo  Hay mas de un telefono o emulador conectado: deja solo el tuyo.
    choice /c RS /n /m "  Pulsa R para reintentar o S para salir: "
    if errorlevel 2 goto :salir
    goto :buscar
)
for /f "delims=" %%m in ('platform-tools\adb.exe shell getprop ro.product.model 2^>nul') do set "MODELO=%%m"
echo        Encontre tu telefono: %MODELO%

rem ------------------------------------------------------------ 4. Instalar
:instalar
echo  [4/4] Instalando Jarvis completa... Si el telefono pregunta algo
echo        ^("Instalar via USB", Play Protect^), toca Instalar o Permitir.
"%ADB%" install -r "Jarvis-completa.apk" > instalacion.log 2>&1
findstr /c:"Success" instalacion.log >nul && goto :instalada

echo.
type instalacion.log
echo.
findstr /c:"INSTALL_FAILED_UPDATE_INCOMPATIBLE" /c:"signatures do not match" instalacion.log >nul && goto :otra_firma
findstr /c:"INSTALL_FAILED_USER_RESTRICTED" instalacion.log >nul && (
    echo  El telefono no dejo instalar por USB. En Xiaomi activa "Instalar via USB"
    echo  en Opciones de desarrollador ^(pide iniciar sesion con tu cuenta Mi y a
    echo  veces tener SIM^). Luego vuelve a intentar y acepta el aviso en el telefono.
    goto :reintentar
)
findstr /c:"INSTALL_FAILED_VERIFICATION_FAILURE" /c:"INSTALL_FAILED_ABORTED" instalacion.log >nul && (
    echo  La instalacion se cancelo en el telefono. Vuelve a intentar y, si aparece
    echo  Play Protect, toca "Mas detalles" ^> "Instalar de todos modos".
    goto :reintentar
)
findstr /c:"INSUFFICIENT_STORAGE" instalacion.log >nul && (
    echo  No hay espacio en el telefono: libera unos 60 MB y vuelve a intentar.
    goto :reintentar
)
echo  No se pudo instalar. Arriba esta el motivo que dio el telefono.

:reintentar
choice /c RS /n /m "  Pulsa R para reintentar o S para salir: "
if errorlevel 2 goto :salir
goto :buscar

:otra_firma
echo  La Jarvis que tienes en el telefono se instalo con otra firma, asi que hay
echo  que desinstalarla primero. Se pierden tus ajustes de Jarvis ^(hora, voz,
echo  claves^): luego los vuelves a poner.
choice /c SN /n /m "  Desinstalo la anterior e instalo la nueva? [S/N]: "
if errorlevel 2 goto :salir
"%ADB%" uninstall %PKG%
goto :instalar

:instalada
echo.
echo  Listo: Jarvis completa quedo instalada.
echo.
echo  Puedo darle ahora mismo los permisos para que funcione completa:
echo   - leer tus notificaciones ^(para contarte quien te escribio^),
echo   - leer tu calendario y mostrar notificaciones,
echo   - bateria sin restricciones ^(para que la alarma suene de noche^).
choice /c SN /n /m "  Le doy esos permisos? [S/N]: "
if errorlevel 2 goto :abrir
"%ADB%" shell cmd notification allow_listener %LISTENER% >nul 2>&1
"%ADB%" shell pm grant %PKG% android.permission.READ_CALENDAR >nul 2>&1
"%ADB%" shell pm grant %PKG% android.permission.POST_NOTIFICATIONS >nul 2>&1
"%ADB%" shell dumpsys deviceidle whitelist +%PKG% >nul 2>&1
echo        Hecho. Si alguno no se pudo, la app te dira cual falta en "Permisos".

:abrir
"%ADB%" shell monkey -p %PKG% -c android.intent.category.LAUNCHER 1 >nul 2>&1
echo.
echo  Abri Jarvis en tu telefono. Revisa la tarjeta "Permisos" y la guia de
echo  "Primeros pasos". Ya puedes desconectar el cable.
echo  Para actualizar Jarvis completa mas adelante, vuelve a abrir este archivo.
"%ADB%" kill-server >nul 2>&1
echo.
pause
exit /b 0

:salir
"%ADB%" kill-server >nul 2>&1
echo  Saliste sin terminar. Puedes volver a abrir este archivo cuando quieras.
pause
exit /b 1

:fallo_descarga
echo.
echo  No pude descargar lo necesario. Revisa tu conexion a internet y vuelve
echo  a abrir este archivo.
pause
exit /b 1

:fallo_carpeta
echo  No pude crear la carpeta %WORK%.
pause
exit /b 1

rem ------------------------------------------------------------ descargar URL ARCHIVO
:descargar
curl.exe -fsSL --retry 2 -o "%~2" "%~1" >nul 2>&1 && exit /b 0
powershell -NoProfile -ExecutionPolicy Bypass -Command "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; Invoke-WebRequest -UseBasicParsing -Uri '%~1' -OutFile '%~2'" >nul 2>&1 && exit /b 0
exit /b 1
