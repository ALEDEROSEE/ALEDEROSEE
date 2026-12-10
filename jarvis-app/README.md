# Jarvis: alarma que te habla

App de Android que te despierta todos los días con voz al estilo Jarvis. A la hora que elijas:

1. Suena un tono de "sistema encendiendo".
2. Jarvis te saluda por tu nombre y te dice la hora y la fecha.
3. Te cuenta el **clima** de tu ciudad, tu **agenda de hoy** y los **mensajes** que llegaron mientras dormías.
4. Te dice una **frase motivacional distinta cada día**.
5. Si no tocas "Ya estoy despierto", insiste con el tono de alarma, vibración y avisos hablados.

La voz es la del motor de texto a voz del teléfono, ajustada (voz grave, ritmo pausado) para sonar a mayordomo. Es *estilo* Jarvis, no la voz del actor de las películas.

## Instalarla en el teléfono

1. Desde el teléfono, abre la página de descargas:
   **https://github.com/alederosee/alederosee/releases/tag/jarvis-latest**
2. Descarga `Jarvis.apk` y ábrela.
3. Android te pedirá permitir "instalar apps desconocidas" para el navegador o el gestor de archivos: acéptalo.
4. Si Play Protect avisa, elige **Instalar de todas formas** (la app no está en Play Store).
5. Abre Jarvis, toca la hora para elegirla, marca los días y da los permisos de la lista.
6. Toca **Probar alarma** para escuchar el informe completo ahora mismo.

Cada vez que se sube un cambio a `jarvis-app/`, GitHub Actions compila una APK nueva y reemplaza la de esa página.

## Permisos

| Permiso | Para qué |
| --- | --- |
| Notificaciones | Mostrar la alarma a pantalla completa con los botones Posponer y Ya estoy despierto. |
| Calendario | Leer tus eventos de hoy (solo lectura). Incluye Google Calendar si está sincronizado en el teléfono. |
| Acceso a notificaciones | Saber quién te escribió por WhatsApp, Telegram, Gmail, Instagram, etc. Jarvis guarda esos avisos en el teléfono hasta que suena la alarma. |
| Pantalla completa (Android 14+) | Que la alarma aparezca sobre la pantalla de bloqueo. |
| Batería sin restricciones | Que el ahorro de batería no la detenga de noche. |

**"Ajuste restringido"**: como la APK no viene de Play Store, Android 13 o superior bloquea el acceso a notificaciones la primera vez. Ve a *Ajustes > Aplicaciones > Jarvis*, abre el menú **⋮** y elige **Permitir ajustes restringidos**. Luego vuelve a activar el acceso desde la app.

### Si tu teléfono es Xiaomi, Redmi o POCO

MIUI/HyperOS cierra las apps en segundo plano. La app muestra accesos directos para:

- **Inicio automático**: actívalo para Jarvis.
- **Otros permisos**: activa *Mostrar en pantalla de bloqueo* y *Mostrar ventanas emergentes mientras se ejecuta en segundo plano*.
- **Ahorro de batería**: elige *Sin restricciones*.

Si fuerzas la detención de la app, Android borra sus alarmas: ábrela una vez y se vuelven a programar.

## La voz

- Funciona mejor con **Servicios de voz de Google** (*Speech Services by Google*). Si el teléfono no tiene voces en español, la app te ofrece instalarlas.
- En *Personalizar* puedes elegir la voz, la velocidad y el tono (más bajo = más grave), tu nombre y tu ciudad.
- Habla por el volumen de **alarma**, así que se oye aunque el volumen multimedia esté en cero. Durante la alarma lo sube al 80 % si está más bajo y luego lo devuelve a como estaba.

## Cerebro con IA (opcional)

Sin configurar nada, Jarvis arma el informe con sus propias plantillas y un repertorio de frases que recorre sin repetir.

Si pegas una clave de la API de Anthropic en la app, cada mañana **Claude** redacta el informe y una frase motivacional nueva que no repite las anteriores:

- Crea la clave en [console.anthropic.com](https://console.anthropic.com), sección *API Keys*, y pégala en *Cerebro con IA*.
- Usa el modelo Claude Opus 5.5 con el SDK oficial de Java, con esfuerzo bajo para que responda rápido.
- Tiene activado el *fallback* del lado del servidor: si el modelo declina la solicitud, la API la reintenta sola con un modelo de respaldo.
- Si Claude no responde en unos 35 segundos o hay cualquier error, Jarvis usa la plantilla propia y la alarma sigue igual. El motivo del fallo aparece en la app.
- La API se cobra por uso en tu cuenta de Anthropic.

## Privacidad

- Los ajustes, la clave y los mensajes capturados se guardan solo en el almacenamiento privado de la app.
- Los mensajes se guardan como máximo 36 horas y se borran al apagar la alarma con *Ya estoy despierto*.
- El clima se consulta a [Open-Meteo](https://open-meteo.com) con el nombre de tu ciudad (sin clave ni cuenta).
- Solo si guardas una clave de Anthropic, cada mañana se envían a Anthropic el clima, tus eventos de hoy y los mensajes recibidos (remitente y texto) para redactar el informe.

## Firma y actualizaciones

Sin configurar nada, cada build se firma con una llave de depuración nueva, así que **para actualizar hay que desinstalar la versión anterior** (y se pierden los ajustes).

Para que las actualizaciones se instalen encima, crea tu propia llave una sola vez:

```bash
keytool -genkeypair -v -keystore jarvis.keystore -alias jarvis \
  -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 jarvis.keystore > jarvis.keystore.b64   # en macOS: base64 -i jarvis.keystore
```

Luego, en el repositorio de GitHub, ve a *Settings > Secrets and variables > Actions* y crea estos secretos:

| Secreto | Valor |
| --- | --- |
| `JARVIS_KEYSTORE_BASE64` | El contenido de `jarvis.keystore.b64`. |
| `JARVIS_KEYSTORE_PASSWORD` | La contraseña que elegiste. |
| `JARVIS_KEY_ALIAS` | Opcional; por defecto `jarvis`. |

Guarda `jarvis.keystore` en un lugar seguro y **nunca lo subas al repositorio**. La primera APK firmada con tu llave también requiere desinstalar la anterior; desde ahí, las siguientes se instalan encima.

## Compilarla tú mismo

- **Android Studio**: abre la carpeta `jarvis-app/` y dale a *Run*.
- **Terminal** (JDK 17 y Android SDK): `./gradlew assembleRelease`. La APK queda en `app/build/outputs/apk/release/`.

## Cómo está hecha

Kotlin, sin librerías de AndroidX para que la APK sea liviana. Lo principal:

| Archivo | Qué hace |
| --- | --- |
| `AlarmScheduler.kt` | Programa la alarma diaria con `AlarmManager.setAlarmClock`. |
| `AlarmService.kt` | Servicio en primer plano: tono, saludo, informe, insistencia, posponer y apagar. |
| `Speaker.kt` | La voz (TextToSpeech por el canal de alarma). |
| `Briefing.kt` | Junta clima, agenda y mensajes, y arma el guion (plantilla o Claude). |
| `ClaudeWriter.kt` | Llamada opcional a la API de Claude. |
| `Weather.kt`, `CalendarSource.kt`, `Messages.kt` | Fuentes de datos: Open-Meteo, calendario y notificaciones. |
| `Phrases.kt` | Repertorio propio de frases motivacionales. |
| `MainActivity.kt`, `AlarmActivity.kt`, `Ui.kt` | Pantallas. |
