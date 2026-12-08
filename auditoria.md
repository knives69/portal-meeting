# Auditoría — Portal Meeting (`dev.portal.meeting`)

| Ronda | Versión | Commit | APK |
|---|---|---|---|
| 1 | 2.2.1 | `ec834f6` | `f949aa1e…` (dex) |
| 2 (esta) | **2.3.0** | `ee3aa54` | `75f64536…` (dex) |

**Verificación de la implementación 2.3.0**

```
$ cp -a . /tmp/pm23_build && cd /tmp/pm23_build && rm -f portal-meeting.apk && bash scripts/build.sh
SUCCESS
dex publicado : 75f64536fd380c587cc56b7e247540527a89f995174f096d33c36d91f3edf6db
dex rebuild   : 75f64536fd380c587cc56b7e247540527a89f995174f096d33c36d91f3edf6db
entradas ZIP  : IDÉNTICAS (salvo META-INF)
versionCode   : 24 / 2.3.0
```

El APK versionado **sí** corresponde al código de `ee3aa54` (no es un binario reciclado). Compila limpio: `javac -Xlint:all` solo reporta deprecaciones de `Notification.Builder`. Firma: mismo cert debug (`CN=Android Debug`, `e094cdc2…`).

---

## 1. Estado de los hallazgos de la ronda 1

| # | Hallazgo | Estado 2.3.0 | Evidencia / nota |
|---|---|---|---|
| A1 | `/api/config` sin auth + CORS `*` + GET con estado | **Parcial** | `POST` + `X-Portal-Request: 1` y CORS eliminado (`MjpegServer.java:155-165`) → CSRF de navegador cerrado. **Sigue sin autenticación**: cualquier host del LAN con `curl` controla mic/cámara. Bypass por DNS rebinding (no se valida `Host`) |
| A2 | 8080/8554 en `0.0.0.0`, sin auth ni TLS | **Abierto** | `MjpegServer.java:70`, `RtspServer.java:62`. Vídeo+mic en claro para todo el Wi-Fi |
| A3 | Cliente RTSP lento bloquea el encoder | **Corregido** | Cola `ArrayBlockingQueue(96)` + hilo `rtsp-tx-*` (`RtspServer.java:328-390,464`) |
| A4 | `Surface` de preview liberado con EGL vivo | **Parcial** | `setPreviewSurfaceBlocking` (`CameraService.java:148`) espera **1.5 s**, pero la ruta GL puede tardar >2 s (release 2 s + `initGl` 3 s) → al expirar se libera igual (`MainActivity.java:402-409`) |
| A5 | `readLine()` sin límite + hilos sin tope | **Corregido** | `readLineBounded` (2 KB) + `Semaphore` 16 HTTP / 8 RTSP. Ver N1 (el DoS cambia de forma) |
| B1 | `MediaCodec.stop()` desde otro hilo | **Corregido** | `join(1500)` antes de `stop/release` en `H264Encoder.java:213-228` y `AudioEngine.java:280-305`. Residual si el join expira dentro de `dequeueOutputBuffer` |
| B2 | Firma debug + pass hardcodeada + APK en git | **Parcial** | `KEYSTORE/KEYSTORE_PASS/KEY_ALIAS` por env (`build.sh:23-26`), pero el default sigue siendo el debug keystore con `android`/`android` y `portal-meeting.apk` sigue versionado |
| B3 | `ImageReader` muerto → MJPEG 720p30 por GL | **Corregido** | Dead code eliminado; JPEG 640×360 máx. 15 fps (`GlCompositor.java:57-59,523-553`) |
| B4 | JSON inválido con control chars | **Corregido** | `esc()` completo (`CameraService.java:640-662`). Race de lectura de `config` sigue (bajo) |
| B5 | `BootReceiver` exported + targetSdk 28 + cleartext global | **Abierto** | Manifest sin cambios salvo versión (`AndroidManifest.xml:4-5,46`) |
| C1 | 35 MB de texturas de fondo | **Corregido** | LRU `MAX_BG_CACHE=2` (`GlCompositor.java:60,626`). Evicción segura: el activo siempre es el MRU |
| C2 | WakeLock sin timeout | **Corregido, con regresión** | `acquire(10 min)` (`CameraService.java:312`) pero sin renovación → N2 |
| C3 | SPS/PPS con marker=1 | **Corregido** | `singleMarker = naluType != 7 && != 8` (`RtspServer.java:392-397`) |
| C4 | Sin RTCP / bases de tiempo distintas | **Abierto** | Sin cambios |
| C5 | Build no portable / deps sin checksum | **Parcial** | `ANDROID_HOME`/`command -v` + fallbacks hardcodeados a `/home/nuc`; `fetch-deps.sh` sin SHA-256 |

