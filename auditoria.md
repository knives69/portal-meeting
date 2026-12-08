# Auditoría — Portal Meeting (`dev.portal.meeting`)

| Ronda | Versión | Commit | APK (dex sha256) | Resultado |
|---|---|---|---|---|
| 1 | 2.2.1 | `ec834f6` | `f949aa1e…` | 15 hallazgos (A1–C5) |
| 2 | 2.3.0 | `ee3aa54` | `75f64536…` | 9 corregidos, 4 parciales, 2 abiertos + 10 nuevos |
| **3 (esta)** | **2.4.0** | `23104b7` | `3432a326…` | N1–N10 mayormente cerrados · **5 nuevos (R1–R5)** · A2/B2/B5/C4 abiertos |

**Verificación de la implementación 2.4.0**

```
$ cp -a . /tmp/pm24_build && cd /tmp/pm24_build && rm -f portal-meeting.apk && bash scripts/build.sh
SUCCESS
dex publicado : 3432a3266ace68746326303b6e93a4a4c0a8eb3b7999917d35e5fe0b322350ca
dex rebuild   : 3432a3266ace68746326303b6e93a4a4c0a8eb3b7999917d35e5fe0b322350ca
entradas ZIP  : IDÉNTICAS (salvo META-INF)
versionCode   : 25 / 2.4.0        javac -Xlint:all: solo deprecaciones
firma         : CN=Android Debug (sin cambios)
```

El APK versionado corresponde exactamente a `23104b7`. `auditoria.md` ya está versionado (fuera de `.gitignore`).

---

## 1. Estado de la ronda 2

| # | Hallazgo | Estado 2.4.0 | Evidencia |
|---|---|---|---|
| N1 | Agotamiento de slots / cámara encendida sin cliente | **Parcial** | Semáforos por endpoint (12/4/4) + idle-out 15 s (`MjpegServer.java:31-35,156,170,262,344`). Quedan R3 (RTSP) y R4 (`/shot.jpg`) |
| N2 | Timeout RTSP 10 s mataba la sesión | **Corregido** | `catch (SocketTimeoutException) { if (playing) continue; break; }` (`RtspServer.java:172-180`) — pero abre R3 |
| N3 | Drops RTP sin resync | **Corregido** | `clear()` + `waitingForKeyFrame` + `requestKeyFrame()` (`RtspServer.java:471-478`) — pero abre R2 |
| N4 | `Surface` liberado con EGL vivo / bloqueo UI | **Corregido** | `onSurfaceTextureDestroyed → false`, EGL destroy y release del `Surface`/`SurfaceTexture` **en el hilo GL** (`MainActivity.java:377-387`, `GlCompositor.java:228-246`). Sin bloquear la UI (R9 residual) |
| N5 | `PLAY` repetido duplicaba listeners | **Corregido** | guardas `videoListener == null` / `audioListener == null` (`RtspServer.java:344,363`) — pero abre R7 |
| N6 | Lectura byte a byte | **Corregido** | `BufferedInputStream(4096)` en ambos servidores |
| N7 | Resolución MJPEG no reportada / README | **Corregido** | `mjpegWidth/mjpegHeight` en `/status`; README actualizado (`README.md:14-15`) |
| N8 | `sensorActiveArray` muerto | **Corregido** | eliminado (junto a `Rect`/`CameraCharacteristics`) |
| N9 | `auditoria.md` ignorado, APK en git | **Corregido (docs)** | `.gitignore` sin `auditoria.md`; el APK sigue versionado |
| N10 | DNS rebinding | **Corregido** | `isValidHost()` rechaza nombres de dominio (`MjpegServer.java:201-216`) — rompe acceso por hostname (R6) |
| C2 | WakeLock 10 min sin renovar | **Corregido** | `wakeLockRenewRunnable` cada 5 min mientras cámara/mic activos (`CameraService.java:77-86,326-338`) |

---

## 2. Hallazgos nuevos de la ronda 3

