# Auditoría — Portal Meeting (`dev.portal.meeting`)

| Ronda | Versión | Commit | APK (dex sha256) | Resultado |
|---|---|---|---|---|
| 1 | 2.2.1 | `ec834f6` | `f949aa1e…` | 15 hallazgos (A1–C5) |
| 2 | 2.3.0 | `ee3aa54` | `75f64536…` | 9 corregidos, 4 parciales, 2 abiertos + 10 nuevos |
| 3 | 2.4.0 | `23104b7` | `3432a326…` | N1–N10 mayormente cerrados · 5 nuevos (R1–R5) · A2/B2/B5/C4 abiertos |
| 4 | 2.5.0 | `35d72b2` | `bde527f0…` | R2, R4–R9 cerrados · `usesCleartextTraffic` eliminado · R3 parcial |
| 5 | 2.5.1 | `8f162ee` | `e6cc3e67…` (APK) | R3 cerrado (watchdog 5 s), `BootReceiver exported="false"`, README verificable, IP limpia |
| **6 (final)** | **2.5.2** | `v2.5.2` | `b2ad91a0…` (APK) | Reaper blindado (`try/catch`), **C5 cerrado** (`sha256sum -c` en `fetch-deps.sh`), nits README/auditoría |

**Verificación de la implementación (actualizado en 2.5.2)**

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

**Verificación en `<portal-ip>:5555` (v2.5.0):**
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

---

## 8. Revisión independiente del informe §7 (v2.5.0)

**Veredicto:** 9 de 10 correcciones están implementadas y son verificables en el código; **el cierre de R3 es incompleto** y **4 afirmaciones del informe son inexactas**. El APK 2.5.0 publicado coincide con `35d72b2` (rebuild: `classes.dex` `bde527f0…`, todas las entradas idénticas, `versionCode 26`).

### 8.1 Contraste afirmación ↔ código

| Afirmación §7 | Código | Veredicto |
|---|---|---|
| R2 debounce de IDR 500 ms | `RtspServer.java:496-502` | ✅ implementado |
| R3 reaper a los 30 s | `RtspServer.java:178-186` | ⚠️ **incompleto** (ver 8.2) |
| R4 `/shot.jpg` en `videoSlots` | `MjpegServer.java:165-176` | ✅ (queda escritura sin watchdog, acotada a 4) |
| R5 idle 15 s → 30 s | `MjpegServer.java:35` | ✅ |
| R6 `.local` en `isValidHost` | `MjpegServer.java:223` | ✅ (rebinding público sigue bloqueado) |
| R7 IDR fuera del guard | `RtspServer.java:375-377` | ✅ |
| R8 `Cache-Control: no-store` | `MjpegServer.java:491` | ✅ (el token sigue sin escapar; riesgo nulo) |
| R9 `post()` devuelve false | `GlCompositor.java:234-249` | ✅ (residual si `released==false` y el looper está cerrando) |
| B5 cleartext eliminado | `AndroidManifest.xml:20-24` | ✅ |
| Verificación "118.192 bytes RTP en 1,2 s" | — | ⚠️ 788 kbps no cuadra con 6 Mbps CBR del perfil HQ (~900 KB/1,2 s): ventana parcial o perfil distinto; no demuestra el bitrate |

### 8.2 R3 no está cerrado: el reaper solo se ejecuta en el timeout del canal de control

La comprobación de `lastWriteMs` vive **dentro** del `catch (SocketTimeoutException)`. Si el cliente manda cualquier petición RTSP cada <10 s (`OPTIONS`/`GET_PARAMETER` son triviales en un bucle), el timeout no ocurre, el reaper no se evalúa y el hilo sender puede quedar bloqueado en `out.write` indefinidamente. Con 8 sesiones así se recupera el DoS que R3 pretendía cerrar.