---

## 2. Hallazgos nuevos introducidos en 2.3.0

| # | Sev. | Hallazgo | Evidencia | Impacto |
|---|---|---|---|---|
| N1 | **Alto** | **Agotamiento de slots = DoS permanente.** 16 sockets HTTP (o 8 RTSP) que no leen agotan los permisos; `/video` y `/audio.wav` no tienen idle-out y mantienen `onHttpVideoDemand(true)` → cámara y micrófono **encendidos indefinidamente** sin cliente real | `MjpegServer.java:88,198-235`, `RtspServer.java:83` | Antes era OOM (necesitaba ~1.000 conexiones); ahora **16** conexiones idle tumban el servidor y dejan la cámara grabando. También bloquea al usuario legítimo |
| N2 | **Alto** | **Timeout RTSP de 10 s con teardown.** `soTimeout` bajó de 30 s a 10 s y al expirar la lectura se cierra la sesión. Un cliente que solo reproduce (no manda `OPTIONS/GET_PARAMETER`, y el servidor no anuncia `Session: …;timeout=`) muere a los 10 s; OBS/VLC reconectan y se percibe como micro-cortes periódicos | `RtspServer.java:163` + `catch (IOException)` en `run()` | Regresión funcional grave en el caso de uso principal (OBS/VLC). **Requiere prueba en device ≥ 5 min** |
| N3 | Medio | **Drops a nivel de paquete RTP** al llenarse la cola (96): se descarta un NALU o un fragmento FU-A suelto, sin resetear `waitingForKeyFrame` ni pedir IDR → artefactos hasta el siguiente keyframe (1 s), y si cae un fragmento del IDR el decoder puede quedar inservible | `RtspServer.java:464` | Vídeo corrupto bajo congestión (peor que bloquear, pero recuperable) |
| N4 | Medio | **`setPreviewSurfaceBlocking` bloquea el hilo UI hasta 1.5 s** (peor caso 1.5 s en cada `onPause`/rotación) y **sigue liberando el `Surface` sin confirmación del GL** si el timeout expira | `CameraService.java:148-162`, `MainActivity.java:402-409` | Jank/ANR-lite y race nativa residual (A4 no cerrado del todo) |
| N5 | Bajo | **`PLAY` repetido duplica listeners**: cada `PLAY` crea un lambda nuevo y lo añade (`addIfAbsent` compara identidad) → RTP duplicado y fuera de orden | `RtspServer.java:217,328-362` | Soportado por RFC 2326 (PAUSE/PLAY), rompe clientes que reanudan |
| N6 | Bajo | `readLineBounded` **lee byte a byte sin buffer** en ambos servidores | `MjpegServer.java:170-186`, `RtspServer.java:102-116` | ~150-250 syscalls por petición; en `/status` cada 1.5 s es despreciable, pero es gratis arreglarlo con `BufferedInputStream` |
| N7 | Bajo | **Inconsistencia de resolución**: `/status` informa `width/height` del perfil (1280×720) mientras MJPEG ahora es 640×360; README sigue diciendo 720p MJPEG y no documenta `/api/config` como POST-only | `GlCompositor.java:57`, `CameraService.java:616`, `README.md:15` | Scripts/OBS asumen 720p; cualquier automatización con `GET /api/config` recibe 405 desde 2.3.0 (breaking change no documentado) |
| N8 | Bajo | **`sensorActiveArray` quedó muerto** (solo se asigna) tras eliminar el pipeline JPEG | `CameraService.java:61,350` | Ruido; el campo nunca se usa |
| N9 | Proceso | **`auditoria.md` añadido a `.gitignore`** mientras el APK binario y el `.idsig` siguen versionados | `.gitignore:5-6` | Se pierde el rastro de auditoría en el repo y se mantiene el binario en git (lo contrario de lo recomendado) |
| N10 | Bajo | **`Host` no validado** → el header `X-Portal-Request` (única barrera CSRF) es bypasseable con DNS rebinding | `MjpegServer.java:155-165` | Reabre A1 para un atacante que controle DNS y consiga que el navegador resuelva su dominio al Portal |

---

## 3. Prioridad de corrección