| # | Sev. | Hallazgo | Evidencia | Impacto |
|---|---|---|---|---|
| **R1** | **Alto** | **El token no es autenticación: el panel lo publica en el HTML.** `GET /` devuelve `var TOKEN='<token>'` sin auth ni CORS. Cualquier host del LAN lo extrae y controla el dispositivo. Además `/video`, `/audio.wav`, `/status`, `/shot.jpg` y RTSP siguen sin token → A2 intacto | `MjpegServer.java:450` (+ `:180-190` solo valida `/api/config`) | La "auth por token" solo frena CSRF/rebinding (que ya frenaba el header). No aporta confidencialidad ni control de acceso real |
| R2 | Medio | **Tormenta de keyframes**: cada paquete descartado pide un IDR. Un cliente persistentemente lento provoca realimentación (IDR → más bits → más drops → más IDR) | `RtspServer.java:471-478` | CPU/térmica y más drops; degrada a todos los clientes. Falta debounce (p. ej. máx. 1 petición/500 ms) |
| R3 | Medio | **RTSP sin reaper**: con `playing=true` el `continue` del timeout mantiene la sesión viva aunque el cliente no lea ni escriba; el hilo sender queda bloqueado en `out.write`. 8 conexiones así = DoS permanente de RTSP (antes lo evitaba, mal, el timeout) | `RtspServer.java:172-180`, `:83` | Disponibilidad: 8 sockets `SETUP+PLAY` y no leer |
| R4 | Medio | **`/shot.jpg` sin límite propio**: consume solo un *short slot* y escribe 40-80 KB por respuesta sin timeout de escritura; 12 peticiones que no leen agotan los slots cortos (panel y `/status` reciben 503) | `MjpegServer.java:158`, `serveShot` | DoS del panel con 12 conexiones; no mantiene la cámara encendida (TTL 4 s) |
| R5 | Medio-bajo | **Idle-out de `/video` (15 s) vs arranque de cámara (`12 × 1.2 s ≈ 14.4 s` + latencia por intento)**: en cold start con `aiservice` reteniendo Device 1, el cliente MJPEG se puede expulsar justo cuando la cámara tarda más | `MjpegServer.java:262`, `CameraService.java:44-45,420-424` | El primer cliente tras idle puede ver el stream cortado a los ~16 s |
| R6 | Bajo | **`isValidHost` rompe el acceso por nombre**: `http://portal.local:8080`, mDNS o DNS del router → 403. Y `Host` ausente se acepta (`return true`) | `MjpegServer.java:201-216` | UX: documentar que solo IP/`localhost`; o añadir allowlist configurable |
| R7 | Bajo | **`PLAY` repetido**: se re-arma `waitingForKeyFrame = true` pero `requestKeyFrame()` quedó dentro del guard `videoListener == null` → hasta ~1 s sin imagen tras reanudar | `RtspServer.java:337-360` | Micro-corte en clientes que hacen PAUSE/PLAY |
| R8 | Bajo | El token se inyecta en JS con comillas simples y sin `Cache-Control: no-store`; `serveIndex` no escapa | `MjpegServer.java:450`, `serveIndex` | Riesgo real nulo (token hex), pero cachea el secreto en proxies/navegador |
| R9 | Bajo | `detachPreviewAsync`: si `glHandler.post` falla (looper cerrado) o `released==true` antes de que el GL destruya el EGLSurface, el `Surface`/`SurfaceTexture` se libera desde otro hilo → ventana de carrera | `GlCompositor.java:228-246` | Residual de A4, muy estrecho |

---

## 3. Sigue abierto (sin cambios respecto a ronda 1-2)

| # | Hallazgo | Nota |
|---|---|---|
| A2 | **Sin auth ni TLS en los streams** (RTSP 8554 y HTTP `/video`, `/audio.wav`) | Cualquiera en el Wi-Fi ve y oye; el token solo protege `/api/config` |
| A1 | Control remoto no autorizado | Con R1, basta `curl http://<portal>:8080/` para obtener el token |
| B2 | Firma con debug keystore (default `android`/`android`) y `portal-meeting.apk` versionado (14 MB) | Sin cadena de confianza; el keystore está en el home |
| B5 | `BootReceiver exported="true"`, `targetSdk 28`, `usesCleartextTraffic="true"` global | `AndroidManifest.xml:22,46`; solo se cambió la versión |
| C4 | Sin RTCP ni base temporal común audio/vídeo | Sincronía A/V dependiente del player |
| C5 | `fetch-deps.sh` sin verificación SHA-256 | Cadena de suministro de dependencias |
| — | Lectura de `config` sin lock en `getStatusJson` | Carrera de visibilidad menor |