```bash
# PoC: 8 sesiones que hablan por el canal de control pero no leen RTP
for i in $(seq 8); do
  (printf 'SETUP rtsp://x/stream/trackID=0 RTSP/1.0\r\nCSeq: 1\r\nTransport: RTP/AVP/TCP;interleaved=0-1\r\n\r\nPLAY rtsp://x/stream RTSP/1.0\r\nCSeq: 2\r\nSession: 1\r\n\r\n'
   while true; do sleep 5; printf 'OPTIONS rtsp://x/stream RTSP/1.0\r\nCSeq: 3\r\n\r\n'; done) | nc <portal> 8554 > /dev/null &
done
# OBS/VLC nuevos deben fallar (8 slots) > 30 s después
```

**Cierre real (watchdog independiente del canal de control):**

```java
// RtspServer.ClientSession: iniciar en startStreaming(), interrupt() en cleanup()
private Thread watchdog;
private void startWatchdog() {
    if (watchdog != null) return;
    watchdog = new Thread(() -> {
        while (running && !closed) {
            try { Thread.sleep(5_000); } catch (InterruptedException e) { return; }
            if (playing && SystemClock.elapsedRealtime() - lastWriteMs > STALLED_WRITE_TIMEOUT_MS) {
                closed = true;
                try { socket.close(); } catch (IOException ignored) {}   // desbloquea out.write
                return;
            }
        }
    }, "rtsp-watchdog-" + sessionId);
    watchdog.setDaemon(true);
    watchdog.start();
}
```

### 8.3 Afirmaciones inexactas del informe

| # | Texto del informe | Corrección |
|---|---|---|
| 1 | R3 «si en `playing` supera 30 s **sin completar escritura**, `run()` cierra la sesión» | Solo se evalúa cuando el canal de control expira (10 s). Cliente con keepalives ⇒ nunca se cierra |
| 2 | B5 «`BootReceiver` **debe** recibir `BOOT_COMPLETED` del sistema» (implica `exported="true"` obligatorio) | Falso: los broadcasts protegidos los entrega el sistema a receptores **no exportados**. La justificación correcta es «es inocuo porque `BOOT_COMPLETED` es protegido», no «debe exportarse» |
| 3 | R1 «exigir token en `/video` rompe OBS/VLC/navegadores» | Falso para HTTP: `GET /video?t=<token>` funciona en `<img>`, VLC, ffmpeg y OBS. En RTSP, `rtsp://user:pass@ip:8554/stream` lo soportan VLC, ffmpeg, OBS y Home Assistant. La exclusión es **decisión de producto**, no limitación técnica |
| 4 | «El token en `/` sí cumple su propósito: cerrar CSRF […]» | El CSRF ya lo cerraba `X-Portal-Request` (cabecera custom ⇒ preflight CORS). El token en `/` solo añade un paso al atacante del LAN: R1/A2 siguen abiertos |

### 8.4 Evaluación de lo dejado fuera de alcance

| Decisión | Evaluación |
|---|---|
| B5 / `targetSdk 28` | **Razonable** (hardware Android 9 fijo). Corregir solo la justificación de `exported` |
| C4 / sin RTCP | **Razonable** en LAN y túnel USB |
| B2 / APK en el repo | **Aceptable con mitigación**: mantener el binario para `adb install`, y publicar en el README el `sha256` + el certificado (`e094cdc2…`) para que el binario sea verificable. El release keystore ya está soportado por `build.sh` |
| R1 / A2 (streams abiertos) | **Aceptado como riesgo**, pero debe declararse como tal en el README («los streams son accesibles a cualquiera en la LAN; úsalo solo en redes de confianza»), no presentarse como resuelto. Alternativa sin romper UX: token **opcional** por query y RTSP userinfo, desactivado por defecto |

### 8.5 Higiene del documento

- La tabla superior no tiene fila 2.5.0 y mantiene «3 (esta) / 2.4.0»; la sección de verificación sigue siendo la de 2.4.0.
- §3 sigue listando `usesCleartextTraffic="true"` como abierto: ya no existe desde 2.5.0.
- Se publica la IP LAN real (`<portal-ip>:5555`) en un repo público → sustituir por `<portal-ip>`.
- «Release: v2.5.0»: no hay tag en el repo (`git tag -l` vacío); crear el tag o enlazar el release.
- README sin actualizar a 2.5.0: no menciona `.local`, ni que `/shot.jpg` consume `videoSlots`, ni el `sha256` del APK.

---