1. **N2** (2 líneas) — el teardown por timeout rompe el caso de uso principal.
2. **N1** — separar límites por endpoint + idle-out de 15 s + cierre de sockets que no leen.
3. **A2/A1** — token aleatorio por dispositivo (persistido en prefs, inyectado en el panel) + validación de `Host`; bind a loopback por defecto.
4. **N3** — al fallar el `offer`: `clear()` + `waitingForKeyFrame = true` + `requestKeyFrame()`.
5. **A4/N4** — que el `Surface` lo libere solo el hilo GL (o `onSurfaceTextureDestroyed` → `false` y release tras `eglDestroySurface`).
6. **B5, B2, N7/N9** — manifest (receiver no exportado, limpiar `usesCleartextTraffic`), firma release, docs.

---

## 4. Parches propuestos

### N2 — no cerrar la sesión por inactividad del canal de control

```java
// RtspServer.ClientSession.run()
String reqLine;
try {
    reqLine = readLineBounded(in, MAX_HEADER_LINE);
} catch (java.net.SocketTimeoutException te) {
    if (playing) continue;   // reproduce: el cliente no manda RTSP; la sesión sigue viva
    break;                   // handshake abandonado: libera el slot
}
if (reqLine == null) break;
```

### N3 — resincronizar tras un drop de cola

```java
// RtspServer.enqueueRtpPacket()
if (!sendQueue.offer(new RtpOutbound(pkt, udpPort))) {
    sendQueue.clear();
    waitingForKeyFrame = true;
    H264Encoder e = callback.getH264Encoder();
    if (e != null) e.requestKeyFrame();
}
```

### N1 — límites por endpoint + idle-out

```java
// MjpegServer: 4 vídeo + 4 audio + 8 cortas, y cerrar /video si no hay frames
private final Semaphore videoSlots = new Semaphore(4);
...
long lastFrameMs = SystemClock.elapsedRealtime();
while (running) {
    FrameHolder.Frame f = frames.awaitNewer(lastSeq, 4000);
    if (f == null) {
        if (SystemClock.elapsedRealtime() - lastFrameMs > 15_000) break;  // cliente muerto/cámara idle
        continue;
    }
    lastFrameMs = SystemClock.elapsedRealtime();
    ...
```

### N4 — que el `Surface` lo libere el hilo GL

```java
// MainActivity
@Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
    CameraService svc = CameraService.getInstance();
    if (svc != null) svc.releasePreviewDelayed(st);   // el GL destruye EGL y luego st.release()
    previewSurface = null;
    return false;                                     // TextureView NO libera el BufferQueue
}
```

### N2-bis — renovar el WakeLock mientras hay demanda

```java
// CameraService.checkIdleShutdown() (se ejecuta cada 8 s con demanda activa)
if (cameraOpen || audioEngine.isCapturing()) acquireWakeLock();  // re-arma los 10 min
```

### A2 — token por dispositivo

```java
// CamConfig: String token = 32 hex aleatorios, generado la 1ª vez y persistido
// MjpegServer.handle(): para /api/config y (opcional) /video:
if (!token.equals(headers.get("x-portal-token"))) { serveError(out, "403 Forbidden", "{}"); return; }
// Validar también Host contra la IP del dispositivo para cerrar DNS rebinding
```

---

## 5. Verificado y correcto en 2.3.0

- APK **reproducible** desde `ee3aa54`; `versionCode 24`, todas las entradas coinciden.
- Sin secretos, sin `WebView`/`exec`, sin almacenamiento externo, permisos sin cambios.
- LRU de fondos con evicción segura (el texture activo nunca se libera) — analizado el orden de `LinkedHashMap(accessOrder=true)` en los 4 estados de conmutación.
- `join()` antes de `release()` en H264/AAC: elimina la carrera principal de B1.
- `esc()` cubre `\`, `"`, `\n`, `\r`, `\t` y `<0x20`.
- SPS/PPS ya no llevan marker bit.
- `MjpegServer` acota línea (2 KB) y cabeceras (32) → sin OOM por request gigante.
- Panel web sigue funcionando (mismo origen, `fetch` con POST + header).

---

## 6. Checklist de validación en device (pendiente)

1. OBS Media Source por TCP **≥ 10 min sin reconexiones** (valida N2).
2. 16 conexiones `nc <portal> 8080` idle y comprobar que los clientes legítimos siguen entrando (valida N1).
3. 20 cambios de perfil + 20 toggles de mic seguidos: sin crash nativo (B1) ni fugas de hilo (`ps -T`).
4. Abrir/cerrar preview 30 veces con la cámara abierta: sin abort en `eglSwapBuffers` (A4/N4).
5. `curl` con `Host` ajeno + `X-Portal-Request` (DNS rebinding) y `POST /api/config` sin token (A1/N10).
6. Consumo de CPU/térmica de `/video` a 640×360 (mejora B3) frente a 2.2.1 a 720p.