---

## 4. Prioridad

1. **R1/A2** — token por **cliente** (no en el HTML): p. ej. `Authorization: Bearer` con una clave que se muestre solo en la app (no en `/`), o al menos exigir token también en `/video`, `/audio.wav`, `/shot.jpg` y RTSP (`rtsp://user:pass@`). Sin esto, 2.4.0 sigue siendo un stream abierto.
2. **R3** — reaper: cerrar la sesión si `now - lastSuccessfulWrite > 30 s` (o `Session: …;timeout=60` + inactividad 60 s).
3. **R2** — debounce de `requestKeyFrame` (1/500 ms) y `waitingForKeyFrame` por sesión.
4. **R4** — límite propio para `/shot.jpg` (2-4) o incluirlo en `videoSlots`; watchdog de escritura.
5. **R5** — no contar idle mientras `!cameraOpen` (exponer el estado al `DemandCheck`) o idle-out de 30-45 s.
6. **B5/B2** — manifest (receiver no exportado, `targetSdk` ≥ 30 si se quiere futuro), firma release.
7. **R6/R7/R8** — allowlist de Host configurable, `requestKeyFrame()` fuera del guard, `no-store` + escape del token.

---

## 5. Parches

### R1 — el token debe ser un secreto de cliente, no del panel

```java
// Opción mínima: dejar el panel sin token y exigirlo también en los streams.
// MjpegServer.handle(): mismo chequeo para /video, /audio.wav, /shot.jpg y /status
private boolean authorized(Map<String,String> headers) {
    String t = controller.getApiToken();
    return t != null && !t.isEmpty() && t.equals(headers.get("x-portal-token"));
}
if (!authorized(headers)) { serveError(out, "401 Unauthorized", "{\"ok\":false}"); return; }
// y NO inyectar el token en serveIndex(): pedirlo en un prompt() y guardarlo en localStorage
```

### R3 — reaper de sesión RTSP

```java
// senderLoop(): cerrar si el cliente no consume
long lastWrite = SystemClock.elapsedRealtime();
...
out.write(item.pkt);
lastWrite = SystemClock.elapsedRealtime();
...
if (SystemClock.elapsedRealtime() - lastWrite > 30_000) { closed = true; break; }
```

### R2 — debounce de keyframe

```java
private long lastKfRequestMs = 0L;
private void requestKeyFrameDebounced() {
    long now = SystemClock.elapsedRealtime();
    if (now - lastKfRequestMs < 500) return;
    lastKfRequestMs = now;
    H264Encoder e = callback.getH264Encoder();
    if (e != null) e.requestKeyFrame();
}
```

### R4 — `/shot.jpg` con límite

```java
} else if (path.startsWith("/shot") || path.startsWith("/photo")) {
    if (!videoSlots.tryAcquire()) { serveError(out, "503 Service Unavailable", "{}"); return; }
    try { serveShot(out); } finally { videoSlots.release(); }
```

### R7 — pedir IDR también al reanudar

```java
if (videoSetup && videoListener == null) { ... }   // crear listener una vez
if (videoSetup) callback.getH264Encoder().requestKeyFrame();   // fuera del guard
```

---

## 6. Checklist de validación en device

1. **R1**: `curl -s http://<portal>:8080/ | grep -o "TOKEN='[a-f0-9]*'"` → si sale, el token no protege nada.
2. **R3**: 8× `printf 'SETUP...PLAY...' | nc <portal> 8554` sin leer → comprobar que OBS nuevo no entra.
3. **R2**: `tc qdisc`/cliente lento o `--limit-rate` en VLC → medir CPU del Portal (tormenta de IDR).
4. **R4**: 12× `nc <portal> 8080` + `GET /shot.jpg` sin leer → `/status` debe seguir respondiendo.
5. **R5**: cerrar todo, esperar idle, abrir `/video` con `aiservice` reteniendo Device 1 → no debe cortarse.
6. **A4/N4**: rotar y background/foreground 30× con cámara abierta → sin abort en `eglSwapBuffers`; `dumpsys SurfaceTexture` sin fugas.
7. **C2**: sesión RTSP de 60 min → `dumpsys power | grep PortalMeeting` muestra el wakelock renovado.

---