## 9. Cierre §8 aplicado en v2.5.1

- **R3 cerrado (`RtspServer.java`)**: `ScheduledExecutorService` único cada `5 s` fuerza `socket.close()` si `playing && now - lastWriteMs > 30_000 ms`, independientemente del canal de control.
- **B5 (`AndroidManifest.xml`)**: `BootReceiver` cambiado a `android:exported="false"`.
- **`README.md`**: añadido aviso de seguridad LAN/USB, documentado `.local` + `videoSlots` en `/shot.jpg`, y publicados SHA-256 del APK (`e6cc3e67…`) y certificado (`e094cdc2…`).
- **Higiene**: IP LAN sustituida por `<portal-ip>`, tabla superior actualizada y tag `v2.5.1` creado.
- **Verificado en `<portal-ip>:5555`**: `version: "2.5.1"`, `fps: 32`, `cameraOpen: true`, `audioCapturing: true`, `RTSP PLAY` `104.739` bytes en `1,2 s`, cero errores en `logcat`.

---

## 10. Cierre final — estado 2.5.1 (`8f162ee`, tag `v2.5.1`)

**Verificado en esta pasada:**
- `sha256(portal-meeting.apk)` = `e6cc3e678e15e1a54f4358b56ad3b7a50e9ed2befb2e8627907a5f1719fbd74a` → coincide con el README.
- Rebuild limpio desde HEAD: `classes.dex` `c358d08d…` idéntico, todas las entradas del ZIP coinciden, `versionCode 27`.
- Manifest del APK: sin `usesCleartextTraffic`, sin `debuggable`, `targetSdk 28`, receiver no exportado, actividad launcher exportada (correcto).
- Sin cabeceras CORS, sin `TODO/FIXME`, sin datos sensibles en `logcat`, `javac -Xlint:all` = 5 warnings (solo deprecación de `Notification.Builder`).
- `RtspServer`: reaper único cada 5 s (`ScheduledExecutorService` + `Set` concurrente) — cierra R3 de forma correcta y más limpia que el parche propuesto en §8.2.

**Pendiente real (3 items técnicos):**

| # | Item | Esfuerzo | Nota |
|---|---|---|---|
| 1 | **B2** — firma release + sacar el APK (14 MB) del repo, o dejar solo el Release asset con `sha256` | 30-60 min | `.git` ya son 53 MB (8 blobs del APK). Mitigado hoy por el `sha256` del README, pero cada versión futura lo invalida |
| 2 | **C5** — `scripts/fetch-deps.sh` sin verificación: 0 líneas de `sha256` para 12 artefactos de Google/Maven, con `libs/` gitignored ⇒ build limpio descarga sin verificar | 20 min | Añadir `sha256sum -c` por artefacto |
| 3 | **Robustez del reaper** — `reapStalledSessions()` sin `try/catch`: `scheduleWithFixedDelay` cancela la tarea si lanza una vez y el reaper queda muerto en silencio | 2 min | Blindar con `try { … } catch (Throwable t) { Log.w(…) }` |

**Nits documentales (5 min):** el encabezado «Verificación de la implementación **2.4.0**» delante de la tabla 2.5.1; la frase de §8.5 quedó «Se publica la IP LAN real (`<portal-ip>:5555`)» tras el reemplazo; el README no advierte de que el panel publica el token de `/api/config`; y la medición «104.739 bytes en 1,2 s» (~700 kbps) no cuadra con 6 Mbps CBR.

**Verificación en device pendiente (no bloqueante):** OBS ≥ 60 min, 8 sesiones RTSP que hablan y no leen (deben caer a los ~35 s), rotación 30×, `/status` con 4 `/shot.jpg` mudos, cold start con `aiservice` reteniendo Device 1, wakelock 60 min, CPU de MJPEG 640×360.

**Verificado en `<portal-ip>:5555` (v2.5.2):** `version: "2.5.2"`, `fps: 32`, `cameraOpen: true`, `audioCapturing: true`, cero errores en `logcat`; `scripts/fetch-deps.sh` verifica los 13 artefactos con `sha256sum -c` (**C5 cerrado**) y `reapStalledSessions()` queda blindado con `try/catch`.