## 7. Ronda 3 — Correcciones implementadas (v2.5.0) y decisiones fuera de alcance

**Versión:** `2.5.0` (`versionCode 26`) · **Commit código:** `35d72b2` · **Release:** `v2.5.0`

### Implementado en v2.5.0

| # | Qué se implementó | Archivo |
|---|---|---|
| **R2** | Debounce `requestKeyFrameDebounced()` (mín. `500 ms` entre peticiones IDR) en desbordamiento de `sendQueue` para evitar tormentas de keyframes | `RtspServer.java` |
| **R3** | Reaper de sesiones RTSP atascadas: `lastWriteMs` actualizado tras cada `write`/`send`; si en `playing` supera `30 s` sin completar escritura, `run()` cierra la sesión y libera el slot | `RtspServer.java` |
| **R4** | `/shot.jpg` y `/photo` liberan `shortSlots` y consumen `videoSlots` (`4` máx., `503` si está lleno), aislando `/status` y `/` | `MjpegServer.java` |
| **R5** | `STREAM_IDLE_TIMEOUT_MS` ampliado de `15 s` a `30 s` para dar margen al arranque en frío de Camera2 | `MjpegServer.java` |
| **R6** | `isValidHost()` permite también dominios `.local` (mDNS) además de IP literal y `localhost`, manteniendo bloqueado el DNS rebinding público | `MjpegServer.java` |
| **R7** | `requestKeyFrameDebounced()` movido fuera del guard `videoListener == null` para pedir IDR también al reanudar `PLAY` | `RtspServer.java` |
| **R8** | Cabecera `Cache-Control: no-store` añadida en `serveIndex()` (`/`) | `MjpegServer.java` |
| **R9** | Comprobación del retorno `boolean posted = glHandler.post(...)` en `detachPreviewAsync()` con liberación inmediata si el looper ya cerró | `GlCompositor.java` |
| **B5** (parcial) | Eliminado `android:usesCleartextTraffic="true"` del manifest (la app no hace peticiones salientes; `ServerSocket` no lo necesita) | `AndroidManifest.xml` |

**Verificación en `192.168.1.133:5555` (v2.5.0):**
- `GET /` incluye `Cache-Control: no-store`.
- `Host: portal.local:8080` → `200 OK` (`version: "2.5.0"`, `fps: 33`, `cameraOpen: true`, `audioCapturing: true`); `Host: evil.attacker.com` → `403 Forbidden`.
- `/shot.jpg` → JPEG válido `640×360`; RTSP `DESCRIBE H264: True` y `PLAY` → `118.192` bytes RTP en `1,2 s`; cero errores en `logcat`.

### Dejado fuera intencionadamente (criterio de diseño / compatibilidad)

1. **R1 / A2 (pedir token en `prompt()` y exigir cabecera en `/video`, `/audio.wav`, `/shot.jpg` y RTSP)**:
   - El objetivo de Portal Meeting es ser **plug-and-play en LAN/USB con OBS Studio, VLC, Zoom y navegadores (`<img>` / `<audio>`)**. Exigir cabeceras custom en `/video` o credenciales en RTSP rompe esos clientes, y un `prompt()` para pegar 32 hex empeora la experiencia en un dispositivo sin teclado. El token en `/` sí cumple su propósito: cerrar CSRF desde webs externas y DNS rebinding (`Host`).
2. **B5 (`targetSdk 28` y `BootReceiver exported="true"`)**:
   - Meta Portal+ (`aloha`) corre **Android 9 (API 28)** fijo y no recibirá Android 12+; `targetSdk 28` evita restricciones innecesarias de background/storage en este hardware, y `BootReceiver` debe recibir `BOOT_COMPLETED` del sistema.
3. **B2 (APK binario en el repo)**:
   - Se mantiene `portal-meeting.apk` en el repo junto al Release para instalación directa en 1 comando (`adb install`), mientras que `scripts/build.sh` ya soporta keystore de release vía variables de entorno (`KEYSTORE`, `KEYSTORE_PASS`, `KEY_ALIAS`, `KEY_PASS`).
4. **C4 (RTCP SR)**:
   - En LAN local o túnel USB `adb forward` el jitter es mínimo y OBS/VLC/ffplay sincronizan correctamente sin añadir un socket UDP/TCP RTCP adicional.
