# PulseApp — contexto del proyecto para Claude

App Android propia (`com.pulseapp.android`) que lee una **WHOOP 5.0** por Bluetooth y calcula
todo en local, **sin suscripción ni API de WHOOP**. Debe parecerse y comportarse como la app de WHOOP.
El usuario habla español: responde siempre en español, claro y paso a paso.

## Cómo trabaja el usuario (importante)
- No tiene Mac ni Android Studio. Compila con **GitHub Actions** (`.github/workflows/build.yml`,
  `gradle assembleDebug`, SDK instalado a mano) y se instala el APK del artefacto `PulseAndroid-apk`.
  A veces el workflow no salta solo y lo lanza a mano.
- Prefiere **lotes grandes de cambios** antes de reinstalar; una sola prueba por instalación.
- No quiere que se adivine: verificar con datos reales antes de afirmar algo.
- **VERIFICAR DOS VECES SIEMPRE, sin que lo pida (26/10).** Antes de dar un resultado, una conclusión o un "ya está arreglado":
  1) comprobarlo con los datos reales; 2) volver a comprobarlo de OTRA forma (otro método, otra noche, el pipeline de la app,
  mirar el dato crudo, buscar el caso que lo contradiga). Si las dos no coinciden, no se afirma: se investiga. Comparar SIEMPRE
  con WHOOP y decir claramente si cuadra o no (no esperar a que el usuario lo note). Ya pasó varias veces que el usuario tuvo
  que señalar el fallo y al revisarlo salió mejor: posición de la pulsera (25/10), VFC de la noche 23→24, fases de la 25→26.
- **OBJETIVO DEL USUARIO (8/11)**: que TODO se parezca lo máximo a WHOOP, ±2–3 si es posible (recuperación, VFC, sueño, horas…). Las fases
  son secundarias pero también quiere mejorarlas. Ojo: a veces edita a mano la noche en WHOOP para probar (8/11: alargó el final de 09:53 a 10:08)
  → la referencia es la noche ORIGINAL (preguntar o usar sus capturas si la API tiene "updated_at" muy posterior a "created_at").
- **La IA de WHOOP (4/11)**: el usuario puede preguntar a la IA de la app de WHOOP. SIEMPRE que algo dependa de cómo calcula WHOOP
  (reglas internas, ventanas, qué datos usa) y no se pueda deducir de los datos, proponerle preguntas CONCRETAS para que se las haga
  (y luego comprobar su respuesta con los datos: no fiarse sin verificar, ver 23/10 y 26/10).
- **Nunca perder datos al actualizar**: cualquier cambio en Room = nueva versión + `Migration`.
- La app debe funcionar **siempre en segundo plano** (servicios en primer plano `connectedDevice`).
- Zona horaria: Europe/Madrid. Los CSV usan hora unix (UTC).

## Stack
Kotlin, minSdk 26, target/compile 34, Java 17. Room 2.6.1 con **KSP** (kapt no funciona).
`gradle.properties`: `android.useAndroidX=true`, `android.enableJetifier=false`, `org.gradle.jvmargs=-Xmx2048m`.
Archivos Gradle en **Groovy**. Usar `Locale.US` al escribir números en CSV. Trabajo pesado en `Dispatchers.IO`.
Base de datos: versión 10, migraciones 1→10 registradas en `AppDatabase.kt` (9 = fases de cada noche; 10 = whoopRecovery/whoopSleepScore/whoopConsistency/whoopSleepNeed de los días importados).

## Pantallas y archivos principales (`app/src/main/java/com/pulseapp/android/`)
- `MainActivity` (inicio: Recuperación, Esfuerzo/Strain, Sueño, Estrés, calorías, actividades),
  `RecoveryDetailActivity`, `SleepDetailActivity`, `StressDetailActivity`, `ActivitiesListActivity`,
  `EditSessionActivity`, `ProfileActivity` ("Sobre mí"), `WhoopExperimentalActivity` (pruebas BLE WHOOP).
- **`WhoopBackgroundService` = LA conexión** (desde 14/10): servicio en primer plano, WHOOP vinculada, `autoConnect=true`,
  cola de operaciones GATT, suscripciones → HELLO → orden 3 (pulso en directo) → GET_CLOCK + orden 22 (historial).
  Pulso (estándar 2A37 si existe + registros v18 con su hora) → `hr_log.csv` vía `DataStore.appendAt` → Inicio funciona igual.
  Todo lo recibido (menos IMU) → `whoop_history_raw.txt` ("ms,RX/TX,uuid,HEX"); registro → `whoop_service_log.txt`.
  Estado estático (`state`, `lastBpm`, `liveCount`, `historyCount`) que leen Inicio (cada 2 s) y "Mi WHOOP".
  Acciones por Intent: CONNECT, HISTORY, IMU_ON/OFF, STOP. `BootReceiver` reconecta al encender. `LiveHrProcessor`:
  actividad automática y cálculo del día con la hora de cada lectura. `ActivityState`: actividad manual guardada en disco.
- `WhoopExperimentalActivity` = pantalla "Mi WHOOP": vincular (1 buscar → 2 vincular) y luego solo muestra/controla el servicio.
- `BleForegroundService` (modo estándar 0x180D) — YA NO SE USA; Inicio lo para al abrir.
- Los parsers de `hr_log.csv` ordenan y quitan duplicados por segundo (el historial llega desordenado).
- Cálculos: `MetricsCalculator`, `DailyMetricsUpdater`, `RecoveryCalculator`, `BaselineProvider`,
  `SleepPlanner`, `StressCalculator`, `CalorieCalculator`, `ActivityRecorder`, `RespiratoryRateCalculator` (espectral desde 17/10), `NightMetrics`.
- IMU (nuevo, verificado): `WhoopImuReassembler`, `WhoopImuRawStore` (`whoop_imu_raw.txt`),
  `WhoopImuDecoder`, `ImuStepCounter`, `MotionTracker` (`motion_minutes.csv`), `MotionTrackerHolder`.

## Perfil obligatorio
Inicio no deja usar la app sin fecha de nacimiento, peso, altura y sexo (`checkSetupComplete`). Edad → FC máx (Tanaka) y zonas,
esfuerzo, VO₂ máx, sueño base por edad (`SleepPlanner.baselineForAge`: <14 10 h, <18 9 h, 18–64 7:50, ≥65 7:30).
Peso/altura/edad/sexo → calorías (Mifflin + Keytel). Sexo → TRIMP. Recuperación y estrés son relativos a tu propia línea base.

## Fórmulas actuales (calibradas con el export de WHOOP del usuario, 08/09/2026 — todo en `Formulas.kt`)
- FCmáx = max(Tanaka 208 − 0,7·edad, FC máx observada). La observada se guarda en SharedPreferences
  `pulseapp_formulas/hr_max_observed`, se edita en Sobre mí ("FC máxima"; la suya en WHOOP = 199) y sube sola
  al guardar una actividad con FC más alta (150–220 y ≤ +8 lpm sobre la actual) — DESDE EL 4/11 YA NO: solo se pone si no hay ninguna
  (WHOOP no la cambia con un entreno). `Formulas.init(ctx)` en Main y servicios.
  Zonas 0–5 por % FCmáx (<50, 50–60, 60–70, 70–80, 80–90, >90).
- Esfuerzo = TRIMP Banister con reserva de FC, sólo minutos con FC ≥ 45 % FCmáx → 4,14·ln(1+TRIMP/2,6), máx 21.
  Misma curva para día y actividades. Error vs WHOOP: fútbol 0,7, global 1,7 (173 entrenos).
- **Recuperación (30/10)** = 44,89 + 39,11·(ln VFC − EWMA14) − 0,4969·(FCR − EWMA14) + 37,54·Φ((ln VFC − media 30 noches)/sd 30), redondeo, 1–99;
  −14 si respiración ≥ +0,7 rpm Y temperatura ≥ +0,8 °C a la vez (20/12; antes −12 por cada z>2 de respiración). El percentil (Φ) recoge que WHOOP satura en los extremos. 193 noches de WHOOP (export + API con decimales,
  scratchpad rec30/a–e.py; línea base como BaselineProvider): validación cruzada 4,67 → 3,92, ±5 puntos 66 % → 72 %; por tiempo (ajuste hasta 14/09,
  prueba 46 noches) 4,57 → 4,07; con la VFC/FCR de PulseApp 23→30/10 5,6 → 4,1 (30/10: 76 → 81, WHOOP 84). Kotlin = Python (check/n30/R.kt, 3,88).
  Probado y descartado: otras EWMA (7/10/21/30), ventanas 60/90, z-score, sigmoide (4,55), percentil de rango (4,0–4,2, más ruidoso), dV², VFC absoluta,
  y añadir calificación/eficiencia/regularidad/horas/respiración (≤ 0,07). `PersonalBaseline.lnHrvMean30` (≥ 7 noches; si no, media EWMA y sd 0,196).
  Antes (23/10): 64,28 + 89,74·(ln VFC − EWMA14 ln VFC) − 0,4625·(FCR − EWMA FCR), suelo.
  Ajustada con 199 noches (export + API): validación cruzada 4,8 (la sigmoide de antes 5,9; últimas 39 noches 4,3 vs 6,6).
  La EWMA de la línea base PARTE de 88 ms / 58,5 lpm (línea base de WHOOP el 14/10) y cada noche propia la mueve
  (antes empezaba en la 1.ª noche propia → base baja y recuperación +10–15). PulseApp 15→23/10: MAE 12,7 → 3,8. El sueño NO entra.
- Calificación sueño (17/12) = 29,605 + 0,41141·horas vs necesidad (máx 100) + 0,13487·eficiencia − 0,30085·R + 0,00489·R² (R = regularidad, mín. 31),
  REDONDEADO. 249 noches (export + API): MAE 1,88 → 1,51; export → API 1,92 → 1,27. Antes 0,281·h + 0,202·e + 0,288·r + 19,6 truncado.
  Es lo que muestra el anillo de Sueño del inicio. Regularidad = 100 − sd(hora de dormirse, 7 noches)/120·100.
- FC reposo = mediana de la ventana de sueño (cuadra con WHOOP: 58 vs 57, 59 vs 59).
- VFC (23/10, `NightMetrics`) = 0,07664 · m^1,6237, m = media del RMSSD de tramos de 2 min (≥60 RR, saltos >20 % fuera) de la ventana
  de sueño. NO depende de las fases (antes: tramos de profundo → 22→23 dio 87 vs WHOOP 97). 9 noches 15→23/10 con el código de la app:
  MAE 1,9 ms (máx 3,9), dejando una fuera 2,2; FCR (mediana) MAE 0,7. Arnés /home/claude/check/ftest9/V.kt.
  Al instalar: `DailyMetricsUpdater.recalcPastNightsOnce` (archivo `night_recalc_v1` / iOS `pulseapp_night_recalc`) rehace todos los días
  con pulso guardado; `NEW_METHOD_SINCE` = 2026-10-15.
  `BaselineProvider` solo usa VFC y respiración de días ≥ `NEW_METHOD_SINCE` para no mezclar escalas.
- Sueño (`SleepDetector`, ajustado 15/10 con la noche 14→15 vs WHOOP): 20:00–12:00, medias por minuto suavizadas 3 min,
  umbral 1,30 × media del 10 % más bajo, tolera 30 min por encima, hueco >10 min = desconexión, mínimo 90 min, la última
  ventana. Resultado: 23:20–07:24, 39 min despierto, 91 % (WHOOP 23:17–07:20, 42 min, 92 %). VFC de esa ventana ≈ 69 (WHOOP 69),
  FC reposo mediana 64 (WHOOP 64). Ciclo del día = desde que te duermes (o 00:00): esfuerzo y FC media solo de ese ciclo
  (antes usaba todo el archivo). `DailyMetricsUpdater` guarda la noche que TERMINA ese día (18:00 víspera → 14:00).
  `BaselineProvider` solo usa días con ≥ 3 h dormido. La media parte de 88 ms / 58,5 lpm (ver Recuperación).
- Necesidad de sueño = 470 min + 0,0386·strain^2,527 (30/10; antes max(0, strain−8)·6) + deuda. **Deuda (18/10, ajustada con 152 noches del export)** = max(0, (necesidad
  de esa noche − dormido) / 2) (`SleepPlanner.nextDebt`, MAE 1,5 min; la de antes ×0,7 sobre la base salía el doble). Sin dato esa noche: deuda/2.
  Hora de despertar editable (7:30 por defecto).
- **Regularidad (18/10, 145 noches del export)** = media de intersección/unión del tramo en cama de la última noche con cada una de las 3
  anteriores (eje desde las 12:00) × 100 − 7 (`Formulas.sleepConsistency(noches)`), MAE 4,9, 87 % a ±10. La de antes (sd de la hora de
  dormirse, 7 noches) tenía MAE 27. Ojo: esta semana WHOOP salió ~7 puntos por encima del export (92/89/64/76 vs J3 89/91/65/77 sin restar 7);
  revisar el −7 en la ronda grande.
- Calorías (30/10) = ritmo fuera de entrenos de WHOOP (1706/24 h, de tus días importados; si no, Mifflin) × (min transcurridos − min de actividades)/1440 + kcal de actividades (por zonas).
- VO2máx = 15,3 × FCmáx / FC reposo, se recalcula sólo los martes.
- **Estrés (5/11)**: un punto CADA MINUTO (IA de WHOOP), z = 4,029·(FC−FCRbase)/(FCmáx−FCRbase) + 0,307·ln(VFCbase/VFC) (base = la de
  BaselineProvider, EWMA ~14 días como dice WHOOP); estrés = 0,117 + 2,883·(1−e^(−max(z,0)^1,217)). Ajustado con el reparto diario de WHOOP
  (14 días, 21/10→4/11): error medio 6,5 → 4,2 puntos de % (sin actividad 11/15/4 → 7/6/3, sesgo del medio +15 → +2); dejando un día fuera 4,7;
  una semana → la otra 6,0 → 4,7 y 5,5 → 5,4. Código real (check/st05/SD2.kt, línea base de 14 días de WHOOP) = Python. Solo 1 min con 5 min
  y la curva de antes ya daba 5,4. StressBreakdown cuenta 1 min por punto; stress_days.csv v2.
- Estrés (23/10, SUSTITUIDO el 5/11): ventanas de 5 min, z = 3,4·(FC−FCRbase)/(FCmáx−FCRbase) + 0,2·ln(VFCbase/VFC); estrés = 0,3 + 2,7·(1−e^(−max(z,0))).
  Ajustado con la curva de WHOOP digitalizada de la captura (22/10 21:38 → 23/10 09:32, 135 ventanas): MAE 0,34 → 0,15. Estrés del sueño
  (alto/medio): 18/10 0/25 (WHOOP 0/25), 19/10 0/10 (0/10), 20/10 0/115 (25/104), 15/10 0/190 (~24/~200), 23/10 0/40 (alto 0 %).
  Gráfica: eje = últimas 24 h, se corta en huecos >15 min.
- Actividad automática: media 4 min >60 % FCmáx durante 8 min empieza; <55 % 5 min termina.
- SpO₂ es imposible offline (los canales rojo/IR no se muestrean a la vez). Las puntuaciones oficiales de WHOOP
  se calculan en su nube y no se pueden leer.

## Fases del sueño (16/10, `SleepStager.kt`)
Solo se ejecuta si esa noche hay `motion_minutes.csv` (≥60 % de los minutos de la ventana de `SleepDetector`); sin movimiento no se inventan fases.
- Despierto: minuto agitado = (≥10 s moviéndose o pasos) y pulso ≥ +6 lpm sobre la base local (percentil 33 de ±20 min), o ≥30 s de movimiento,
  o pulso ≥ +15 con giro/cambio de postura. Grupos con huecos ≤2 min, 1 min antes y hasta 2 después; vale si dura ≥3 min o el pulso sube ≥12.
- Profundo / REM: respecto a la MEDIANA LOCAL de ±45 min (quita la subida circadiana de VFC y la bajada de pulso) de pulso (mediana 5 min) y ln RMSSD
  (ventana 7 min, ≥40 diferencias RR). Profundo: ΔlnRMSSD ≥ 0,3·(progreso−0,5) y Δpulso ≤ −0,5; REM (17/10): ΔlnRMSSD ≤ −0,2 + 0,4·(progreso−0,5) y Δpulso ≥ 0.
  Sin REM en los primeros 45 min ni profundo en los últimos 45. Lejos (±2 min) de un despertar. Tramos <4 min → ligero.
- Calibración con 2 noches de WHOOP (14→15: despierto 42/ligero 266/profundo 120/REM 54; 15→16: 33/240/126/52, 9 despertares, eficiencia 93 %).
  Resultado 15→16 con movimiento: 34/236/125/52 min, 10 despertares, 92 %. Solo se ajustaron totales: no hay hipnograma minuto a minuto de WHOOP,
  así que la COLOCACIÓN de las fases no está validada. Referencia de tus 155 noches de WHOOP: ligero 298±52, profundo 100±16, REM 86±27, despierto 33±13
  (estas dos noches tuvieron más profundo y menos REM de lo normal, venían de gimnasio/fútbol).
- Recorte (17/10): la noche empieza en el primer tramo de ≥15 min sin despertar y acaba en el último minuto dormido
  (`trimBounds`). `MetricsCalculator`/`DailyMetricsUpdater` usan esa ventana para horas, FC reposo, VFC y respiración.
- Noche 16→17 (3.ª referencia, WHOOP 01:10–09:08: despierto 15 / ligero 206 / profundo 126 / REM 131, 7 despertares, 97 %,
  VFC 108, FCR 56, resp 13,1, recuperación 86). Antes: 00:22–09:11, 65/264/125/76, 15 despertares, 87 %, VFC 87, resp 8,2, rec. 72.
  Ahora: 01:11–09:08, 23/204/125/125, 9 despertares, 95 %, VFC 104, FCR 57, resp 12,6, recuperación 87.
  15→16 con el ajuste: 34/226/126/63 (WHOOP 33/240/126/52).
- Respiración (17/10): espectral, tramos de 2 min → RR a 4 Hz, sin tendencia, Hann, pico 0,1–0,5 Hz, mediana (≥10 tramos).
  La media móvil de 5 latidos de antes borraba la respiración (≈4–5 latidos por respiración).
- Inicio: `hrvText` nunca se rellenaba (VFC salía siempre "–"). Corregido 17/10.
- `MetricsCalculator.analyze` usa el resultado para tiempo despierto, dormido y eficiencia (si hay fases); `DailyMetricsUpdater` también.
  `SleepDetailActivity` muestra `HypnogramView` + 4 fases. `SleepPlanner.planForLastNight` = necesidad de la noche dormida con el esfuerzo de AYER.
- Movimiento por noche: ENMO NO sirve parado (el offset de calibración da 0–40 mg según la postura); usar `still_secs`, `gyro_dps` (suelo 1,4) y cambio de gravedad.
- AVISO horario: `hr_log.csv` guarda hora LOCAL sin zona; el 25/10/2026 (fin del horario de verano) la hora 02:00–03:00 se repite y esas lecturas se pisan.

## Protocolo WHOOP 5.0 (lo que funciona)
- Servicio `fd4b0001-cce1-4033-93ce-002d5875f58a`; órdenes a `fd4b0002` (write con respuesta);
  notificaciones en `fd4b0003/0004/0005/0007`. Suscribirse **de una en una** esperando `onDescriptorWrite`.
- Un único bond cifrado a la vez (modo emparejar: tocar la pulsera hasta LED azul). Tras el bond: cerrar GATT y reconectar.
  Comprobar `BOND_BONDED` antes de `createBond`.
- CLIENT_HELLO fijo: `AA0108000001E67123019101363E5C8D`.
- Trama: `[AA][01][declLen u16 LE][00 01][CRC16-Modbus de la cabecera] [0x23][seq][cmd][payload, relleno a 4] [CRC32 zlib LE]`.
- Opcodes usados: 3 TOGGLE_REALTIME_HR, 10 SET_CLOCK, 11 GET_CLOCK, 22 SEND_HISTORICAL_DATA, 23 HISTORICAL_DATA_RESULT,
  26 GET_BATTERY, 34 GET_DATA_RANGE, 63 SEND_R10_R11_REALTIME, 97 EXIT_HIGH_FREQ_SYNC, 0x78 SET_CONFIG, 81 START_RAW_DATA, 106 TOGGLE_IMU_MODE.
- **PROHIBIDO enviar** (destructivos): 25, 29, 32, 36, 37, 38, 45, 99.
- **Acelerómetro**: START_RAW_DATA (81, payload `[0]`) y luego TOGGLE_IMU_MODE (106, payload `[1,1]`).
  Llega 1 mensaje tipo 43 por segundo (1244 bytes, troceado 5×244+24 en fd4b0005):
  - [11..12] contador u16 · [15..18] hora unix · [22..23]=100 muestras · [24..25] válidas · [26..27]=3
  - [28..627] acelerómetro 100 X, 100 Y, 100 Z (int16 LE), **4096 = 1 g**, ±8 g
  - [628..639] sub-cabecera giro · [640..1239] giroscopio 100 X/Y/Z, **16,4 = 1 °/s**, ±2000 °/s
  - [1240..1243] CRC32 de [8..1239]. `-32768` = muestra no válida.
  - Gasta 1,5–2,3× batería. **PARAR: 106 con `[1,0]` (revisión 1 + apagado, formato de goose). Con `[0,0]` responde "código 0" (revisión no válida) y el movimiento SIGUE llegando (comprobado 7, 8 y 9/11; lo del 16/10 fue casualidad). La 63 da "fallo" en la 5.0 y la 82 "código 0".**
- **Historial (14/10, basado en los proyectos abiertos goose y noop, que ya descargan la 5.0)** — en `WhoopBackgroundService`:
  conexión: HELLO → SET_CLOCK (10, **8 bytes** [unix u32][0×4]; si no, la pulsera cree que perdió la hora y no entrega
  historial) → GET_CLOCK (11, vacío) → EXIT_HIGH_FREQ_SYNC (97,[0]) → orden 3 [1] → a los 1,5 s SEND_HISTORICAL_DATA (22,[0]),
  y repetir cada 15 min. Tramas: tipo en [8], seq/versión en [9], clase en [10]. METADATA 49 (o 56, clase u16 en [10..11]):
  1 START, 2 END, 3 COMPLETE. Confirmar cada END con HISTORICAL_DATA_RESULT (23) payload `[01] + frame[21..29)`.
  Lo confirmado la pulsera lo da por entregado → la app de WHOOP ya no lo tiene: por eso `ackMode` (−1 sin decidir,
  0 WHOOP conserva, 1 PulseApp descarga todo), se pregunta con `AckModeDialog`. Sin confirmar solo llega el 1.er bloque.
  Reensamblado genérico por característica (AA 01 declLen; total = declLen+8). 43/51 = IMU. 36/38 respuestas (cmd [10], resultado [12]).
  Orden 63 SEND_R10_R11_REALTIME [0]/[1] = parar/activar el chorro crudo (IMU). `buildCommand` rechaza las órdenes prohibidas.
  **Prueba real 14/10 19:11–19:19 (modo "WHOOP conserva")**: SET_CLOCK/GET_CLOCK/97/3/22 → OK; orden 63 → "fallo" (no existe
  en la 5.0). Historial: START (49, clase 1) → registros v18 de 124 B (hora @15 real, FC @22 correcta, nRR @23 = 0: sin RR)
  → END (clase 2) repetido cada ~2,5 s esperando la confirmación. El 1.er bloque solo trae **15–22 s** y empieza donde se
  quedó la app de WHOOP del iPhone (19:10:29): sin confirmar, el modo "WHOOP conserva" no sirve para rellenar huecos.
  Tiempo real propietario tipo 40 (32 B, 1/s): hora @10, **FC @16** (verificado contra 2A37); se usa de respaldo.
  **Modo confirmar probado 14/10 19:41**: 36 bloques (≤60 registros cada uno) y COMPLETE en 11 s, 1852 registros 19:10→19:41.
  Después la app de WHOOP del iPhone NO tenía ese tramo → confirmar = WHOOP pierde esos datos (confirmado).
  Aparecen también registros de historial versión 26 (88 B) sin descifrar. Zonas de actividad daban 0 (se truncaba cada
  segundo a 0 min) → corregido. FC reposo del día sin noche = vacía (antes salía la diurna, 74).
- Registro bio v18 (tipo 47): hora @15, FC @22, nRR @23, RR @24.., gravedad f32 @45/49/53, temp piel u16/128 @73.

## Prueba del acelerómetro (14/10, 12:15–12:22)
Quieto → 0 pasos, ENMO ≈0–5 mg; andando ~2 min → 153 pasos (≈90/min, real ≈175), ENMO 90–220 mg;
brazo fuerte → 91 pasos falsos, ENMO 700–2700 mg, picos 8 g. Código verificado en JVM con el archivo real.

## Diseño (rediseño oct-2026, aprobado)
Maqueta aprobada: artefacto "PulseApp rediseño" (Inicio, Sueño, Esfuerzo, Salud, Recuperación, Estrés, Sobre mí).
- Colores en `colors.xml` (convertidos desde OKLCH): fondo #0F1519, tarjeta #1B2126, elevada #292F33, pista #33393E,
  verde #00F88A, ámbar #F9C718, rojo #F04C55, sueño #8FB3D2, esfuerzo #02A9F7, texto #F4F5F6 / #95999D.
  Fases de sueño: stage_awake/rem/light/deep. Zonas: zone1..zone5.
- Fuentes en `res/font`: Barlow Condensed (números y etiquetas en mayúsculas, 0,14 de espaciado) + Archivo (texto).
- Estilos: TitleLabel, BigNumber, StatNumber, LargeTitle, SectionTitle, RowText, Caption, PillButton, TabItem.
- Tarjetas radio 16 (`bg_card`), tarjeta de estrés radio 20 (`bg_card_elevated`), barra inferior flotante + botón Coach.
- Números con coma decimal. Umbrales: recuperación ≥67 verde, 34–66 ámbar, <34 rojo; estrés <1 bajo (azul), 1–2 medio (verde), ≥2 alto (ámbar).
- Hecho: Inicio, Salud (`HealthActivity`, nueva), Sueño, Esfuerzo (`ActivitiesListActivity`), Recuperación, Estrés y Sobre mí.
  Piezas compartidas en `Ui.kt` (barra inferior `include_tab_bar`, cabecera `include_detail_header`, barras apiladas,
  barras de 7 días, filas de lista). Pestañas: Inicio · Salud · Sueño · Esfuerzo + botón Coach.
- Pendiente de diseño: hipnograma de 4 fases en Sueño (cuando exista el clasificador), EditSession y la pantalla experimental.
- Firma: `app/debug.keystore` fijo (contraseña `android`) para que cada APK se instale encima sin perder datos.

## Método de calibración con WHOOP (acordado 17/10)
- Objetivo: que PulseApp dé lo mismo que WHOOP SIN que el usuario tenga que mandar datos. No ajustar para que "una noche" cuadre.
- Cada noche que manda (hr_log, motion_minutes, capturas de WHOOP) se guarda como referencia; todo cambio se valida contra TODAS
  las noches a la vez (error medio por métrica) y solo se acepta si mejora el conjunto. Se cambian reglas generales, no casos.
- No sacar versión cada día: juntar ~7–10 noches variadas (descanso, deporte, acostarse tarde, desvelos) y hacer UNA ronda grande.
- Criterio para dar por cerrado: errores medios dentro de lo que WHOOP varía de por sí (aprox. horas ±10 min, fases ±15 min,
  VFC ±5 ms, FC reposo ±1, recuperación ±5 puntos). Después: igualar el aspecto/pantallas a la app de WHOOP.
- Noches de referencia hasta ahora: 15→16 (deporte la víspera), 16→17 (deporte la víspera). 14→15 sin movimiento.
- **17→18 (4.ª referencia, sábado tranquilo)**: WHOOP 01:06–09:04, dormido 7:30, cama 7:58, despierto 0:28 / ligero 4:03 / profundo 1:47 / REM 1:40,
  13 despertares, 94 %, VFC 98, FCR 56, resp 13,3, necesidad 8:29 (7:50 + 0:02 + deuda 0:37), horas vs necesidad 88 %, regularidad 76 %,
  calificación 85 %, estrés del sueño alto 0 % (0:00/0:25/7:34), recuperación 78 % (medias WHOOP 30 d: VFC 94, FCR 58).
  PulseApp Android: 01:02–09:04, 7:27, cama 8:02, 0:35/4:05/1:55/1:27, 12 desp., 92 %, VFC 99, FCR 57, resp 12,9 → crudo casi igual.
  Porcentajes: necesidad 8:56 (deuda 1:06) → 83 %, regularidad 61 %, calificación 79 %, recuperación 84 % (sin línea base propia: solo hay
  2 noches ≥17/10 → referencia genérica 86/59), estrés alto 2 %. Con deuda y regularidad nuevas: ≈ 89 % / 71 % / 83 %.
  Archivos: hr_log_14.csv, motion_minutes_2.csv, whoop_bio_log.csv (subidos 18/10).
- **18→19 (5.ª referencia, domingo tranquilo, acostarse pronto, noche larga)**: WHOOP 22:36–07:48, dormido 8:34, cama 9:11,
  despierto 0:37 / ligero 4:31 / profundo 1:51 / REM 2:12, 13 despertares, 94 %, VFC 103, FCR 52, resp 13,2, necesidad 8:21
  (7:50 + 0:02 + deuda 0:29), horas vs necesidad 100 %, regularidad 66 %, calificación 85 %, estrés 0:00/0:10/9:04, recuperación 77 %.
  PulseApp (iPhone, compilación con deuda/regularidad nuevas): 22:37–07:47, 8:32, cama 9:10, 0:38/6:00/1:11/1:21, 14 desp., 93 %, VFC 104,
  FCR 53, resp 12,9, necesidad 8:16 (+0:00 + deuda 0:26), 100 %, regularidad 63 %, calificación 84 %, estrés 0:00/0:15/9:00,
  recuperación 88 % (aún referencia genérica; con la línea base de 17 y 18 saldría ≈75 %). Android da las mismas fases (38/360/71/81).
  **Fallo claro: fases.** Profundo −40 min y REM −51 min (todo va a ligero). Las otras 3 noches con movimiento cuadran a ±15.
  Hipótesis para la ronda grande: noche más larga y temprana → la mediana local ±45 min y los umbrales por "progreso" no encajan.
  Archivos: hr_log_15.csv (contiene desde el 14/10, sirve para TODAS las noches), motion_minutes_3.csv (desde el 14/10), whoop_bio_log_1.csv.
  Arnés: /home/claude/check/ftest5/A.kt (fases de todas las noches de referencia de una vez).
- **19→20 (6.ª referencia, 2 h de entrenamiento funcional la víspera, esfuerzo WHOOP 12+)**: WHOOP 23:11–07:29, dormido 7:47, cama 8:18,
  despierto 0:31 / ligero 4:52 / profundo 1:41 / REM 1:14, 13 desp., 96 %, VFC 78, FCR 62, resp 13,4, necesidad 8:28 (7:49 + 0:39),
  horas vs necesidad 92 %, regularidad 73 %, calificación 82 %, estrés 0:25/1:44/6:09, recuperación 45 %.
  PulseApp iPhone: 00:50–07:29, 5:53, 0:46/4:17/0:54/0:42, 15 desp., 88 %, VFC 91, FCR 58, resp 13,2, necesidad 8:19 (+0:29), 70 %,
  regularidad 69 %, calificación 76 %, recuperación 56 % (ya con línea base propia).
  **Dos fallos generales encontrados y corregidos (20/10, Android + iOS):**
  1. `MetricsCalculator.analyze` usaba las últimas 30 h → entraba el final de la noche anterior, el umbral bajaba (64 vs 69) y el inicio
     dependía de la hora de abrir la app (00:50 a las 08:19; 00:00 desde las 18:00). Ahora: desde las 18:00 de ayer, como DailyMetricsUpdater.
  2. Tras entrenar, el pulso siguió en 75 la primera hora dormido (quietud total desde 23:11) y el detector, solo pulso, empezaba a las 00:00.
     Nuevo `SleepStager.extendOnsetByStillness` (dentro de stageNight): hacia atrás, ráfagas ≤5 min/≤12 pasos + tramos de quietud total
     (≥50 s quieto, giro <3, 0 pasos) ≥15 min. 19→20 → 23:12, 52/303/79/63; las otras 4 noches con movimiento salen IGUAL.
  Pendiente: con el inicio bien, despierto 52 (WHOOP 31) y profundo 79 (WHOOP 101): el pulso alto tras entrenar confunde las fases.
- **Doble conexión (19/10, descubierto por el usuario)**: con la app de WHOOP del iPhone conectada a la vez que PulseApp (sin desvincular),
  las dos funcionan toda la noche. PulseApp recibe las respuestas de las órdenes de WHOOP (34, 22, 23, 20, 66, 115, 116) y TODO el historial
  que descarga la app de WHOOP cada 10 min ("Historial completo: ~600 registros"), y ahora los registros v18 traen RR (27 048 de 30 715)
  y temperatura de piel. Lo confirma la app de WHOOP, así que WHOOP no pierde nada. Es el modo recomendado.
  Archivos: hr_log_16.csv, motion_minutes_4.csv, whoop_bio_log_2.csv. Arnés: /home/claude/check/ftest6/B.kt.

- **20→21 (7.ª referencia, sofá 22:00–23:10 y desayuno sentado 08:04–08:11)**: WHOOP (API) 23:14:53–07:39:53, cama 8:25, dormido 8:02,
  despierto 23 / ligero 259 / profundo 98 / REM 126, 15 desp., 96 %, resp 13,4, necesidad 8:33 (7:50+0:23 esfuerzo+0:21 deuda), calificación 90,
  regularidad 82, recuperación 73 (VFC 91,7, FCR 54). PulseApp iPhone: 22:14–08:12, 8:48, 1:10/5:23/2:13/1:12, rec. 57 (VFC 88 vs base 99).
  **Causa**: en el sofá el pulso (62–70) estaba tan bajo como dormido y el detector solo mira pulso; al desayunar sentado, igual.
  **Arreglo (21/10, Android + iOS)**: `SleepStager.motionBounds` sustituye a `extendOnsetByStillness`. Minuto quieto = ≥50 s quieto, giro <2,5, 0 pasos
  (dormido el giro está en 1,3–1,7; en el sofá 3–10). Ancla = primer tramo quieto ≥15 min (tolera 1 min suelto) que llega a la ventana del pulso;
  inicio = hacia atrás saltando giros (≤5 min, ≤12 pasos) hasta el primer tramo ≥15; fin = último tramo ≥15 que empieza antes del fin del pulso
  (si hay movimiento grabado después) + ratos quietos separados por ≤2 min de giros (≤15 pasos). Resultado (inicio/fin vs WHOOP):
  16 23:55–07:25 (23:54–07:25), 17 01:11–09:08 (01:10–09:08), 18 01:02–09:05 (01:06–09:04), 19 22:37–07:48 (22:36–07:48),
  20 23:12–07:30 (23:11–07:29), 21 23:11–07:37 (23:14–07:39) → todas ±4 min. 20→21: 24/297/121/64, dormido 8:02 (WHOOP 8:02).
  Recuperación 57 vs 73: la línea base de VFC (4 noches nuevas, incluida la 19→20 con 91 vs WHOOP 78) sale alta (99 vs ~94 de WHOOP). Se
  corregirá sola con más noches bien recortadas. iOS: en "Sobre mí" faltaba el campo FC máxima → añadido; cambiarla rehace las actividades.

- **Reunión quieto 9:30–11:29 tomada como noche (21/10, versión antigua)**: `SleepDetector.detect` cogía la ÚLTIMA ventana de pulso bajo.
  Ahora elige la ventana con más minutos entre 00:00 y 06:00 (si ninguna, la más larga). Las 6 noches de referencia salen igual; con una
  reunión simulada de 2 h a pulso 60–65 elige la noche (arnés /home/claude/check/ftest8/M.kt).

- **Noche hasta las 15:00 y siestas (21/10, Android + iOS)**. Export: noches de 22:36 a 00:02 de inicio y despertares hasta 14:26; 17 siestas
  (21–151 min, casi todas 14:20–18:30, una 11:09–13:41). Cambios: `SleepDetector.isNightHour` 20:00–15:00, `analyze` y `DailyMetricsUpdater`
  hasta las 15:00. `Formulas.detectNaps` (en `AutoActivityScanner`): tramo quieto (≥50 s, giro <2,5, 0 pasos, tolera 2 min) ≥20 min que empieza
  10:00–21:00 con pulso mediano ≤ FCR+12 → actividad "Siesta" (esfuerzo 0, kcal 0). `SleepPlanner.computeTonightPlan` resta las siestas de hoy
  de la necesidad (como `need_from_recent_nap` de WHOOP). Sin movimiento grabado no se detectan siestas. Por validar con una siesta real.
  Validado 21/10 con hr_log_19 + motion_minutes_7 (arnés /home/claude/check/ftest8/N.kt): sofá 20/10 20:20–22:05 (giro 3–10, solo ratos
  quietos sueltos) y reunión 21/10 9:30–11:29 (giro mediano 6,5, FC 65) → NINGÚN tramo quieto ≥20 min, no salen como siesta. Con todo el
  código nuevo: a las 23:00 del 20/10 la noche mostrada es 19→20 23:12–07:30 (no el sofá) y a las 13:30 del 21/10 es 23:11–07:37, 8:02 (WHOOP 8:02).

- **RONDA GRANDE de fases (22/10, 7 noches con movimiento 16→22/10)**: 21→22 WHOOP (API) 23:13–07:18, 39/273/112/63, VFC 85,2, FCR 56,
  resp 13,4, calificación 91, regularidad 88, recuperación 54; PulseApp iPhone 23:22–07:17, 31/360/61/23 (REM 23!), VFC 96, rec. 70.
  Ajuste conjunto con /home/claude/check/tune (copia de SleepStager con parámetros variables + búsqueda en rejilla, VFC con NightMetrics):
  LOCAL_WINDOW 91→61, DEEP_HRV 0→−0,05, DEEP_HRV_SLOPE 0,3→0, DEEP_HR −0,5, REM_HRV −0,2→−0,1, REM_HRV_SLOPE 0,4→0,3, REM_HR 0→−1.
  Error medio (7 noches): ligero 34→14 min, profundo 21→16, REM 28→13, VFC 4,3→4,3 ms. 21→22 ahora 31/284/91/69, VFC 91 (WHOOP 85).
  Por noche (P vs W): 16 34/245/93/78 vs 33/240/126/52 · 17 23/249/91/114 vs 15/206/126/131 · 18 35/250/109/89 vs 28/243/107/100 ·
  19 38/273/109/131 vs 37/271/111/132 · 20 52/271/90/85 vs 31/292/101/74 · 21 24/270/103/109 vs 23/259/98/126 · 22 31/284/91/69 vs 39/273/112/63.
- **RONDA de esfuerzo (22/10)**: con los 10 entrenos de la API (zonas exactas) WHOOP da mucho menos a los ratos largos en zona 0–1 (pickleball 8,7,
  fútbol 21/10 8,8) y SUMA carga muscular a funcional/fuerza ("cardio 50 % / muscular 50 %"). Nueva curva (Android + iOS): carga = Σ min·r·e^(8,41·r),
  r = reserva de FC, sin umbral; esfuerzo = 1,47·ln(1+carga/4,97) + 2,72 si `Formulas.isStrength(tipo)` (funcional/fuerza/crossfit/gimnasio/pesas).
  Error medio con zonas de la API 3,5 → 0,7 (1,4 dejando uno fuera). Segundo a segundo (ventanas de WHOOP): func 19/10 12,6 (11,5), func 20/10 13,3
  (12,6), func 21/10 10,6 (11,1), fútbol 21/10 9,7 (8,8; antes 13,4). Día (bono si hubo fuerza ese día, en HomeData y DailyMetricsUpdater):
  20/10 13,3 (12,7), 21/10 12,8 (13,3). Las actividades "Sin clasificar" NO llevan el bono hasta ponerles el deporte. `act_recalc` = 2 rehace todo.
  Los días ya guardados conservan el esfuerzo antiguo.
- **Esfuerzo v2 (22/10, tras la queja del usuario: el bono fijo dejaba func 19 y 20/10 PEOR que antes)**: la carga muscular entra en la misma curva,
  proporcional a la duración: esfuerzo = 2,014·ln(1 + (carga + 50·min de fuerza)/10,418), carga = Σ min·r·e^(6,694·r). Comparado con la fórmula
  de antes, TODOS los entrenos quedan mejor o igual: func 19/10 11,6 (WHOOP 11,5; antes 11,7) · func 20/10 12,0 (12,6; 11,9) · func 21/10 11,4
  (11,1; 10,4) · fútbol 21/10 9,8 (8,8; 13,4) · fútbol 14/10 11,9 (12,6; 14,6) · fútbol 15/10 10,3 (9,6; 13,4) · fútbol 19/10 12,2 (12,8; 15,4) ·
  func 15/10 manual 11,9 (12,1; 11,3) · pickleball 9,3 (8,7; 13,9) · paseo 3,3 (4,1; 5,2). Error medio 2,2 → 0,56 (dejando uno fuera 0,94).
  Día: `Formulas.addStrength(esfuerzo, minutos de fuerza del día)`; 20/10 12,1 (12,65), 21/10 12,2 (13,3). `act_recalc` = 3.
  El "50" topa en el límite de la búsqueda: con solo 4 funcionales no se puede separar bien; revisar con más entrenos.
- Detección: inicio = primer minuto del tramo elevado (≥26 % reserva). Funcional 21/10 → 18:27:00–19:17:59 y zonas 23:25/26:39/0:53, EXACTO a WHOOP
  (18:27–19:17, 23:24/26:42/0:53); 19/10 y 20/10 siguen exactos. Fútbol 21/10: WHOOP 20:19–22:07 (incluye 20 min de espera con pulso 70–80 y sin
  movimiento grabado), PulseApp 20:42–22:03; kcal 432 vs 421.
- Archivos que hacen falta cada día: SOLO hr_log.csv y motion_minutes.csv (WHOOP sale de la API). service_log solo si hay problemas de conexión.

- **22→23 (8.ª referencia, fútbol 22:02–23:30 la víspera)**: WHOOP 00:29–08:05, 24/245/102/84, VFC 97,4, FCR 57, resp 13,2, recuperación 70,
  calificación 83 (77/78/96/0). PulseApp (versión del 22/10): 00:30–08:05, 31/276/78/70, VFC 87, FCR 57, resp 12,3, recuperación 58, calificación 80.
  Arreglado (23/10): VFC 95,5, recuperación ≈71–72, estrés (ver Fórmulas). Fases: profundo −24 (pendiente). Reajustar fases con 8 noches no
  mejora todo a la vez (lo mejor: L 11,5/D 17,9/R 16,8 vs actual 16,4/16,6/12,9) → no se toca; hace falta un cambio de estructura.
- **Esfuerzo 22/10 (pendiente de ronda)**: funcional 18:07–18:42 WHOOP 8,6 (zonas 0–1) → PulseApp 10,5 como funcional; fútbol 22:02–23:30 WHOOP 15,1
  → 13,8; día WHOOP 16,25 → 14,2; mañana 23/10 00:29–08:06 WHOOP 2,6 → 1,9. Candidata: carga = Σ min·(r·e^(4,886 r) + 0,1134),
  esfuerzo = 4,932·ln(1 + (carga + 12,12·min fuerza)/95,6): 13 de 14 casos mejor (MAE 0,83 → 0,40), pero el paseo 17/10 (solo por zonas) baja
  3,3 → 1,2 (WHOOP 4,1). No se aplica hasta tener paseos/actividad suave con pulso segundo a segundo. Script scratchpad v/str5.py.

- **Método de VFC que describe la IA de WHOOP (23/10)**: media ponderada de varios tramos de SWS con más peso al último. Probado con
  NUESTRAS fases (arnés ftest9/W.kt, 9 noches): profundo ponderado MAE 4,5 calibrado (6,2 dejando una fuera), último SWS 6,4, ×2/×3 al último
  5,4/6,4, tramos más estables 2,9–3,3 → todos peores que el método actual (media de tramos de 2 min, 1,9 / 2,4). Nuestras fases no
  coinciden minuto a minuto con las de WHOOP; revisar cuando las fases estén afinadas.
- **Importar historial de WHOOP (23/10, Android `WhoopImport.kt` + iOS `Core/WhoopImport.swift`, Más → "Importar historial de WHOOP")**:
  zip del export (lector de zip propio en iOS con Compression) o CSV sueltos. Ciclo con noche → fila del día de la vigilia (hasta AYER), con
  VFC/FCR/sueño/fases/resp/esfuerzo/kcal + notas oficiales (recuperación, calificación, regularidad, necesidad) que HomeData muestra tal cual
  en esos días. Entrenos (zonas por %) y siestas → actividades; WHOOP manda en solapes. Copia de lo sustituido en whoop_import_backup_*.csv/json.
  `whoop_import_until` (prefs) → `BaselineProvider.sameScale` cuenta esos días; recalcAllOnce de actividades y el recálculo de noches no los
  tocan. Export del 23/10: 199 días (07/04 → 22/10), 246 entrenos, 21 siestas. Con ese historial la línea base es VFC 88 / FCR 57,6 y la
  noche 22→23 daría 71 (WHOOP 70).

- **Hipnograma de WHOOP minuto a minuto (23/10)**: en la app de WHOOP, Sueño → "El sueño de anoche" muestra 4 barras (despierto/ligero/
  profundo/REM) sobre el tiempo en cama. Se leen de las capturas (pista x = 64…764 en 828 px de ancho, o ×ancho/828; tramo sólido = máx canal >100;
  inicio/fin en cama de get_sleeps). Validado con las horas que leyó el usuario a mano (±1 min). Datos de 8 noches 16→23/10 en
  /home/claude/check/hyp (lab.pkl = etiqueta WHOOP por minuto; scripts dig*.py, feat*.py, model*.py).
  - Método actual de fases: solo 49 % de minutos en la misma fase que WHOOP; del profundo de WHOOP acierta ~20–40 %. WHOOP pone el profundo en
    las primeras 3–4 h y el REM al final; PulseApp ponía profundo a las 5–7 h. Rasgos que separan (medias): profundo = pulso muy estable
    (sd 2,1 vs 3,6 ligero), 118 min sin moverse, progreso 0,23; REM = pulso +3,3 sobre la mediana local, ln RMSSD −0,25, poco después de moverse.
  - **APLICADO (23/10, a petición del usuario: el REM solo es visual)**: `SleepModel.kt` / `Core/SleepModel.swift` + `sleep_model.json`
    (Android `app/src/main/resources`, iOS `Resources`). `SleepStager.stage` usa el modelo para ligero/profundo/REM y las REGLAS de antes
    para despierto (las capturas pierden los despertares de 1 px: el modelo solo daba 3–4 despertares). Kotlin = Python en 3903/3903 minutos
    (ftest11/P.kt); Swift se comprueba en CI (`ios/Tests/main.swift`, paso "Comprobar el modelo de fases"). Dentro de muestra con el pipeline
    de la app: 16 34/234/129/53 (W 33/240/126/52) · 17 23/197/116/141 (15/206/126/131) · 18 35/258/89/101 · 19 38/278/104/131 · 20 52/278/95/73
    · 21 24/262/99/121 · 22 31/260/120/64 · 23 31/248/97/79 (W 24/245/102/84). Si no carga el modelo, vuelven las reglas.
    Reentrenar con más noches: check/hyp (dig2.py para leer capturas, lab.py, feat*.py, final.py exporta el modelo y ref_out.json).
  - Candidato (aplicado arriba): árboles (HistGradientBoosting 150×prof. 3, 17 rasgos de pulso/VFC/movimiento/tiempo) + Viterbi (permanencia 0,9)
    + sesgo por fase; validación dejando cada noche fuera: acuerdo 81 % (actual 49 %), MAE totales D/L/P/R 8,8/18,2/16,6/22,6 frente a
    12,4/14,9/18,0/12,2 del actual (ajustado SOBRE esas noches). REM total peor (noches 16 y 18: +42/+34) → no se aplica hasta mejorar el REM
    con más noches etiquetadas.
  - VFC con las fases EXACTAS de WHOOP: último profundo sin calibrar MAE 9,8; profundo ponderado calibrado (dejando una fuera) 1,9 = igual que el
    método actual. Conclusión: la VFC actual ya está al nivel posible con nuestros RR; la diferencia restante viene del reprocesado de WHOOP en la nube.

- **23→24 (9.ª referencia, noche larga 23:47–11:03, en cama 11:15)**: WHOOP dormido 10:57, 18/418/107/132, 9 despert., 97 %, VFC 91,9, FCR 57,
  resp 13,2, calificación 83 (100/58/97/0), recuperación 60. PulseApp (versión 23/10): 00:02–11:13, 10:37, 34/417/63/157, VFC 101 (+13,9 % sobre
  88,7), FCR 57, resp 12,9, calificación 83 (100/57/94/0), recuperación 76.
  **Cambios 24/10 (Android + iOS):**
  - VFC = media ponderada del RMSSD de los tramos de PROFUNDO (≥5 min) de las fases del modelo → 7,9966·p^0,55945 (NightMetrics.deepHrv);
    sin fases o <10 min de profundo → método de toda la noche. 9 noches con fases del modelo entrenado SIN esa noche: MAE 1,5 (toda la noche:
    3,3; con 9 noches la noche larga 24 daba +9). Con el pipeline de la app (10 noches): MAE 1,52, 24 → 94 (WHOOP 92). Con las fases EXACTAS de
    WHOOP: 1,7. Recálculo de noches v2 (`night_recalc_v2` / iOS 2) que ya NO toca los días importados de WHOOP (antes el import lo bloqueaba).
  - Modelo de fases reentrenado con 9 noches (sesgo 1,5/0/−0,3/0,3). Validación dejando fuera: 24 72 % (profundo 74/110), resto 77–90 %.
  - Inicio: ONSET_RUN y tramo quieto previo 15 → 10 min. 24 empieza 23:48 (WHOOP 23:47); las otras 8 noches salen igual.
  - Recuperación con los valores EXACTOS de WHOOP del 24: la fórmula da 67 (WHOOP 60); 22/10 61 (54), 23/10 73 (70). Probado añadir
    respiración, calificación, horas, temperatura, SpO2, esfuerzo de ayer: nada mejora (CV 4,84–4,91). Error propio de la fórmula ±5–7.

- **Esfuerzo v3 APLICADO (24/10, a petición del usuario antes del partido)**: carga/min = r·e^(5,0047 r) + 0,0951, esfuerzo =
  4,2522·ln(1 + (carga + 13,206·min fuerza)/68,867), máx 21 (`Formulas.trimp/strainFromTrimp`, Android + iOS). 15 casos: MAE 0,35, dejando
  uno fuera 0,50; fútbol 23/10 7,6 (WHOOP 7,6; antes 8,9). Paseo 17/10 (por zonas) 1,4 vs 4,1 → revisar con un paseo grabado.
  `act_recalc` = 4 rehace las actividades (no las importadas); `night_recalc_v3` / iOS 3 rehace los días medidos por PulseApp.

- **24→25 (10.ª referencia, fútbol 19:02–21:08 esfuerzo 18,4 + 2 paseos la víspera, CAMBIO DE HORA)**: WHOOP (API) 23:54:27Z–08:47:39Z
  (01:54 CEST–09:47 CET), cama 8:53, 23/303/133/75, 11 despertares, 96 %, VFC 70,6, FCR 61, resp 13,4, calificación 81 (96/57/96/0),
  recuperación 37. PulseApp iPhone (versión 24/10): 01:54–09:48, 15/297/135/87, 97 %, VFC 86, FCR 61, resp 12,9, calificación 82, rec. 59.
  **Cambio de hora**: la hora 02:00–03:00 se escribió dos veces seguidas (líneas 553719–557319 verano, 557320–560919 invierno) y al leer
  se quedaba solo la 1.ª pasada → se perdía 1 h de la noche. **Arreglo (25/10, Android `HrTime.kt` + iOS `TimeUtil.logTimestamp/lineMillis`)**:
  a menos de 2 h de un cambio de hora se escribe el desfase ("2026-10-25T02:30:00+01:00"); todos los lectores lo respetan (sin él, hora
  local como siempre). Una vez al arrancar (`DataStore.repairDstOnce` / `HrLog.repairDstOnce`, marca `dst_repair_v1`): en la hora repetida
  sin desfase, cuando la hora vuelve atrás ≥30 min empieza la 2.ª pasada → se reescriben esas líneas con su desfase (copia en
  hr_log_antes_cambio_hora.csv). Probado con el archivo real: 7200 líneas marcadas, las 590 806 horas iguales a la corrección a mano.
  CI de iOS: paso "Comprobar el cambio de hora" (`ios/Tests/dst/main.swift`). Arnés: check/dst/T.kt; archivo arreglado check/dst/hr_log.csv.
  **VFC (25/10)** = media de los dos métodos (profundo y toda la noche). 25: profundo 86→(arreglado) 82, toda la noche 66, WHOOP 71 → 74.
  11 noches con el pipeline de la app: MAE 2,4 → 1,6 (máx 5,3, la noche larga 24: 97 vs 92). `night_recalc_v4` / iOS 4.
  **Esfuerzo v4 (25/10)**: con los 2 paseos del 24/10 segundo a segundo (WHOOP 4,85 y 4,61 casi todo zona 0; v3 daba 2,8/2,4) →
  carga por minuto propia para paseos: `Formulas.muscleMinutes(tipo, min)` = fuerza min, paseo min·4,38/14,61. Constantes 4,530 / 90,43 /
  5,162 / base 0,1209 / fuerza 14,61 / paseo 4,383. 18 casos: MAE 0,57 → 0,21 (LOO 0,46); fútbol 24/10 18,4 (WHOOP 18,4). Solo si la
  actividad es "Caminar"/"Paseo". `act_recalc` = 5. Script scratchpad v7/str7.py.
  **Fases como WHOOP en Sueño (25/10)**: tocar una fase la marca (círculo relleno), su barra muestra dónde cae en la noche y la gráfica de
  pulso se pinta de su color en esos tramos; "Rango típico" cambia a las barras de totales. Las fases de cada noche se guardan en
  sleep_stages.csv (`SleepStagesStore`, al calcular cada día; el recálculo v4 rellena las noches pasadas). Capturas de WHOOP de la noche
  25 en check/hyp/n25 (para reentrenar fases).

- **Detección de actividades 25/10 (fútbol 24/10 cortado)**: PulseApp guardó "Sin clasificar" 19:02–19:25 (WHOOP fútbol 19:02–21:07), una
  "siesta" 10:47–11:12 (era el final de la noche) y no vio los 2 paseos. Causas y arreglos (Android `Formulas`/`AutoActivityScanner`, iOS igual):
  1. El pulso del partido llegó tarde (historial) → el escáner vio un hueco, lo dio por terminado y luego no se solapa → nunca se alargaba.
     Ahora: hacen falta ≥ 5 min de pulso en los 10 min siguientes al fin (o ≥ 1 h); y una automática NO editada que la detección encuentra
     más larga se alarga (unión). Editar las horas quita la marca automática.
  2. Con todo el pulso, el fin salía 21:48 (la regla de "vuelve a subir" seguía en los paseos). Con movimiento: ≥ 10 min quieto (< 10 pasos,
     giro < 40) tras el último minuto intenso = fin → 21:07. Los otros 7 entrenos con datos salen igual.
  3. Paseos (`detectWalks`): minuto ≥ 30 pasos, pausas ≤ 10 min, ≥ 12 min, ≥ 8 min andando, ≥ 40 pasos/min, FC media ≥ 26 % reserva → tipo
     "Caminar". 14–25/10: solo los dos de WHOOP (21:26–21:48, 22:20–22:50); el paseo de 92 min a FC 86 y la vuelta a casa (FC 97) no.
  4. Siesta: si en las 3 h de antes hay < 5 min andando (con ≥ 60 % de movimiento grabado) es el final de la noche, no siesta.
  Una vez al instalar (`act_rescan` 1 / iOS `pulseapp_act_rescan`): se repasan 7 días (alarga el fútbol, añade paseos, borra la siesta falsa).
  Sin detectar aún: funcional 22/10 (WHOOP 18:07–18:41, solo 3 min intensos). Arnés check/act25 (D2.kt, proto.py).

- **25→26 (11.ª referencia, domingo tranquilo, primera noche en horario de invierno)**: WHOOP (API) 22:42:53–07:17:06, cama 8:34,
  28/325/106/56, 7 despertares, 95 %, VFC 109,4, FCR 56, resp 13,4, calificación 85 (100/66/95/0), recuperación 90 (medias WHOOP 30 d:
  VFC 92, FCR 58). PulseApp iPhone: 22:43–07:24, 38/332/73/78, 92 %, VFC 111 (+26 % sobre 88), FCR 56, resp 13,5, calificación 81
  (100/54/92/0), recuperación 86.
  **Regularidad 54 vs 66 → WHOOP la mide SIN el cambio de hora** (check/reg/r.py, con las horas de WHOOP de 12 noches: en hora local
  26 da 54 = PulseApp; en hora "de invierno" fija 67; error medio 4,7 → 3,5 con el −7). `Formulas.standardNight(fecha, ini, fin)` (Android
  + iOS) pasa cada noche a hora de invierno (en verano −1 h) antes de `sleepConsistency`. Con las horas de PulseApp la 26 sale 67.
  **Fases**: modelo reentrenado con 11 noches (25 y 26 leídas de las capturas, check/hyp/dig26.py; tiempo continuo UTC+2 en raw.pkl,
  feat_new.py). Validación dejando fuera: acuerdo 79,8 %, MAE D/L/P/R 10/23/15/18. App: 26 → 38/321/93/69 (antes 38/332/73/78; W 28/325/106/56).
  Kotlin = Python 5627/5627 minutos (ftest11/P.kt con check/n26/hr_fixed2.csv). VFC 12 noches MAE 1,6, FCR 0,5. `night_recalc_v5` / iOS 5.
  **Fin de la noche** 07:24 vs 07:17 (tumbado quieto despierto con giros sueltos): probado exigir ratos quietos más largos para alargar
  (check/endt/E.kt) → empeora el resto (MAE 2,1 → 2,6–3,7); se deja. Fallan solo las mañanas remoloneando (24: +10, 26: +7).
  **Recuperación** 86 vs 90: con los valores exactos de WHOOP la fórmula da 85 → error propio de la fórmula (±5). La calificación del sueño
  NO entra (probado 23–24/10 con 199 noches: no mejora). iOS: fila "Calificación del sueño" en Recuperación (solo informativa).
- **Respuesta de la IA de WHOOP sobre la recuperación (26/10), comprobada con 189 noches (export 23/10 + API hasta 26/10)**:
  dice que entran VFC y FCR (pilares) frente a una línea base de ~30 días, más horas vs necesidad, calidad del sueño, respiración,
  temperatura, SpO2; no da pesos. Prueba (scratchpad rec26/t.py y t2.py, validación cruzada 10 partes): línea base EWMA14 4,79 ·
  media 30 d 5,53 · EWMA30 5,76 · mediana 30 d 5,80 → la de 30 días es PEOR. Añadir cada dato a la fórmula: horas/necesidad 4,75,
  calificación 4,87, eficiencia 4,81, regularidad 4,84, %profundo 4,90, respiración 4,85, temperatura 4,91, SpO2 4,94 (nada mejora
  más de 0,04). Segunda comprobación con árboles: solo VFC+FCR 5,23, con todo 5,10; correlación del error con cada dato |r| ≤ 0,13.
  Conclusión: con los datos que WHOOP da, lo demás no explica el error de ±5; la fórmula NO se cambia.
- **26→27 (12.ª referencia, fútbol suave 21:06–22:02 la víspera, WHOOP 5,7)**: WHOOP (API) 22:37:42Z–06:57:57Z (23:37–07:57), cama 8:20,
  dormido 7:41, 38/226/99/137, 9 despertares, 93 %, VFC 106,6, FCR 54, resp 13,4, calificación 87 (97/74/93/0), recuperación 87.
  PulseApp iPhone (versión 26/10): 23:38–07:57, cama 8:19, 7:49, 30/295/102/72, 93 %, VFC 109, FCR 55, resp 13,5, calificación 85
  (98/68/93/0), recuperación 82. **REM −65 / ligero +70**: los tramos de REM caen en el MISMO sitio que los de WHOOP pero mucho más
  cortos (capturas en check/hyp/n27, para la ronda de fases). Profundo bien colocado y 102 vs 99.
  Comprobado 2 veces: con las horas de WHOOP nuestra regularidad da 68 (= app) y con su VFC/FCR la recuperación 81 → son las fórmulas.
  Fútbol 26/10 NO detectado: casi todo a 95–120 lpm, solo 5–8 min ≥ 50 % de reserva (127) → mismo caso que el funcional del 22/10.
  **Esfuerzo del día (27/10, Android + iOS)**: la base por minuto de la v4 (0,1209, ajustada solo con entrenos) se sumaba a TODO el día:
  la noche 26→27 daba 2,8 (WHOOP 0,2) y la app marcaba 3,9 a las 9:35 (WHOOP 0,1). Ahora `strainOf` (día) va sin base y
  `addStrength(esfuerzo, fuerza, minActividades)` suma la base solo por los minutos de actividades (`activityLoadMinutes`, sin siestas).
  Las actividades sueltas NO cambian. 7 días con pulso completo (código real de la app, check/strain27/Z.kt): error medio 1,78 → 0,73;
  21/10 13,8 (13,3) · 22 16,8 (16,3) · 23 9,2 (7,8) · 24 19,1 (18,8) · 25 4,3 (4,1) · 26 7,5 (5,9; sin el fútbol detectado) · noche 27 0,7 (0,2).
  Ningún día empeora. `night_recalc_v6` / iOS 6 rehace los días guardados.
- **27→28 (13.ª referencia, funcional 18:18–18:53 + pádel 20:35–22:10 la víspera)**: WHOOP (API) 21:38:47Z–05:59:48Z (22:38–06:59), cama 8:21,
  dormido 7:50, 30/290/108/73, 10 despertares, 96 %, VFC 89,2, FCR 59, resp 13,4, calificación 85 (93/74/96/1), recuperación 63.
  PulseApp iPhone: 22:39–07:00, 7:54, 27/298/75/101, 94 %, VFC 90, FCR 59, resp 13,5, calificación 84 (92/69/94/0), recuperación 60.
  **Profundo −33**: faltan los tramos cortos de profundo entre 00:00 y 02:40 (y uno de 4:17–4:19). Capturas en check/hyp/n28.
  Con los datos exactos de WHOOP: recuperación 60 (= app) y regularidad 70 → fórmulas.
  **Regularidad −7 revisado (28/10)**: 197 noches del export → −7 sigue siendo lo mejor (MAE 5,33; −3: 6,25); últimas 30 → −4 (4,29 vs 4,99);
  11 noches API → −3 (2,2 vs 3,8). Contradictorio → NO se cambia; revisar con más noches (¿WHOOP cambió algo en octubre?).
  **Día 27/10**: pasos WHOOP 13 653 / PulseApp 16 372 (+20 %; pádel 4299 pasos = 45/min, funcional 1167 → falta saber cuántos cuenta WHOOP en
  cada actividad); kcal 2303 / 2450 (el ciclo de WHOOP dura 23 h y el día de PulseApp 24 h, y el funcional 14 min más largo); esfuerzo 14,0 /
  15,1 = versión antigua con la actividad marcada como Funcional 50 min (reproducido exacto con el código); con la nueva 14,8 (con la ventana de
  WHOOP 14,4).
  **Actividades suaves (28/10, Android + iOS)**: `Formulas.detectSoftActivities` (media móvil 5 min ≥ 28 % de reserva, huecos ≤ 5, ≥ 15 min,
  media ≥ 30 %, ≥ 80 % con pulso), DESPUÉS de detectActivities y detectWalks (solo lo que no se solapa). 14 entrenos de WHOOP con pulso
  (15→27/10): ahora los 14 detectados (antes faltaban funcional 22/10 y fútbol 26/10), 0 falsos positivos en 14 días; funcional 22/10
  18:07–18:42 (W 18:07–18:41), fútbol 26/10 21:06–22:14 (W 21:06–22:01). Margen: lo más parecido que no es entreno tiene media 95 lpm (umbral 100).
  Código real = Python (check/act25/D3.kt; scratchpad d28/soft.py). `act_rescan` 2 / iOS 2: repasa 10 días al instalar.
  **Pasos 27/10 corregido (28/10)**: WHOOP en el pádel 5031 (PulseApp 4299, MENOS); en la noche+mañana hasta 08:01 WHOOP 819 (P 198) y en la
  noche 27→28 hasta 07:14 WHOOP 995 (P 508) → donde hay dato de WHOOP, PulseApp cuenta de menos. El exceso está en el día 08:01–20:35 sin
  deporte: P ≈ 11 800 vs W ≈ 7800 (+52 %): 4033 en rachas ≥ 3 min andando, 1639 en ratos de 1–2 min, 1665 en minutos < 30 pasos (78 % con
  giro < 60). Sin minutos repetidos en motion_minutes. 26/10: P 6092 vs W 7704 (fútbol 56 min sin movimiento grabado). 25/10 1,02.
  Contradictorio con 1 día → NO se toca el contador; falta saber qué hizo el 27/10 de día y más días con los pasos de WHOOP.
  Horario del 27/10 (usuario): oficina+andar 08–11 (2185 pasos), coche 11:00–11:30 (383), reunión 12–13 (279), de pie en una escalera
  con las manos (atornillar, conectar) 13–15 (2444), coche 15:00–15:30 (496), tumbado 16:00–16:20 (33), escritorio 16:20–17:30 (65),
  coche 17:40–18:00 (266). En los trayectos los minutos fuertes son al principio/fin (andar al coche) pero EN MITAD del trayecto salen
  ráfagas de 8–47 pasos/min (≈ 100–200 por trayecto) = falsos (volante/baches). Escalera: 33 min ≥ 30 pasos con trabajo de manos → probable
  parte falsa. Pero WHOOP cuenta MÁS en las mañanas (ratos cortos reales) → subir la racha mínima quitaría también pasos buenos.
  Siguiente paso: grabación de prueba (imu_prueba) conduciendo y haciendo trabajo de manos, con los pasos de WHOOP antes/después.
- **28→29 (14.ª referencia, fútbol 20:41–22:05 la víspera)**: WHOOP (API) 22:11:49Z–07:24:22Z (23:11–08:24), cama 9:12, dormido 8:45,
  27/308/110/109, 13 despertares, 97 %, VFC 91,1, FCR 58, resp 13,7, calificación 90 (100/78/97/0), recuperación 66.
  PulseApp iPhone: 23:16–08:24, cama 9:08, 8:41, 27/329/98/94, 95 %, VFC 92, FCR 58, resp 13,5, calificación 89 (100/78/95/0),
  recuperación 63 (con los datos exactos de WHOOP la fórmula da 63 → fórmula). Fases ±12–21. Capturas en check/hyp/n29.
  **Día 28/10**: WHOOP 13 046 pasos / 2177 kcal / 12,1; PulseApp 11 584 / 2226 / 12,4. Fútbol WHOOP 20:41–22:05, 11,7, 4740 pasos, 507 kcal,
  zonas 31:03/30:05/11:15/8:30/4:04; PulseApp 20:41–22:19, 11,8, 658 pasos, 584 kcal, 35:11/39:54/10:57/8:48/4:05.
  - Pasos: 0 minutos de movimiento grabado durante el partido (el móvil no estaba cerca: el pulso llega luego del historial de la
    pulsera, el movimiento NO). Los 658 son de después. Pendiente: buscar si el historial de la pulsera trae pasos/IMU (v26 sin descifrar).
  - Final 22:19 vs 22:05: la regla de "el pulso vuelve a subir" lo alarga al andar (104→112). Reprobado con 15 entrenos: sin esa regla
    o con 8 lpm mejora este y el funcional 27/10 pero empeora 20/10, 21/10 y 24/10; dejando uno fuera 1182 vs 1155 → no se toca.
  - Zonas con la ventana de WHOOP y FCR 59: 31:03/30:06/11:15/8:30/4:05 = WHOOP al segundo. Con FCR 58 (la automática de PulseApp)
    111/141/154 → 29:31/31:38/10:57/8:48. WHOOP fija la FCR de referencia cada cierto tiempo (19/10: 59 = media de 7 o 14 días, no 30).
  **Nuevo (29/10, Android + iOS)**: (1) "FC en reposo para zonas" opcional en Sobre mí (`Formulas.setManualZoneRestingHr`, prefs
  `rhr_zone_manual` / iOS `pulseapp_rhr_zone_manual`; vacía = automática; cambiarla rehace las actividades). zoneBounds y la detección
  usan `zoneRestingHr()` (manual si existe). (2) Zonas seleccionables en el detalle de actividad, como las fases del sueño: tocar una zona
  la marca, su barra muestra cuándo estuviste en ella (StageTimelineBar con la zona de cada tramo de 10 s) y la gráfica de pulso se pinta
  de su color en esos tramos (segundos seguidos, huecos ≤ 5 s). Comprobado con el fútbol 28/10: los tramos suman exactamente el tiempo de
  cada zona.
- **Deporte automático (29/10, Android + iOS)**: `Formulas.guessSport(sesión, historial)`: las 5 actividades con deporte más parecidas
  (hora del día, día de la semana, log duración, FC máx, % por zona; pesos 0,5·h² + 1·otro día + 1·Δln dur² + 0,5·(ΔFCmáx/10)² +
  0,5·Σ(Δ%zona/20)²); decide si ≥ 4 de 5 coinciden. Historial = tus actividades con deporte (importadas de WHOOP + puestas por ti; no
  "Sin clasificar"/Siesta/Otro). Se aplica al guardar una automática "Sin clasificar" (se rehace el esfuerzo con el deporte) y una vez
  (`act_classify` 1 / iOS `pulseapp_act_classify`) a las automáticas sin clasificar de 30 días. Validación con los 213 entrenos del export
  usando solo los anteriores (scratchpad cls/c.py; código real check/sport/S.kt): fútbol 66/69 bien, funcional 48/64 (fallos sobre todo
  fuerza), pádel 2/3; últimos 60: 38 bien / 4 mal / 18 sin decidir. Pádel/pickleball casi nunca (se parecen al fútbol): quedan sin clasificar.
- **Diseño WHOOP de Recuperación y Sobre mí (29/10, Android + iOS)**: Recuperación (Android `RecoveryDetailActivity` reescrita sobre
  activity_sleep_detail; iOS `UI/RecoveryScreen.swift` `RecoveryDetailView`, ruta `.recovery(dayOffset)`): anillo grande PULSE, tarjeta
  VFC / FCR / respiración / calificación con valor, flecha y media de 30 días, leyenda "Hoy vs. los últimos 30 días", "Cómo se calcula"
  (VFC y FCR frente a tu media, hoy) y barras de recuperación de la semana; abre el día elegido en Inicio. Sobre mí: fondo/tarjetas WHOOP,
  títulos en mayúsculas, "Tus datos" y "Ajustes de FC" (FC máxima, FC en reposo para zonas y rangos de zona por RESERVA, antes salían
  por % de FC máx).
  **Finales**: probado ajustar la regla de final (umbral, tolerancia, subida, quietud): dentro de muestra 142 → 105 min de error, pero dejando
  un entreno fuera EMPEORA (1141 → 1168) → no se toca. Los finales de WHOOP no siguen un patrón (22/10 alarga 15 min sentado; 26/10 corta al andar).

- **29→30 (15.ª referencia, funcional 18:00–19:00 manual + pádel 20:36–21:56 la víspera)**: WHOOP (API) 21:59:57Z–06:52:28Z (22:59–07:52), cama 8:52,
  dormido 8:20, 32/324/85/92, 15 despertares, 95 %, VFC 102,5, FCR 56, resp 13,2, calificación 96 (100/86/95/0), recuperación 84, esfuerzo 0,2 a las 07:07.
  PulseApp iPhone: 23:00–07:52, 8:05, 47/272/111/102, 17 desp., 91 %, VFC 105, FCR 56, resp 12,9, calificación 88 (96/83/91/0), recuperación 76,
  esfuerzo 2,0 a las 9:12 (= arnés check/n30/N.kt con el código real: 47/272/111/102, 91 %, VFC 105,3, FCR 56).
  - Recuperación 76 vs 84: con la VFC/FCR EXACTAS de WHOOP la fórmula da 75,6 → es la fórmula. Ajustes por mes (abr–oct) dan pendientes de 73 a 112:
    ruido, no deriva; añadir dV² no mejora fuera de muestra (CV 4,82 → 4,68–4,73, octubre 5,30 → 5,27). No se toca.
  - Calificación con los 3 valores de WHOOP: 91,7 (WHOOP 96); las noches 27–29 la fórmula sí cuadra (87/86/90 vs 87/85/90) → noche rara de WHOOP.
  - **Esfuerzo dormido (30/10, Android + iOS)**: `Formulas.strainOf(..., sleepWindow)` resta 0,05 a la reserva dentro de la ventana de sueño
    (`SLEEP_STRAIN_FLOOR`; MetricsCalculator y DailyMetricsUpdater pasan la ventana de las fases). 11 ciclos de WHOOP 20→30/10 (check/n30/Z3.kt con
    las ventanas de WHOOP y V.kt con las de la app): error medio 0,59 → 0,45, NINGÚN día peor; noches 26→27 0,7 → 0,2 (W 0,2), 29→30 0,8 → 0,3 (W 0,2).
    Quitarlo también de día (zona muerta global) daba 0,40 pero el día de descanso 25/10 bajaba de 4,3 a 2,5 (W 4,1) → solo dormido.
    `night_recalc_v7` / iOS 7. Ojo: el esfuerzo de WHOOP en la API no se actualizó de 07:07 a 09:18 (sigue 0,24) → por la mañana compara con eso.
  - **Necesidad por esfuerzo (30/10, Android + iOS)**: `sleepNeedFromStrain` = 0,0386 · esfuerzo^2,527 (redondeado). 32 noches de la API
    (need_from_recent_strain frente al esfuerzo del ciclo anterior, 27/09→30/10): error 3,9 → 0,73 min (dejando una fuera 0,79, máx 1,3).
    La de antes (6 min por punto desde 8) daba 0 por debajo de 8 (WHOOP 2–7 min). Otras formas: a·(e^(bs)−1) 1,47; a·e^(bs) 2,36.
  - Despierto 47 vs 32 (17 vs 15 despertares): búsqueda de las reglas de despierto con 15 noches (check/wake, ST.kt copia de SleepStager con WAKE_* variables,
    1200 combinaciones; API: despierto y disturbance_count). Mejor dentro de muestra: WAKE_MIN_SPIKE 12 → 15 (MAE 7,56 → 6,12), pero dejando una noche
    fuera 7,12 y despertares 2,60 → 2,80; 27 y 29 empeoran → NO se aplica. Sesgo actual +4 min (eficiencia −2).
    La eficiencia de WHOOP no es (cama − despierto)/cama: 30 → 94,0 calculada vs 94,7; 29 → 95,2 vs 96,9.
  - **Fases**: capturas leídas (check/hyp/dig30.py, n27–n30, L/P/R a ±5 de la API), etiquetas lab30.py, rasgos feat30.py con hr_log_28/motion_16.
    Modelo actual (11 noches) en 27–30 fuera de muestra: acuerdo 78,1 %, MAE D/L/P/R 8/34/17/26. Reentrenado dejando cada noche fuera (15 noches):
    27–30 78,3 % (9/35/16/28) = igual; 16–26 82,1 %; total 81,0 % (10/23/10/18). No mejora las noches nuevas → se deja el modelo de 11 noches
    (copias *_11 en check/hyp; lab.pkl/raw.pkl/F.pkl ya tienen 15 noches para el próximo reentreno). 30: profundo 111 vs 85 (los dos modelos ~116–121).

- **Pasos y calorías del 29/10 (30/10)**: WHOOP 10 113 pasos / 2078 kcal; PulseApp 7032 / 2181.
  - Pasos: 0 minutos de movimiento grabado de 20:18 a 22:13 = el pádel (20:36–21:56, móvil lejos). **Contador de pasos de la PULSERA**: registro v18,
    bytes [57..58] u16 = pasos del ciclo de WHOOP (sube ~2/s andando, vuelve a 0 al empezar ciclo; [61..62] es otro contador que también sube
    dormido, no sirve). Comprobado con whoop_history_raw_6 (scratchpad v26/r.py): ciclo 20/10 = 6029 (WHOOP 6015) aunque faltaban 10 h de historial;
    minuto a minuto r 0,71 con el contador de PulseApp (4122 vs 3672). v26 (88 B) = 1 min de señal cruda cada ~20 min, sin pasos. v18 [41] f32 =
    nivel de actividad por segundo (andando 0,15–0,2, quieto 0,006).
    **Aplicado (Android `BandSteps.kt` + iOS `Core/BandSteps.swift`)**: cada registro v18 → band_steps.csv ("unix,contador", al cambiar contador o minuto).
    Pasos = diferencias entre muestras seguidas (si baja = reinicio, cuenta el valor nuevo) donde hay historial seguido (huecos ≤ 30 min);
    PulseApp (motion_minutes) fuera de eso; en un hueco sin historial, el mayor de los dos. Inicio (día y hoy), detalle de actividad. Código real
    (check/steps30/T.kt) = 6029; CI de iOS "Comprobar los pasos de la pulsera" con ios/Tests/bandsteps. Solo cuenta desde que se instala (el archivo
    empieza vacío). Pendiente: comprobar el 29/10 (10 113) con un whoop_history_raw.txt reciente.
  - Calorías: **WHOOP gasta un ritmo FIJO fuera de los entrenos**: (energía del ciclo − entrenos)/(duración − entrenos)·24 = 1706 ±17 kcal (20 ciclos API),
    mediana 1704 en 197 ciclos del export, 1695–1728 por mes; no depende de los pasos (r 0,31). Y en los entrenos cuenta SOLO sus kcal.
    PulseApp sumaba el basal 24 h + actividades (doble en el tiempo de deporte; 29/10 ~ +160). Ahora (Android + iOS) `CalorieCalculator.estimateDailyTotal`
    = ritmo × (min transcurridos − min de actividades sin siestas)/1440 + kcal de actividades; ritmo = `Formulas.whoopRestKcalPerDay` (mediana con tus
    días importados de WHOOP, código real 1707; se guarda en prefs `rest_kcal_day` / iOS `pulseapp_rest_kcal_day`), si no hay import el basal Mifflin.
    29/10 con las actividades de WHOOP: 2102 (día de 24 h; con el ciclo de 23,8 h 2088; WHOOP 2078; antes 2181).

- **Noche 30→31 NO grabada (31/10, iPhone)**: ni pulso ni movimiento de 22:44 a 09:27; por la mañana "Conectada, preparando…" (amarillo) hasta
  desconectar/conectar a mano. La app de WHOOP ya había descargado la noche → PulseApp no puede recuperarla (sin confirmar solo llega el 1.er bloque).
  Causa probable (falta el whoop_service_log para confirmarlo): si iOS cierra la app de noche y la reabre por la pulsera, `willRestoreState` llamaba a
  `beginSetup` ANTES de `.poweredOn` → iOS ignora discoverServices, `setupStarted` quedaba en true y ningún camino lo reintentaba (`beginSetup` salía
  por `setupStarted`). También se quedaba colgado si no aparecían los servicios. **Arreglo (`BLE/WhoopManager.swift`)**: no preparar hasta
  `.poweredOn`; vigilancia de 15 s (con tarea en segundo plano) tras empezar a preparar y tras quedar lista: si no mide / no llega ningún dato →
  `restartLink` (cancela la conexión de PulseApp y la vuelve a pedir, como hacerlo a mano); preparación colgada de antes → se rehace;
  `ensureAlive()` al abrir la app (no midiendo, o > 2 min sin datos → reconecta). Android no tiene restauración de estado (servicio en primer plano).

- **31/10 (2.ª parte)**: el whoop_service_log CONFIRMA la causa de la noche 30→31: 23:27:43 "♻️ iOS ha reabierto PulseApp" → "Conectada. Preparando
  canal…" y nada más hasta las 09:27 (desconectar a mano). Corregido en d291602 (ver arriba).
  - **Mañana tomada como noche**: sin datos de la noche, `SleepDetector` cogía la ventana más larga (9:38–12:40, "1:11 dormido", sueño 31 %,
    recuperación 24 %). Ahora (Android + iOS) sin ≥ 30 min de madrugada (00:00–06:00) en la ventana → NO hay noche ("–"). Las 15 noches de
    referencia salen igual (N.kt, mismos MAE); 30→31 → ninguna.
  - **whoop_history_raw**: el iPhone dejaba de escribirlo al llegar a 40 MB (el subido hoy = el del 22/10, idéntico). Ahora (iOS BufferedAppender,
    también el registro de servicio, y Android) al llenarse pasa a `<nombre>_anterior.<ext>` y se empieza otro. band_steps.csv en Exportar (iOS).
    Sin raw reciente NO se pudo comprobar el 29/10 con el contador de la pulsera; se comprobará con los pasos de la API (cycles.step_count).
  - **Batería de la pulsera (Android `BandBattery.kt` + iOS `Core/BandBattery.swift`)**: EVENTO 3 (tipo 48, [10]=3, llega solo ~cada 14 min por
    fd4b0004/0005, retraso 5 s): [12..15] unix, [21..22] u16 = décimas de % (997 → 506 del 18 al 22/10, solo baja), [25..26] u16 = mV (4380 → 3869,
    r 0,999 con el nivel). Segunda comprobación: WHOOP mostró 34 % el 30/10 9:12 y "< 20 %" el 31/10 8:01 → ~0,6 %/h; el evento 3 baja 0,52 %/h.
    Numeración de eventos de WHOOP que cuadra con los datos: 3 batería, 11/12 conexión BLE sí/no (38 y 38), 16 puesta en hora. Carga: 7/8, 5/6,
    21/22 (aún sin ver) o nivel/tensión que sube → "cargando". Inicio muestra "NN %" (rojo < 20) y rayo si carga; Mi WHOOP (iOS) fila de batería.
    Aviso "Recordatorio de carga de batería" una vez al bajar del 20 % (se rearma al cargar o > 25 %). Orden 26 (GET_BATTERY) se envía una vez al
    conectar y su respuesta se guarda entera en el registro ("🔋 Respuesta a la orden 26") para descifrarla.
  - **Notificaciones como WHOOP (iOS)**: permiso al arrancar; "Abre PulseApp — Mantén la aplicación PulseApp abierta…" al cerrarla deslizando
    (UIApplication.willTerminateNotification; iOS no la vuelve a abrir tras cerrarla a mano); "Actividad completada" al guardar una actividad
    automática. Android: canal "Avisos" (solo batería; el servicio sigue aunque cierres la app).

- **31/10→1/11 (16.ª referencia, fútbol 18:15–19:35 + paseo la víspera, acostarse 03:24)**: WHOOP (API) 02:24:55Z–09:12:51Z (03:24–10:12), cama 6:48,
  dormido 6:27, 21/221/110/57, 4 despertares, 96 %, VFC 78,2, FCR 58, resp 13,4, calificación 75 (horas 75 / regularidad 43 / 96), recuperación 43.
  PulseApp iPhone: 03:25–10:38, 6:54, 19/228/103/83, VFC 83, FCR 59, calificación 70 (79/34/95), recuperación 53.
  - **Fin de la noche (1/11, Android + iOS `trimBounds`)**: tras un despertar de ≥ 5 min (10:12–10:16) seguía tumbado quieto 21 min y contaba como sueño.
    Ahora un despertar ≥ 5 min seguido de < 30 min dormido al final = fin de la noche. 16 noches (código real, check/n30/N.kt + check/end01/T.kt):
    solo cambia la 1/11 → 10:11 (WHOOP 10:12), 14/211/103/79, dormido 6:33 (6:27); error del fin 3,1 → 1,5 min. Mismo resultado con 25–40 min.
    Con 4 min cambiaba también 16 (−6) y 24 (+10 → 0): no se usa. `night_recalc_v8` / iOS 8.
  - Recuperación: con la VFC/FCR EXACTAS de WHOOP la fórmula da 46 (WHOOP 43) → la diferencia (53) es la VFC: profundo 90,5 / toda la noche 76,6 → 83,5
    (WHOOP 78,2). Probado otro reparto de los dos métodos (peso, escala, "más cerca del menor"): dentro de muestra 1,6–1,7 pero dejando una noche
    fuera 1,7–2,2 frente a 1,97 actual → no se toca (+5 = el máximo de las 16 noches; 25/10 igual: profundo mucho mayor que toda la noche).
  - Regularidad 34 vs 43: PulseApp no tiene la noche 30→31 (no se grabó) y compara con 28–30/10; con las horas de WHOOP sale 40. No se arregla
    con fórmulas (ya está corregida la causa de la noche perdida).
  - **Esfuerzo de la mañana**: WHOOP 0,3 a las 11:38 = ciclo que solo llegaba a ~10:40 (FC media 60 del ciclo: la nuestra es 60,1 hasta 10:30, 60,4 a
    10:45 y 62,1 a las 11:30; en la API la cifra no cambió de 10:14 a 11:57). PulseApp hasta 10:40 da 0,2. El +1 es la hora levantado a 75–90 lpm que
    WHOOP aún no había sumado. Días completos (12 ciclos) error medio 0,46; un suelo de día (0,02–0,15, también solo sin pasos) hunde el día de descanso
    25/10 (4,1 → 1,4–3,5) → no se toca. Arnés check/n30/Z4.kt / Z5.kt / Zm.kt.
  - **VFC nueva (1/11, Android + iOS `NightMetrics.stageHrv`)**: VFC = e^0,0819 · P^0,3808 · L^0,6030, P/L = media del RMSSD de los tramos de 2 min
    (≥ 60 RR) dentro del PROFUNDO / LIGERO del modelo, filtro de artefactos 30 % (el 20 % tiraba latidos buenos). Sin fases o < 10 tramos → `hrvOld`.
    16 noches dejando cada una fuera: 1,9 → 1,42 ms (máx 5,3 → 3,4); ajustando con 16–25/10 y probando 26/10–1/11: 2,28 → 1,62; con las fases EXACTAS
    de WHOOP 1,40. Código real (N.kt): MAE 1,13, 1/11 79,6 (W 78,2). Probado y descartado: más peso al profundo del final, solo profundo de WHOOP,
    mediana/recortada, filtro con mediana local, otros umbrales (0,25–0,40 igual; 0,10/0,5+ peor). Arnés check/vfc01 (Dump.kt, a–e.py).
    Recuperación de PulseApp 23/10→1/11 (historial WHOOP hasta 22/10): error medio 4,7 → 3,4 (1/11 52 → 48, W 43; 24/10 73 → 69, W 60).
    `night_recalc_v9` / iOS 9.
  - **Fórmula de recuperación (1/11)**: búsqueda con 209 noches (scratchpad rec30/g.py, k.py). Validación EN LÍNEA (reajustando cada semana con lo
    anterior, como se usaría de verdad): actual 3,78 (desde 1/9 4,27). Nada la mejora de forma fiable: + sd de la VFC 30 d mejora la validación cruzada
    (3,36) pero EMPEORA hacia delante (5,23: hace de reloj); + Φ FCR, z-score, EWMA 7, media 30 d, calificación, regularidad, horas, respiración,
    árboles: 3,8–5,2. El error que queda (±4) es de la línea base interna de WHOOP, que no se ve. No se cambia.
  - **Monitor de salud (1/11, Android + iOS)**: rango = media ± 1 sd de 30 días (antes 14). Con 14 días el rango de VFC era 83–105 y hasta el 78 de
    WHOOP salía fuera (WHOOP: 5/5 dentro). Con 30: VFC 75–107, FCR 54–61 → 3/3. Falta una captura del detalle del Monitor de salud de WHOOP para afinar.
- **1/11→2/11 (17.ª referencia, siesta 15:57–17:36 la víspera)**: WHOOP (API) 22:11:53Z–06:49:25Z (23:11–07:49), cama 8:37, dormido 8:25,
  12/310/112/84, 11 despertares, 98 %, VFC 115,7, FCR 54, resp 13,8, calificación 80 (100/45/98/0), recuperación 93; necesidad 443 = 470 + 2 + 64
  deuda − 92 siesta. PulseApp iPhone (versión 1/11): 23:07–07:49, 8:15, 27/321/96/78, 94 %, VFC 116, FCR 54, resp 14,1, calificación 82
  (92/62/94/0), recuperación 91. Código real (N.kt) = app. VFC 17 noches MAE 1,08.
  - **Siesta en la necesidad (2/11, Android + iOS)**: la siesta SÍ se detectó (código real: 15:51–17:35), pero `planForLastNight` solo restaba
    las siestas de HOY desde las 00:00 → la de ayer por la tarde no contaba (horas vs necesidad 92 %, WHOOP 100 %). Ahora la noche resta las
    siestas de su día (`Formulas.napsForNight`: de las 12:00 de la víspera a las 12:00 del día en que acaba) × 0,95 (`napNeedMinutes`: WHOOP
    resta el tiempo dormido: −65,5/69, −58,7/59,8, −91,6/98,9). También en los días guardados (HomeData.recordFromStored).
  - **Regularidad con siestas y −4 (2/11, Android + iOS)**: 44 noches de la API (20/09→2/11, check/reg2/r.py): sin siestas −7 4,49; con siestas
    −7 4,11; con siestas −4 3,26. Cada mitad por separado: −4 (3,78 / 2,67 frente a 4,17 / 4,00 con −7). Kotlin = Python (check/reg2k/R.kt:
    2/11 58, 2/10 77). La 2/11 sigue alta (58 con las horas de WHOOP, 61 con las de PulseApp, WHOOP 45): no se explica con una noche.
  - **Esfuerzo del día con la FCR de referencia (2/11, Android + iOS)**: `strainOf` del día usaba la FCR de anoche (54 hoy → la mañana sumaba
    más). Ahora `Formulas.zoneRestingHr()` (la de las zonas: manual o media de tus noches, WHOOP "FCR de referencia 59"). 14 ciclos de WHOOP
    (check/n30/Z6.kt): FCR de cada noche 0,54; fija 58 0,46; 59 0,37; media 14/30 d 0,48. `night_recalc_v10` / iOS 10.
    Ojo: el error baja siempre al subir la FCR (60 0,29, 62 0,19) → hay un sesgo de +0,3–0,5 en los días; no se ajusta a mano.
    Mañana 2/11: WHOOP 1,0 a las 9:14 (la API dice 4,0 a las 10:33); PulseApp 2,0 (con FCR 54), 1,4 con 58.
  - Sueño: inicio 23:07 vs 23:11, despierto +15, profundo −16. Respiración 14,1 vs 13,8 (por eso el Monitor de salud dice 2/3: respiración
    "elevada", rango 12,7–14,1).
  - **Siestas como WHOOP (2/11, Android + iOS)**: `SleepStager.stageNap` (mismo clasificador sobre la ventana de la siesta, mínimo 20 min, sin
    REM en los primeros 60 min: de las 4 siestas de WHOOP en la API solo una tuvo REM) + `NapStages` (nap_stages.csv, se calcula una vez;
    `asleepMinutes` = dormido de las fases o 95 % del tiempo). La necesidad resta ese tiempo dormido. Inicio: píldora azul de sueño con el
    tiempo dormido (antes "0,0" de esfuerzo). Detalle: horas de sueño, sueño reparador (profundo + REM), "Esta siesta redujo tu sueño requerido
    por N minutos", pulso, fases tocables (pintan la gráfica) y despertares/eficiencia/FC. Siesta 1/11 (código real, check/nap02/Ns.kt):
    15:58–17:36, 2/74/22/0, dormido 1:36, reparador 0:22 (WHOOP 15:57–17:36, 7/51/40/0, 1:31, 0:40, resta 91). Profundo corto: solo 1 siesta
    para comparar (el modelo se entrenó con noches) → recalibrar con más siestas.
- **2/11→3/11 (18.ª referencia, pesas 19:04–19:31 la víspera)**: WHOOP (API) 21:59:11Z–05:55:20Z (22:59–06:55), dormido 7:47, 9/296/108/63,
  98,5 %, VFC 85,7, FCR 56, resp 13,2, calificación 82 (99/63/99), recuperación 53. PulseApp iPhone: 22:59–06:45, 7:25, 21/261/94/90, VFC 87,
  FCR 57, resp 12,9, calificación 79 (87/58/95), recuperación 59 (con VFC/FCR exactas de WHOOP la fórmula da 58 → fórmula).
  - **Fin de la noche (3/11, Android + iOS `motionBounds`)**: se levantó 2 min (06:45–06:46, 16 + 9 pasos) y volvió a dormirse hasta 06:54; el
    alargue del final cortaba con > 15 pasos. Ahora 40 (`END_EXT_STEPS`). 18 noches: solo cambia la 3/11 → 06:54 (W 06:55), error del fin
    1,9 → 1,3 min; igual con 25–60 pasos. Arnés check/end01/E2.kt. 3/11 ahora 25/246/116/89, VFC 87,6.
  - **Recuperación 52 un instante y luego 59 (iOS)**: Inicio enseñaba los números de la última vez hasta recalcular. Con la noche hasta las 03:00
    la app da 52 (check/n30/Pt.kt: 02:00 55, 03:00 52, 04:00+ 59–60) → era un cálculo viejo. Ahora al volver a la app con datos de > 5 min
    se tapa con la pantalla de carga hasta tener los nuevos (`scenePhase`).
  - **Pesas (3/11, Android + iOS `Formulas.isWeights`)**: "Entrenamiento de fuerza"/pesas/gimnasio/potencia llevan 4,2 de carga muscular por
    minuto (funcional/crossfit siguen con 14,61). Export: Entrenador de fuerza (8 sesiones) mediana ≈ 4/min, funcional (62) 14/min; 9 sesiones
    de fuerza MAE 3,87 → 2,16. Pesas 2/11: solo pulso 2,5, antes 8,3 (app 8,6), ahora 5,0 (WHOOP 4,46). `act_recalc` 6, `night_recalc_v11` / iOS 11.
  - **Pasos 43 564 el 2/11 (WHOOP 8999, PulseApp por movimiento 9294)**: `BandSteps` contaba cualquier BAJADA del contador como reinicio
    (+ el valor nuevo, ~2000). Llegan registros de dos fuentes con el contador desfasado unos pasos (en el archivo del 20/10 hay segundos con
    2254 y 2260 a la vez). Simulado con ese archivo (10 bajadas pequeñas entre segundos): código anterior 33 372, nuevo 6029 (= sin desfase).
    Ahora solo es reinicio si baja a menos de la mitad; si baja poco se ignora y se sigue desde el valor más alto (Android + iOS; CI de iOS con
    band_steps_jitter.csv). CONFIRMADO con el band_steps.csv real (31/10→3/11, check/steps30/K.kt, código antiguo y nuevo): ciclo 2/11 antiguo 43 564 (= lo que mostró la app) → nuevo 9013 (WHOOP 8999); 1/11 1842 (1839); 3/11 hasta 16:44 2324 (2315 a las 9:00). Solo 2 bajadas pequeñas (17251→17245, 17300→17297) y 2 reinicios de verdad (al empezar ciclo).
  - **Recuperación 3/11 (59 en la app, 52 un instante, WHOOP 53)**: el 52 era el cálculo con la noche hasta ~03:00 (Pt.kt), no más correcto. Desglose del +6 (Kotlin R4/R5.kt + Python rec30/m.py): fórmula con los valores de WHOOP 56 (+3, ruido propio: últimas 12 noches sesgo −1,2, MAE 3,7); falta la noche 30→31 (no grabada, VFC 103) en la línea base → +2; VFC 87,6/FCR 57 vs 85,7/56 → +1–2. Probado reajustar la fórmula cada día con más peso a lo reciente (vida media 30–180 d) o corregir el sesgo reciente (7–60 d): en línea 3,56–3,71 vs 3,52 fija, octubre 4,09–4,35 vs 4,06 → no se cambia. Reimportar un export de WHOOP reciente rellenaría la noche que falta.

- **3/11→4/11 (19.ª referencia, fútbol 21:11–22:06 la víspera y cena, acostarse 22:45)**: WHOOP (API) 21:45:04Z–06:54:06Z (22:45–07:54),
  29/361/91/69, 5 despertares, 95 %, VFC 80,05, FCR 62, resp 13,5, calificación 81 (100/66/95), recuperación 50. PulseApp iPhone (versión 3/11):
  22:45–07:54, 37/340/81/91, VFC 74,6, FCR 61, resp 13,2, calificación 84 (97/64/93), recuperación 40 a las 8:20 y 39 a las 8:58.
  Código real (check/n04/N.kt con hr_log_33 + motion_minutes_21, que traen todo desde el 14/10) = app. Importación de WHOOP comprobada (medias 92/58).
  - **VFC (4/11, Android + iOS `NightMetrics.stageHrv`)**: el primer profundo (23:13–00:10) iba a 72–77 lpm (FCR 61) con RMSSD 40–55 → P 50,8
    (P/L 0,55, la más baja de las 19 noches). Nuestro profundo cae donde el de WHOOP (capturas en check/hyp/n04, hyp_all_04.json) y con sus
    fases exactas también sale 76,4 → no son las fases. Ahora fuera los tramos de 2 min con pulso medio > FCR de la noche (mediana) + 12 y
    coeficientes reajustados (e^0,03828 · P^0,38089 · L^0,61171). 19 noches dejando cada una fuera 1,76 → 1,45 (máx 5,7 → 3,8); ajuste con
    16–25/10 y prueba 26/10–4/11 2,08 → 1,67 (umbral 10–20 todos mejor). Código real 19 noches MAE 1,35 → 1,23; 4/11 74,6 → 77,7 (W 80,1);
    empeora 20/10 77,5 → 81,3 (W 78). Probado y peor: quitar los primeros 15–60 min, más peso al profundo del final, mediana, solo ligero,
    toda la noche. Con la FC sacada de los RR (sin el lpm) sale peor (1,54) → NightMetrics.hrv recibe el pulso (`bpm`). Kotlin = Python 19/19.
    CI de iOS: paso "Comprobar la VFC de la noche" (ios/Tests/vfc, 2 noches reales: Swift = Kotlin 81,3074 y 77,7421). `night_recalc_v12` / iOS 12.
    Recuperación de hoy: 39 → 43 (WHOOP 50); con la VFC/FCR exactas de WHOOP la fórmula da 45 → −5 de la fórmula.
  - **40 → 39 por la mañana**: la VFC estaba justo en el borde (75,0 da 40, 74,9 da 39). Con los datos hasta las 08:20 la noche no cambia
    (07:56–08:20 iguales, check/n04/T8.kt); el cambio de las 8:58 viene de datos que llegaron después (no está en el archivo) → no comprobado.
  - **Actividades 3/11**: fútbol PulseApp 20:59–22:21 14,7 (WHOOP 21:11–22:06 14,4); "suaves" falsas 20:25–20:50 (llegar/calentar, sin
    movimiento grabado, 95–115 lpm) y 22:30–22:44 (cenando tras el fútbol, 96–110). También 31/10 20:00–20:58 (29 min tras el partido).
    **Arreglo (Android + iOS `Formulas.softNextToActivity`)**: una suave que empieza ≤ 45 min tras otra actividad o acaba ≤ 30 min antes no cuenta;
    el escáner borra las automáticas sin editar que quedan pegadas (la de antes del partido se guarda a las 21:00, antes de que exista el fútbol).
    15/10→3/11 (check/act25/D4.kt): quedan solo las suaves de verdad (funcional 22/10, fútbol 26/10). Una vez al instalar (`act_soft_clean` 1 /
    iOS `pulseapp_act_soft_clean`) se miran 10 días SOLO para borrar. El esfuerzo del día casi no cambia (15,2 → 15,19; WHOOP 14,8: la base
    por minuto es pequeña) y la recuperación NO usa el esfuerzo.
  - **Todas las versiones de la VFC comparadas (4/11, check/n04/V5.kt + R8.kt, scratchpad ver.py)** con las 19 noches y el código real:
    (VFC: con sus números de la app / reajustada dejando cada noche fuera / ajuste 16–25/10 y prueba 26/10–4/11 — recuperación de las 12 noches
    medidas por PulseApp 23/10–4/11, historial WHOOP hasta 22/10)
    23/10 toda la noche 4,21 / 2,54 / 3,28 — 3,67 · 24/10 profundo 4,41 / 4,97 / 7,11 — 9,83 · 25/10 media 2,15 / 2,84 / 2,72 — 5,33 ·
    1/11 profundo+ligero 1,35 / 1,76 / 2,09 — 4,17 · **4/11 sin pulso alto 1,23 / 1,46 / 1,67 — 3,50** · con la VFC/FCR EXACTAS de WHOOP — 3,58.
    La actual es la mejor en todo y la recuperación ya falla lo mismo que con los valores de WHOOP: lo que queda es la fórmula de recuperación.
  - **Inicio/fin de entrenos vs WHOOP (4/11)**: inicios casi siempre exactos; fallan 21/10 (−23), 31/10 (−14), 3/11 (−12: calentamiento 21:00–21:10
    a 98–114 lpm; WHOOP empieza 21:11, primer minuto que se queda ≥ zona 1 = 111). Finales: muchas veces +13–15 (andar después: 26, 27 func,
    28, 30/10, 3/11) y otras −17/−21 (27 pádel, 22/10). Reglas probadas antes empeoran dejando uno fuera → pregunta para la IA de WHOOP.
  - **Respuesta de la IA de WHOOP (4/11)**: actividades = pulso elevado + movimiento + carga; sin regla publicada de inicio/fin ni "bloqueo"
    alrededor de un entreno (nuestra regla de 45/30 min es un sustituto que da el mismo resultado que WHOOP en 15/10→3/11). VFC = media
    ponderada durante el sueño con más peso al PROFUNDO y a los periodos MÁS TARDÍOS; no quita la primera hora por pulso alto.
    Probado (scratchpad tw.py, 19 noches, nuestras fases): media ponderada de todo el sueño con más peso a profundo (a) y al final (b·progreso^pw):
    mejor LOO 1,48 pero prueba por tiempo 2,16–2,86; añadir peso al final a la estructura actual empeora (b 0,5 → LOO 1,52, prueba 1,93).
    La actual (profundo+ligero sin pulso alto) sigue mejor: LOO 1,45 / prueba 1,67 → no se cambia.
  - **Ajustes de FC de WHOOP (captura 4/11)**: muestra FCR 57 y FCmáx 195, zonas manuales DESACTIVADAS, pero los rangos siguen
    112/141/155/168/182 = calculados con FCR 59 (con 57 serían 111/140/154/168/182). Fútbol 3/11 con la ventana de WHOOP (check/n04): con FCR 59
    las zonas salen a 4 s en total de la API; con 57 102 s, con 58 139 s → WHOOP no rehace las zonas cada día. Recomendado poner 59 en
    "FC en reposo para zonas" (Sobre mí); también era lo mejor para el esfuerzo del día (2/11, Z6.kt).
  - **IA de WHOOP sobre las zonas (4/11 tarde)**: se actualizan UNA VEZ AL MES (última 19/10), FCmáx 195. Dice que podrían ser de FCR 57, pero
    los datos no: con 57 Z1 empezaría en 111 (ceil 110,1) y los segundos por zona del fútbol 3/11 fallan 102 s; con 59 → 112 y 4 s. El 59 lo
    mostraba su pantalla de Ajustes de FC el 20/10. Próxima actualización ≈ 19/11: entonces habrá que poner su nueva FCR de referencia.
  - **FC máxima fija (4/11, Android + iOS `updateObservedHrMax`)**: PulseApp la subía sola al guardar una actividad con FC más alta (3/11 máx 197 →
    FCmáx 197). WHOOP NO la sube (sigue en 195 con ese mismo partido). Ahora solo se pone si no hay ninguna. 20 entrenos de WHOOP 19/10→3/11 con
    sus ventanas (check/act25/F4.kt, código real): FCmáx 195 error medio 0,27 (sesgo +0,06), 197 0,30, 199 0,43 → 195 es lo mejor.
  - **Inicio por los pasos de la pulsera (4/11, Android + iOS `Formulas.trimStartByBandSteps`)**: band_steps_1.csv (31/10→4/11): WHOOP empieza cuando
    empiezas a moverte. 3/11 0 pasos/min 20:59–21:10 y 30 a las 21:11 (= WHOOP 21:11); 31/10 0–4 pasos/min 18:01–18:15, 11 a las 18:16 (WHOOP 18:15).
    Regla: si el principio de un entreno/suave tiene ≥ 5 min seguidos con historial de la pulsera y ≤ 5 pasos/min, empieza en el primer minuto con
    ≥ 10 pasos. Código real 15/10→3/11 (check/act25/D5.kt): solo cambian esas dos (las demás no tienen pasos de la pulsera). Una automática ya
    guardada se recorta (no si la editaste); `act_soft_clean` 2 / iOS 2 repasa 10 días solo para recortar/borrar.
    Las suaves falsas también se ven en los pasos: 20:25–20:50 0,1/min, 22:30–22:44 3,1/min, 31/10 20:00–20:58 4,6/min (fútbol 77/min, pesas 2/11 ~37/min).
    Fútbol 3/11 (F3.kt): FCmáx 195 + 21:11–22:21 → 14,9 (WHOOP 14,4; con su ventana 14,8). El final sigue +15 min (andando 22:15–22:21).
- **4/11→5/11 (20.ª referencia, pesas 18:17–19:08 la víspera, acostarse 21:50)**: WHOOP (API) 20:50:02Z–06:36:21Z (21:50–07:36), dormido 9:15,
  31/408/73/75, 10 despertares, 96 %, VFC 96,4, FCR 56, resp 13,3, calificación 85 (100/68/96), recuperación 73. PulseApp iPhone (versión 4/11 mañana):
  21:50–07:35, 9:00, 45/350/82/108, 92 %, VFC 93, FCR 57, resp 12,6, calificación 88 (100/76/92), recuperación 70 al despertar y 68 a las 9:00.
  - **70 → 68 por la mañana (5/11, Android + iOS `SleepStager.stage`)**: el modelo de fases usa el "progreso" de la noche = minuto / largo de la ventana,
    y la ventana del pulso crece mientras sigues en la cama o en casa (detector 21:34–07:59 a las 8:00, –08:14 a las 8:15) → cambiaban 12 minutos de
    fases en TODA la noche (23:08, 00:43, 02:50, 07:06) → VFC 94,0 → 93,1 y recuperación 69 → 67 (check/n05/T8.kt, Cmp.kt). El modelo se entrenó con el
    progreso sobre el tiempo en cama de WHOOP (feat2.py: prog = i/n de la ventana de WHOOP) → ahora segunda pasada del modelo SOLO sobre la noche ya
    recortada. 20 noches (código real, N.kt): MAE D/L/P/R 8,7/21,4/10,8/15,8 → 8,7/22,0/10,9/15,8, VFC 1,34 → 1,32 (igual). Estable a cualquier hora:
    5/11 07:40–09:00 VFC 94,0 → 94,0 (69 siempre); 2/11, 3/11 y 4/11 iguales de 07:00 a 10:00 (T9.kt). `night_recalc_v13` / iOS 13.
    Recuperación 5/11 con la versión nueva 69 (WHOOP 73); con la VFC de WHOOP 72.

- **5/11 (2.ª parte)**:
  - **FCR ±1**: 20 noches, mediana de toda la noche MAE 0,55 (10 exactas); probadas 12 alternativas (solo dormido, por minuto, media,
    percentil 40–48, profundo, último profundo, mitades, mínimo 10 min): ninguna mejora. Es redondeo (pulso entero vs decimales de WHOOP).
    Ya pasaba antes (17, 18, 19, 21, 27/10 +1). Arnés check/fcr (FD.kt + scratchpad fcr.py). No se toca.
  - **Entrenador de fuerza (Android + iOS)**: `Strength.kt` / `Core/Strength.swift` (biblioteca de 134 ejercicios genéricos con fracción de
    peso corporal, series, plantillas, ejercicios personalizados, entrenamiento en curso, récords, hitos, texto → entrenamiento con
    `parse`/`bestMatch`). Archivos TSV en la carpeta de la app (strength_logs/templates/custom/live.tsv), NO Room. Pantallas Android:
    StrengthActivity (Progreso/Mis entrenamientos/Entrenamientos), StrengthSessionActivity (live/template/log: comenzar/finalizar serie
    guarda la hora → FC de cada serie), ExercisePickerActivity (buscar, filtro, personalizado, superserie), StrengthSummaryActivity
    ("Resumen del ejercicio"); iOS UI/StrengthScreens.swift (rutas strengthHome/strengthSession/strengthSummary). Detalle de actividad
    con series: CARDIO/MUSCULAR, pestañas EJERCICIOS/ZONAS DE FC, tarjetas deslizables (las series del ejercicio se pintan en verde en la
    gráfica), "Ver todo", hito. Gráfica de pulso con el dedo: lpm y hora (Android `ActivityHrChartView.onScrub`, iOS `ActivityHrChart.onScrub`).
    **Esfuerzo**: `Formulas.sessionMuscleMinutes` = carga muscular de las series si las hay (`Strength.muscleLoad` = 0,04225 ×
    Σ reps·(kg + fracción·peso corporal)), si no lo de antes por tipo. Calibrado con UNA sesión (4/11 18:17–19:08, 3900 kg, 199 reps,
    24 series, WHOOP 8,1): código real (check/str/R.kt) sin series 7,48 (= app 7,5), con series 8,18 (FCR 58) / 8,14 (FCR 59).
    CI de iOS "Comprobar el entrenador de fuerza" (ios/Tests/strength: input.txt → expected.txt de Kotlin, 150 líneas).
    Pendiente: más sesiones registradas para ajustar; WHOOP muestra cardio 26 / muscular 74 y nosotros 36/64 con esa carga; kcal WHOOP 123 vs 163.
  - **Monitor de estrés como WHOOP**: "< HOY >", medidor 0–3 (`StressGaugeView` / `StressGauge`), gráfica de 24 h hasta ahora con sueño
    (noche + siestas) y actividades marcadas (`whoopStyle`, horas 18:00/02:00), tarjetas con "Ver tendencias" (StressTrendsActivity /
    StressTrendsView: 7 días apilados). Inicio abre el día elegido.
  - **Batería**: `band_battery.csv` (unix, décimas de %, mV, movimiento 1/0) en Android e iOS, en Exportar. Ahorro de batería opcional
    (Mi WHOOP): movimiento solo de 20:00 a 12:00 (`imuSaver`/`imuWanted`, se mira cada 5 min en Android y con cada dato en iOS). Por
    defecto apagado: sin movimiento de día no hay siestas ni paseos detectados. Falta el historial real para ver cuánto baja.

  - **IA de WHOOP (5/11 tarde)**: VFC/FCR de la recuperación solo con el sueño (lo de después de despertar no cuenta) = lo que hace PulseApp
    desde la 2.ª pasada de fases. Entrenador de fuerza: carga muscular = volumen (series, reps, carga + parte del peso corporal según el
    ejercicio) + intensidad (velocidad de las repeticiones con acelerómetro/giroscopio e historial); Cardio/Muscular = proporciones del esfuerzo
    de la actividad (no de tiempo ni kcal); medallas = récord de PESO (con peso), de REPETICIONES (sin peso) o de TIEMPO (isométricos), el
    volumen no da medalla → `Strength.records` cambiado así (Android + iOS); calorías = metabolismo basal + pulso, la carga muscular NO suma kcal.
  - **Estrés vs WHOOP con sus "Vista de tendencias" (5/11)**: barras del mes leídas de 3 capturas (check/n05/tr, dig_st.py → whoop_stress_pct.json,
    7/10→5/11) y nuestro reparto con el código real y las ventanas de sueño/entreno de la API (check/st05: SD.kt, WD.kt, windows.csv,
    scratchpad cmpst.py/fitst.py; línea base 92/58). 14 días con ≥ 16 h de pulso (21/10→4/11), error en puntos de % bajo/medio/alto:
    total 6,6/6,5/2,8 · sin actividad 11,4/15,2/4,3 (sesgo: medio +15, bajo −11, alto −4) · sueño 5,9/4,8/1,0. Ajustar la curva (pendiente,
    exponente, suelo): dejando un día fuera 6,5 → 4,5, PERO ajustando con 21–28/10 y probando 29/10–4/11 empeora (6,1 → 6,7–8,2): la 1.ª semana
    sobra medio y la 2.ª falta alto → contradictorio, NO se cambia. Pedir más capturas mensuales (cada una trae 30 días) para la ronda.
  - **Vista de tendencias como WHOOP (Android `StressTrendsActivity` + `ui/StressTrendChartView`, iOS `UI/StressTrends.swift`)**: apartado
    desplegable, ESTRÉS ALTO PROM. con ▲/▼ % frente al periodo anterior, S/M/6M (6M = barras por semana), fechas con < >, frase, barras al 100 %,
    "El promedio no incluye el día de hoy", "¿Qué es…?". `StressDays` guarda el reparto de cada día cerrado en stress_days.csv (mismo formato en
    Android e iOS; de 7 en 7 días). Código real: 22 días iguales al arnés, 2.ª vez desde la caché 0,4 s (check/st05/SC.kt).

- **5/11→6/11 (21.ª referencia, funcional 17:52–18:58 + pádel 20:35–22:03 la víspera, levantarse al baño 04:59–05:02)**: WHOOP (API)
  22:11:04Z–06:29:02Z (23:11–07:29), dormido 7:50, 28/273/90/108, 13 despertares, 96 %, VFC 78,0, FCR 60, resp 13,3, calificación 90 (93/84/96),
  recuperación 44. PulseApp iPhone (versión 5/11): 23:11–07:27, 7:39, 37/303/66/90, 92 %, VFC 76, FCR 62, resp 12,6, calificación 88 (94/82/92),
  recuperación 42. Código real (check/n06/N.kt) = app; 21 noches MAE D/L/P/R 8,7/22,4/11,5/15,9, VFC 1,37, FCR 0,62.
  - FCR +2: la 1.ª hora tras el pádel a 67 lpm. Repasadas las alternativas con 21 noches (check/fcr, scratchpad fcr.py): mediana solo dormido
    0,57 vs 0,62 (esta noche +1, la 20/10 −3) → diferencia mínima, no se cambia.
  - Profundo −24: capturas en check/hyp/n06 para la próxima ronda de fases. Huawei Watch Fit 3 esa noche: 23:14–07:30, 8:11, P 1:43 / L 4:55 / R 1:33
    (sin despierto) → solo de curiosidad, se calibra con WHOOP.
  - **Siesta mínima 20 → 45 min (6/11, Android + iOS `NAP_MIN_MINUTES` / `napMinMinutes`)**: "siesta" 5/11 19:58–20:19 (tumbado en la cama ~20 min,
    giro 1,6–2, FC 59–65) que WHOOP NO registró; tampoco 31/10 14:56–15:29 (33 min). La del 1/11 (105 min) sí. Export: las 15 siestas automáticas
    de WHOOP duran 59–190 min en cama (las de 25/45/120 min con hora en punto son a mano). Código real 14/10→5/11 (check/nap06/Np.kt): antes
    3 siestas, ahora solo la del 1/11. La falsa restaba ~20 min a la necesidad de la noche 5→6 (horas vs necesidad 94 % vs WHOOP 93 %; sin ella
    ≈ 90 %, con 11 min menos dormido que WHOOP). Una vez al instalar (`nap_clean` 1 / iOS `pulseapp_nap_clean`) se borran las siestas automáticas
    sin editar de < 45 min. Pregunta pendiente para la IA de WHOOP: duración mínima de una siesta automática.

- **6/11→7/11 (22.ª referencia, fútbol 20:56–22:08 la víspera; tumbado despierto con el móvil antes de dormirse y al despertar)**: WHOOP (API)
  22:39:20Z–08:19:01Z (23:39–09:19), dormido 9:21, 19/379/69/114, 6 despertares, 97 %, VFC 86,8, FCR 60, resp 13,5, calificación 85 (100/69/97),
  recuperación 63. PulseApp iPhone (versión 6/11): 23:02–09:48 (a las 9:20 marcaba 09:19 y siguió alargándose mientras estaba en la cama con el
  móvil), 10:10, 36/367/54/189, VFC 82, FCR 62, calificación 87 (100/72/94), recuperación 52. Código real (check/n07/N.kt) = app.
  - Causa: 23:02–23:34 y 09:20–09:48 la muñeca está TAN quieta como dormido (giro 1,4–1,5, 60 s quieto): el inicio por quietud y el modelo lo
    daban por sueño (09:20–09:48 como REM, pulso 63–73 frente a 55–58 justo antes).
  - **Inicio y fin despierto en la cama (7/11, Android + iOS `SleepStager.trimBounds(st, hr, gyro, steps, off)`)**:
    inicio → si en los primeros 40 min hay un despertar ≥ 5 min y antes de él ≥ 15 % de los minutos tienen giro ≥ 3 °/s (muñeca inquieta),
    la noche empieza tras ese despertar (7/11 21 % de minutos; el resto de noches 0–10 %: 26/10 y 5/11, con despertar de 6 y 11 min, 0 y 3 %).
    fin → desde un giro ≥ 6 / paso / despertar (en las últimas 2 h) el pulso se queda ≥ 7 lpm sobre la media hora anterior hasta el final
    (≥ 10 min) → la noche acaba ahí. Arnés check/edge07 (dump.csv + scratchpad edge.py, búsqueda de parámetros; la regla del inicio SIN el giro
    rompía 26/10 y 5/11, y el pulso no separa: muchas noches empiezan con +7–31 lpm). Código real 22 noches: inicio solo cambia 7/11
    (23:02 → 23:50, WHOOP 23:39: tras el recorte la 2.ª pasada marca 23:47–49 despierto); fin 2,6 → 1,5 min de error medio: 7/11 09:48 → 09:17
    (WHOOP 09:19), PERO 26/10 07:24 → 07:03 (WHOOP 07:17: siguió contando 14 min con el pulso alto) → solo respaldado por una noche; revisar
    con más mañanas en la cama. MAE D/L/P/R 9,0/21,9/11,6/18,7 → 8,7/24,5/10,9/17,5, VFC 1,53 → 1,47. 7/11: 28/308/70/162, VFC 90,4, FCR 61 →
    recuperación 64 (WHOOP 63; con su VFC/FCR la fórmula da 60; antes 52). Con datos hasta las 09:20 el fin es 09:20; desde 10 min después, 09:17
    fijo. Sigue: REM +48 / ligero −71 en esta noche larga (capturas en check/hyp/n07). `night_recalc_v14` / iOS 14.
    **Ajuste (7/11, tras el aviso del usuario: se durmió 23:39 y despertó 09:19)**: la 2.ª pasada del modelo ya no vuelve a exigir 10 min seguidos
    dormido al principio (`keepStart`: el despertar corto 23:47–49 retrasaba el inicio a 23:50) y el fin acaba en el ÚLTIMO giro ≥ 3 °/s o paso de
    los 3 min siguientes al giro que lo dispara (09:17 y 09:19 → 09:19). 7/11: 23:40–09:19 (WHOOP 23:39–09:19), 31/317/70/162, VFC 89,8, FCR 61 →
    recuperación 63 (WHOOP 63). Las otras 21 noches salen idénticas. Con datos hasta 09:21/09:25/09:28 el fin va por 09:20/09:24/09:26 y desde las
    09:30 (10 min de pulso alto) queda en 09:19 fijo.
    CI de iOS nuevo "Comprobar el recorte y las fases de la noche" (ios/Tests/stager: 7/11, 26/10 y 5/11 con SleepStager.stage completo, Swift = Kotlin).

- **7/11→8/11 (23.ª referencia, fútbol 16:59–19:55 esfuerzo 19,0 + 2 paseos la víspera, acostarse 01:46)**: WHOOP ORIGINAL (capturas; el usuario
  editó después el final a 10:08) 01:46–09:53, cama 8:07, dormido 7:49, 18/304/93/72, VFC 67,7, FCR 61, resp 13,3, calificación 79 (88/53/96),
  recuperación 36. PulseApp iPhone (versión 7/11): 01:42–10:08, 8:18, 8/304/90/104, 2 despertares (WHOOP 8), VFC 73, FCR 62, calificación 80
  (92/54/98), recuperación 40. Código real (check/n08/N.kt) = app; la versión del 5/11 (3550d1e, worktree /tmp/claude-0/old) da EXACTAMENTE lo
  mismo en esta noche → no es un empeoramiento por cambios recientes. 23 noches con el código actual: 16/10–30/10 MAE D/L/P/R 7,5/18,1/10,9/13,7,
  VFC 1,25; 1/11–8/11 13/32,9/10/26,9, VFC 2,31 → las noches viejas salen mejor porque se usaron para entrenar el modelo de fases y ajustar la VFC.
  - Despierto 8 vs 18: tras 3 h de fútbol casi sin moverse (28 giros de 6–31 °/s con ≥ 42 s quieto, 1 minuto con pasos) → las reglas de despierto no saltan.
  - Fin 10:08 vs 09:53: pulso 67–70 desde 09:44 con la muñeca quieta; la regla del fin (≥ +7 lpm) no salta (+2).
  - **VFC +5,4 (73,1 vs 67,7)**: con las fases EXACTAS de WHOOP (captura digitalizada, check/hyp/dig08.py → n08/hyp08.json) sale 71,9 → NO son las
    fases. Toda la noche sin fases 66,2. Probado con 23 noches (scratchpad v08b.py, v08c.py, v08d.py; dump check/n08/dump.csv): P+L actual LOO 1,98
    (≤2: 12, ≤3: 16) · solo toda la noche 3,27 · + REM / + toda la noche / + % REM / peso al final 2,0–4,6 · recortar diferencias 1–5 %, filtro 15–25 %,
    quitar tramos con latidos rechazados: 1,98–3,50; ninguna baja el 8/11 de 71 y ninguna mejora el conjunto. Ningún rasgo de la noche explica el
    error (|r| ≤ 0,32: duración, cobertura de RR, FCR, pulso 1.ª hora, P/L, variabilidad, % REM). Código real: 23 noches MAE 1,62, ≤2 en 14, ≤3 en 20.
    Con su VFC/FCR la fórmula de recuperación da 35 (WHOOP 36) → la recuperación +4 es solo la VFC. NO se cambia nada (no hay regla general).
  - **IA de WHOOP (8/11 tarde)**: VFC = varios tramos del sueño combinados, más peso al profundo y SOBRE TODO a su último tramo; no sabe las horas
    exactas ni si se reprocesa la señal en la nube. Probado otra vez con 23 noches (scratchpad v08e.py: peso creciente hacia el final y extra al último
    bloque de profundo de NUESTRAS fases): el 8/11 baja 73 → 70, pero el conjunto empeora (LOO 1,99 → 2,0–2,8) → no se aplica. Con las fases EXACTAS de
    WHOOP del 8/11 (v08f.py) su último bloque de profundo (05:05–05:22) da RMSSD 64,7 (WHOOP 67,7) y los primeros 60–89: cuadra con la IA en esta noche,
    pero el 23/10 con 8 noches y las fases de WHOOP "último profundo" daba MAE 9,8 → no es regla general. Revisar en la ronda de fases (si el profundo
    nuestro cae donde el de WHOOP, volver a probar el peso al último bloque).

- **8/11→9/11 (24.ª referencia, domingo tranquilo, ahorro de batería activo desde el sábado 13:00)**: WHOOP (API) 22:40:46Z–06:44:48Z (23:40–07:44),
  dormido 7:28, 36/235/140/74, 4 despertares, 93,6 %, VFC 86,96, FCR 58, resp 13,4, calificación 82 (89/66/94), recuperación 64; necesidad 504 min
  (470 + 2 + 32 deuda). PulseApp iPhone: a las 8:14 23:42–07:44, VFC 86, recuperación 63; a las 9:08 –07:49, VFC 87, recuperación 64; calificación 85
  (96/69/94). Código real con todos los datos (check/n09/N.kt): 23:42–07:48, 26/300/104/57, VFC 86,8, FCR 58.
  - **Fin de la noche 8/11 alargado hasta las 13:16 con los datos del domingo (9/11, Android + iOS `trimBounds`)**: tumbado despierto en el sofá/cama
    10:15–13:16 con la muñeca inquieta (giro ≥ 3 °/s en el 48 % de los minutos). Dormido, en 24 noches, ningún tramo de 45 min pasa del 24 %.
    Regla: desde un minuto inquieto hasta el final (≥ 45 min) Y sus primeros 45 min con ≥ 40 % de minutos inquietos → la noche acaba antes
    (`END_RESTLESS_MIN/FRAC` / `endRestlessMin/Frac`). Sin la 2.ª condición cortaba a las 09:03 (el tramo largo arrastraba minutos dormidos).
    24 noches: solo cambia la 8/11 → 01:42–09:52 (WHOOP original 09:53), 8/307/90/86. Test de Swift con la noche 8/11. `night_recalc_v15` / iOS 15.
    Esto también arregla la necesidad de la 9/11: con la 8/11 de 11 h dormida la deuda salía 0 (horas vs necesidad 96 %, WHOOP 89 %).
  - Fases 9/11: hipnograma de WHOOP leído (check/hyp/dig09.py → n09/hyp09.json, totales = API al minuto). De nuestros 104 min de profundo, 100 caen
    en el profundo de WHOOP (precisión 96 %), pero faltan 46 min: 04:21–04:42 (tenemos 04:27–04:35), 06:10–06:18 (nada), 01:48–01:51, 02:01–02:08,
    02:27–02:32. REM 38 de 81 coinciden. Para la ronda de fases.
  - **Batería (band_battery.csv 5/11→9/11)**: con movimiento 0,53–0,63 %/h (noche 0,53–0,56, día 0,62–0,69); sin movimiento (ahorro) sábado 13:06–16:40
    0,62 %/h, domingo 12:27–19:57 0,48 %/h. Diferencia ≤ 0,15 %/h (~1–3 % al día), del orden del ruido (escalones de 0,25–0,3 %). ~7 días por carga.
- **9/11 (2.ª parte)**:
  - **El ahorro de batería NO paraba el movimiento**: 7/11 13:04 y 8/11 12:00 la orden 106 [0,0] respondió "código 0" pero motion_minutes tiene 60 min/h
    toda la tarde (y el registro sigue con "🚶 Minuto"). La comparación de batería con/sin ahorro de antes NO vale (siempre hubo movimiento).
    Batería medida 0,53–0,69 %/h (~7 días); WHOOP (su IA) dice ~7 %/día (14 días). Ahora (Android + iOS) parar = 106 [0,0] + 82 STOP_RAW_DATA + 63 [0]
    (noop: la 63 es la que corta el chorro tipo 43); arrancar = 63 [1] + 81 + 106 [1,1]; al conectar, si no se quiere movimiento, se para.
    Registro: "✅ Movimiento parado de verdad" / "⚠️ sigue llegando" a los 2 min y "⚠️ no llega nada" (reintento) a los 90 s de arrancar.
    Pulso en directo (orden 3) siempre ON = como la difusión de FC de WHOOP: posible causa principal del gasto, sin probar (los RR salen de ahí).
  - **Alarma de la pulsera (Android + iOS)**: órdenes de noop: SET_ALARM_TIME 66 [1, unix u32 LE, 0, 0] (antes SET_CLOCK), DISABLE_ALARM 69 [1],
    RUN_HAPTICS_PATTERN 79 [2, 3, 0, 0, 0] (patrón de la alarma de WHOOP). Mi WHOOP: "Despertador con vibración" (hora de despertar de Inicio,
    `alarmEnabled`/`alarmArmedUnix`, se rearma al conectar y cada minuto/5 min si cambia la hora o ya sonó) y "Probar vibración". La app de WHOOP
    también manda 66 (su alarma): la última que se ponga gana. SIN PROBAR en la pulsera.
  - **Monitor de salud**: WHOOP 9/11 VFC 79–102, FCR 56–61, resp 13,3–13,5, SpO2 95–100, temp +0,9 (−0,4…+0,5). Con sus valores: media ± 0,85 sd
    (muestral) de 30 días encaja el 9/11 y deja dentro la VFC 78 del 1/11 (14 días no). Antes ± 1 sd con suelo del 5 % (resp 12,7–14,0).
    Provisional (2 días). `HEALTH_RANGE_SD`. Informe PDF de WHOOP: gráficas de 30 días y medias de 6 meses (sin rangos numéricos).
  - **Temperatura de la piel SÍ se puede**: registros v18 → whoop_bio_log.csv (iOS). Mediana dormido 19/20/21/10: 25,52/25,29/26,72 vs WHOOP
    32,66/32,37/34,21 (WHOOP ≈ 32,37 + 1,28·(nuestra − 25,29), cuadra en las 3). WHOOP muestra la diferencia con la media de 30 noches
    (34,68 − 33,80 = +0,88 ≈ +0,9). Falta: más noches con whoop_bio_log para validar y guardarla por día.
  - **Esfuerzo**: WHOOP 9/11 0,36 en la API con updated_at 07:07 (no se actualiza por la mañana); PulseApp hasta 07:07 da 0,12, hasta 08:52 0,89.
    8/11 (día tranquilo tras el partido): ventana de WHOOP, FCR 59 → 5,05 sin paseo, 6,33 con el paseo (WHOOP 4,04 con paseo 2,97) → sesgo de
    día +1–2 (check/n30/Z7.kt). Paseo 19:08–19:27 (WHOOP, zona 0, FC media 90) no detectado: sí había movimiento (≈100 pasos/min) pero
    `detectWalks` pide FC media ≥ 26 % de reserva (≈ 94). Para la ronda de esfuerzo/actividades (cuidado: el paseo de 92 min a FC 86 del 24/10 no es de WHOOP).
  - Recuperación 64 → 63 tras el recálculo v15: la noche 8/11 pasó de VFC 71,2/FCR 64 (la de las 13:16) a 72,7/62 → la línea base de FCR baja y
    hoy (58) cuenta algo menos (arnés check/n07/r/R2.kt: 63 → 62 con 86,8). La 8/11 nueva está más cerca de WHOOP (67,7/61).
  - iOS: las pantallas que cargan (Sueño, Esfuerzo, Recuperación, Estrés, fuerza, comunidad) muestran el logo animado (`ScreenLoading`) en vez de la ruedecita.
- **9/11 (3.ª parte, tras la prueba del usuario)**: "Probar vibración" con 79 [2,3,0,0,0] (noop = formato de la 4.0) → "fallo"; 106 [0,0] y 82 → "código 0"
  y el movimiento siguió (120 mensajes en 2 min); 63 → "fallo". goose (5.0) usa otros formatos → cambiado (Android + iOS):
  - Movimiento OFF = 106 [1,0] (revisión 1); ON = 81 + 106 [1,1] (sin 63).
  - Alarma: SET 66 [4, id 1, unix u32, subseg u16 (1/32768), efectos 47,152,0×6, bucle u16 0, repeticiones 7, 30 s] (20 bytes), RUN 68 [2, 1]
    (vibrar ahora), GET 67 [4, 1], DISABLE 69 [2, 0xFF]. Probar vibración = SET + RUN (si el despertador está apagado, DISABLE a los 45 s).
    Respuestas de 66–69 y 106 se escriben enteras ("⏰ Respuesta a la orden N: <hex>", [13] = estado: 1 patrón válido, 5 reproducido,
    6 fallo, 8 ocupado, 10 hora no válida, 11 id no válido). Eventos: 57 alarma de la pulsera, 58 alarma de la app, 60 vibración, 100 fin.
  - **Temperatura de la piel (Android `SkinTemp.kt` + iOS `Core/SkinTemp.swift`)**: mediana de whoop_bio_log (u16/128) en la ventana de sueño × 1,28
    (= u16/100). 9 noches (19–21/10, 4–9/11) frente a skin_temp_celsius de WHOOP: r 1,000, dejando una fuera 0,01 °C; código real con las ventanas
    de PulseApp (check/skin/S.kt) ±0,04. skin_temp_days.csv por noche (DailyMetricsUpdater al cerrar el día, HomeData para el día mirado; la
    de hoy solo en memoria). Monitor de salud: diferencia con la media de las 30 noches anteriores, rango ± 0,85 sd, "cerca de −x a +y"; cuenta
    como dentro salvo > 0,5 °C fuera del rango (WHOOP daba ✓ con +0,9 y −0,4…+0,5). La importación de WHOOP guarda su temperatura
    ("Temp. cutánea (grados centígrados)") → con el export hasta 22/10 + PulseApp 4–8/11 el 9/11 da +0,93 (WHOOP +0,9). `night_recalc_v16` / iOS 16.
- **9/11 13:22 — PROBADO en la pulsera (iPhone)**: "Probar vibración" VIBRA. 66 → `01 04 01 00` (OK, revisión 4, estado 1 = patrón válido), 68 → `02…`
  (pendiente) y luego `01 02 05 00` (5 = reproducido); eventos 56 (alarma puesta), 58 (alarma de la app), 60 (vibración), 100 (fin, 30 s después).
  Movimiento OFF 106 [1,0] → `01 01 00 00` y "✅ Movimiento parado de verdad (0 mensajes en 2 min)": el ahorro de batería YA funciona.
  El aviso "⚠️ sigue llegando (17)" de las 13:25:16 era la comprobación de una parada anterior que contó un arranque posterior → ahora cada
  comprobación solo vale para la última orden (`imuGen`, Android + iOS). Falta: medir la batería con el ahorro de verdad (band_battery.csv).

- **Planificador de sueño como WHOOP (9/11, Android `SleepAlarm.kt` + `SleepPlannerDialogs.kt`, iOS `Core/SleepAlarm.swift` + `UI/SleepPlannerScreens.swift`)**:
  "Editar hora de despertar" abre el planificador: "Tu alarma se activará a las X. Acuéstate a las Y para obtener el 100 % del sueño requerido",
  MAÑANA QUIERO (lograr 100 % / mejorar 85 % PROVISIONAL), tiempo en cama = meta + tiempo medio despierto (media de 14 noches, PROVISIONAL: WHOOP
  pone 30 y nuestra media de sus noches da ~27) → "Tu recomendación de sueño" (referencia + esfuerzo + deuda − siestas). Hora sugerida de acostarse
  en Inicio = despertar − tiempo en cama (antes solo la necesidad). Alarma on/off, modo (hora exacta / objetivo de sueño / en verde), hora, y
  "Mi horario" (días con hora y modo o "no usar alarma"; si está activo manda sobre lo demás). La alarma de la pulsera se pone siempre a la hora
  de despertar; en objetivo/en verde el móvil mira cada 5 min en los 90 min de antes (noche hasta ahora, sigue dormido, dormido ≥ meta o
  recuperación ≥ 67) y lanza 68 + quita la de la hora fija (69) a los 60 s. Al guardar: pantalla "Guardando… Mantén tu WHOOP cerca" con el logo
  hasta la respuesta de 66 ([12]=1 y [14]=1) o 69 → "¡Correcto!" (10–12 s sin respuesta → "No se pudo guardar"). La vibración se para con
  DOS TOQUES en la pulsera (probado 9/11). SIN PROBAR: modos inteligentes y horario en la pulsera.
  **IA de WHOOP (9/11 tarde)**: "Lograr mi sueño necesario" = 70/85/100 % de la necesidad (aplicado); "Mejorar mi sueño" = regularidad + necesidad con
  cambios graduales, mira tus horarios de 28 días, sin % fijo (regla no publicada → PulseApp apunta al 100 %, PROVISIONAL; pedir capturas con "Mejorar"
  para ver cómo cambian las horas). Tiempo promedio despierto: margen según tu eficiencia, nº de noches no publicado → media de 28 noches redondeada
  hacia ARRIBA a 5 min (24 noches API 17/10→9/11: 26,8 → 30 = WHOOP; un dato; con las noches de PulseApp la media ronda 28–29 → 30, ojo si pasa de 30
  daría 35). "Óptimo" (barra azul) = franja sin depender de la alarma; "Sugerido" (horas blancas) = con tu alarma. Óptimo 9/11 22:45–07:35 NO es tu
  horario medio (24 noches: acostarse 23:22 / levantarse 08:00 de media, mediana 23:11–07:50) → regla desconocida, no se muestra todavía.
  **Capturas "Mejorar mi sueño" (9/11 17:36)**: despertar 7:30 → acostarse 22:45, 8:45 en cama, "66 % de regularidad mañana"; despertar 8:30 → 23:15,
  9:15, 74 %; Óptimo 22:45–07:35 en las dos (no depende de la alarma). Aplicado (Android + iOS `SleepAlarm.plan(…, nights, naps)`):
  regularidad prevista = `sleepConsistency` (−4) de la noche planeada con las 3 anteriores → código real (check/plan09/P.kt) con las noches de
  WHOOP 67/75, con las de PulseApp 67/76 (W 66/74): el −4 se confirma de forma independiente. PROVISIONAL (dos puntos): Óptimo = tiempo en cama al
  100 % redondeado a 5 min acabando en la hora media de despertar (hora local) de las noches del mismo tipo de día (L–V / S–D) de 28 días, redondeada
  a 5 → 22:50–07:40 (W 22:45–07:35; laborables 17/10→9/11 media 07:38, mediana 07:42; en hora de invierno fija 07:20). Mejorar = a mitad de camino
  entre la hora para el 100 % de la necesidad y la del Óptimo, redondeado a 15 min → 22:45 y 23:15 = WHOOP. Mensaje como WHOOP ("Acuéstate hoy a
  las X para lograr un N % de regularidad del sueño mañana") y fila ÓPTIMO bajo el tiempo en cama. Faltan más días para confirmar el Óptimo.

- **9/11→10/11 (25.ª referencia, lunes tranquilo, acostarse 22:50)**: WHOOP (API) 21:50:37Z–06:30:52Z (22:50–07:30), dormido 8:07, 33/318/114/56,
  12 despertares, 94 %, VFC 102,78, FCR 58, resp 13,4, calificación 84 (97/68/94/1), recuperación 90, temp 33,80. PulseApp iPhone (versión del 9/11
  mañana, no pudo instalar la última): 22:51–07:36, 8:04, 41/292/83/109, VFC 103, FCR 57, resp 13,5, calificación 84 (96/68/92/0), recuperación 83.
  Código real (check/n10/N.kt, hr_log_37 + motion_minutes_25) = app. Con la VFC/FCR EXACTAS de WHOOP la fórmula da también 83 (check/n07/r/R3.kt)
  → −7 de la fórmula de recuperación (el mayor de las últimas noches). Profundo −31 / REM +53. Capturas en check/hyp/n10.
  - **Fin de la noche en tiempo real (10/11, Android + iOS)**: a las 07:30 PulseApp marcaba 06:47 y más tarde 07:36. Reproducido cortando los datos
    (check/n10/cut, mkcut.py, T3.kt): hasta las 08:00 → 06:47. Dos causas: (1) la regla del pulso alto al final (7/11) saltaba al dormitar 06:48–07:30
    (61–72 lpm con ratos a 54–58, REM); ahora además el pulso NO puede volver a ≤ base + 4 en ningún rato de 5 min (`END_HR_RETURN`); (2) `motionBounds`
    cortaba en 07:14: el último rato quieto aún no había terminado (07:18–07:31, < 15 min) y el despertar 07:15–07:17 duraba 3 min (permitidos 2).
    Ahora un rato quieto que llega al último dato cuenta (≥ 5 min, `ONGOING_MIN`) y el hueco de giros puede ser de 3 min (`END_EXT_GAP`).
    Resultado 10/11 a las 07:20/07:28/07:31/07:36…08:45: 07:19/07:27/07:30/07:35 (WHOOP 07:30). 7/11 igual a cualquier hora (09:19). 25 noches con todos
    los datos: solo cambian 16/10 07:24 → 07:25 (W 07:25) y 26/10 07:03 → 07:23 (W 07:17); MAE iguales. Test de Swift ampliado: también compara
    `motionBounds` (6 casos, uno el 10/11 a las 07:31; check/n10/sw/X.kt). `night_recalc_v17` / iOS 17.
  - **La alarma no vibró (10/11)**: tenía "Despertador con vibración" activado. Sin whoop_service_log no se puede confirmar; causa probable: con las dos
    apps conectadas la app de WHOOP manda su alarma (66) o la quita (69) al sincronizar y gana la última. Ahora (Android + iOS) si llega la respuesta a una
    66/69 que no mandó PulseApp y hay alarma puesta, PulseApp la vuelve a poner a los 10 s (máx. 1/min) y lo apunta ("⏰ Otra app (WHOOP) ha cambiado…").
    **CONFIRMADO con whoop_service_log_15 (10/11 tarde)**: 22:50:36 PulseApp pone la alarma a las 07:25 (respuesta 01 04 01 = válida) y 22:54:05 llega la
    respuesta a una 69 que NO mandó PulseApp (la app de WHOOP, justo antes de su descarga de historial de las 22:54:06) → alarma borrada. También 69 ajenas
    el 9/11 13:45, 13:53, 16:13–16:15 y 22:49:31 (no en cada sincronización). PERO 07:24:21 PulseApp (versión vieja) volvió a mandar 66 para las 07:25
    (válida, sin 69 ajena después) y tampoco vibró → sin explicar (payload idéntico al de goose). Añadido (Android + iOS): eventos 56/57/58/59/60/100
    SIEMPRE al registro con su cuerpo ("🔔 Evento de alarma/vibración"), y entre 10 y 1 min antes de la alarma se lee la alarma guardada (67 [4,1]).
    Falta whoop_history_raw.txt de esa mañana para ver si hubo evento 57 a las 07:25.
    **CAUSA ENCONTRADA (10/11 17:00, whoop_service_log_16, prueba a las 16:58 con la versión nueva)**: 16:56:26 66 para las 16:58 (evento 56 con
    hora 0x6AF33F08 = 10/11 16:58; GET 67 lo confirma) pero 16:57:27 PulseApp volvió a mandar 66 y el evento 56 trae 0x6AF49088 = **11/11** 16:58:
    `SleepAlarm.next` (y antes `nextAlarmUnix`) daba por pasada la alarma cuando faltaba < 1 min (`t <= now + 60`) → saltaba a mañana y la reescribía.
    Lo mismo a las 07:24:21 del 10/11 (versión vieja). Ahora (Android + iOS) la de hoy sigue siendo la próxima hasta 2 min DESPUÉS de su hora
    (`t <= now − 120`), así no se toca mientras suena; luego se pone la de mañana. `nextAlarmUnix` (iOS, ya sin uso) borrado.

- **10/11→11/11 (26.ª referencia, martes tranquilo, acostarse 00:19)**: WHOOP 00:19–08:19, 27/265/95/94, 94 %, VFC 108,59, FCR 57, recuperación 95.
  PulseApp iPhone: 00:19–08:20, 31/272/94/84, VFC 106, FCR 58, recuperación 85. Código real (check/n11/N.kt) = app (VFC 106,4). 26 noches MAE
  D/L/P/R 8,7/24,2/12,0/18,4, VFC 1,51, FCR 0,65. Con la VFC/FCR EXACTAS de WHOOP la fórmula da 87 (−8) → de los −10, −8 son la fórmula y −2 los datos.
  Tercera vez con −8 en lo alto (31/10, 10/11, 11/11). Sesgo con WHOOP real 80–100: −2,8. Calibrar el tramo alto (scratchpad rec30/hi.py) en línea
  3,53 → 3,58 (no mejora) → NO se cambia; revisar con más noches altas.
  **Batería (band_battery_1.csv 5/11→11/11)**: carga ~0,65 %/min (14 → 85 % en ~1 h 15 min). Desde 9/11 13:22 (ahorro de verdad) día sin movimiento
  0,39/0,49 %/h; noches con movimiento 0,80/1,12 %/h, pero antes (con más batería) 0,41–0,62 → el % baja más rápido con poca batería (no lineal),
  no se puede separar el efecto del movimiento. 85 % → 11 % en 5,3 días (~6 días por carga; WHOOP dice ~14 días sin PulseApp).

- **11/11 (2.ª parte)**:
  - **Esfuerzo del día (Android + iOS `Formulas.DAY_STRAIN_FLOOR` / `dayStrainFloor` = 0,03)**: 10/11 PulseApp 12,1 (funcional 10,5 + paseo 4,4) vs WHOOP
    10,9 (funcional 10,8; el paseo 20:30–20:55, FC media 95, WHOOP no lo detectó). Con las ventanas de WHOOP y SIN paseo seguía dando 12,0 → sobra
    el pulso del resto del día. 20 ciclos de WHOOP 20/10→10/11 (check/n30/Z9.kt, Z9b.kt, Z10.kt con el código real; FCR 59): despierto y FUERA de las
    actividades, lo que pase menos del 3 % de la reserva no suma (dentro de actividades nada; dormido sigue 0,05) → error medio 0,77 → 0,52,
    octubre 0,38 → 0,26, noviembre 1,16 → 0,77; descanso 25/10 +0,5 → −0,6, 1/11 +0,9 → −0,1. Probado y peor: escalar el resto del día, "máximo de
    entreno y día" (0,96), suma suave (1,30). Sigue sin explicar el 2/11 (pesas, WHOOP 4,68, nosotros +2,7). `strainOf(..., activities)`;
    MetricsCalculator.analyze recibe las actividades (HomeData). `night_recalc_v18` / iOS 18.
    Mañana 11/11: PulseApp hasta 08:23 0,20–0,22 = WHOOP 0,18 (la API no se actualizó desde las 08:23) → a la misma hora cuadra.
  - **IA de WHOOP (11/11 mañana)**: el esfuerzo del día usa el pulso de todo el día (a pulso bajo casi no suma, sin umbral publicado); un paseo no
    detectado igualmente cuenta por su pulso y "añadirlo no suma esfuerzo por duplicado"; detección = pulso + movimiento + esfuerzo (≥ 12 min,
    ≥ 0,1), sin mínimo de pulso/pasos publicado; "Fin del sueño" no fija la hora de pulsar (WHOOP delimita con el sensor); sin plazo fijo para
    procesar solo (en segundo plano si sincroniza). **Comprobado y aplicado (Android + iOS `Formulas.dayMuscleMinutes` y `activityLoadMinutes`)**:
    en el esfuerzo del DÍA los paseos no suman carga muscular ni base por minuto (solo su pulso, sin el suelo del 3 %). 20 ciclos (check/n30/Z11.kt,
    Z12.kt código real): 0,52 → 0,43; 8/11 5,55 → 3,98 (W 4,04), 24/10 18,92 → 18,72 (18,75), 7/11 19,47 → 19,31 (19,27). `night_recalc_v19` / iOS 19.
  - **"Sueño detectado" como WHOOP (Android `SleepPending.kt` + iOS `Core/SleepPending.swift`)**: al despertar WHOOP deja los anillos en "--%" con la
    tarjeta "Sueño detectado … FIN DEL SUEÑO →" y la fila "SUEÑO DETECTADO · PROCESO" hasta que lo procesas (11/11: seguía pendiente a las 08:23,
    1 h después de despertar; la API creó el sueño justo a esa hora). PulseApp: pendiente desde 5 min después del fin de la noche hasta que pulsas o
    2 h después (PROVISIONAL: pregunta a la IA de WHOOP). Procesar solo enseña lo calculado (prefs `pulseapp_sleep_processed`).

- **11/11→12/11 (27.ª referencia, fútbol 21:38–22:40 la víspera, WHOOP 14,9)**: WHOOP (API) 22:30:58Z–06:36:18Z (23:31–07:36), dormido 7:41,
  24/290/102/71, 7 despertares, 95 %, VFC 82,06, FCR 60, resp 13,4, calificación 84 (regularidad 82), recuperación 59. Capturas del hipnograma en
  check/n12/z. Código real (check/n12/N.kt, hr_log_4 + motion_minutes): 23:42–07:38, 31/274/95/77, VFC 86,0, FCR 59 → recuperación 57.
  - **Inicio (12/11, Android + iOS `ONSET_STILL` 10 → 9)**: quieto 23:31–23:39 (9 min), giro con 9 pasos 23:40, y el inicio quedaba en 23:42. Con 9 (u 8)
    solo cambia esta noche de las 27 → 23:31 (W 23:31), VFC 84,4 → recuperación 55. `night_recalc_v20` / iOS 20.
  - Recuperación: con la VFC/FCR EXACTAS de WHOOP la fórmula da 51 (−8). Con la línea base toda de WHOOP (scratchpad rec30, api.txt hasta 12/11):
    sesgo últimas 10 noches −3,3, 20 −2,6, 60 −0,3 (10, 11 y 12/11 −8 los tres). Corregir con el error de las noches anteriores mejoraría (k 7–14),
    pero en la app NO se sabe la recuperación de WHOOP → no se puede usar. Sin cambio; vigilar si el sesgo sigue.
  - Esfuerzo: 11/11 día PulseApp (ventanas de WHOOP) 15,43 vs 14,94. Noche 12/11 hasta 07:38: WHOOP 1,72 (máx 123 lpm en el ciclo, que NO está en
    nuestro pulso de esa ventana: máx 107 a las 23:30) vs PulseApp 0,44 (sin suelo 1,35) → sin explicar con un solo caso; 22 ciclos MAE 0,47.

  - 12/11 (usuario): la alarma SÍ vibró (arreglo de `SleepAlarm.next` confirmado). "Sueño detectado" al principio no salía y luego sí → al abrir la app
    nada más despertar faltaban los 5 min de `MIN_AWAKE` → ahora 0 (Android + iOS `SleepPending`).
  - **Fútbol 11/11**: PulseApp 21:20–22:38 vs WHOOP 21:38–22:40. De 21:20 a 21:37 pulso 92–100 (~29 % de reserva) con 9–17 pasos/min del móvil
    (calentamiento / espera) y a las 21:38–39 sube a 102 → 121. Mismo caso que 31/10 (−14) y 3/11 (−12), que se arreglaron con los pasos de la pulsera.
    Probado recortar solo por pulso (primer minuto ≥ zona 1): rompe 21/10 func, 26/10, 29/10 y 30/10 (empiezan por debajo de 112) → NO. Pedido
    band_steps.csv para ver si los pasos de la pulsera marcan el inicio (trimStartByBandSteps exige ≤ 5 pasos/min al principio).
  - Recuperación (pregunta del usuario: "VFC y FCR casi iguales y cambia mucho"): hoy VFC 82 (base EWMA14 90,9, media 30 d 89,7), FCR 60 (base 58,1)
    → fórmula 51 / WHOOP 59. El usuario ofrece pasar la recuperación de WHOOP: la corrección con el error de las 7 noches anteriores ×0,3 bajaría el
    error medio 3,57 → 3,39 (20/10+ 3,92 → 3,71), no arregla los −8 → no compensa pedírsela a diario. Pedida captura de "Hoy vs. últimos 30 días"
    de WHOOP (sus medias de referencia) + preguntas a su IA sobre la línea base.

  - **Inicio del fútbol por los pasos de la pulsera (12/11, Android + iOS `Formulas.trimByIdleBeforeCore` + `firstCoreMinute`)**: band_steps 11/11:
    21:20–21:27 5–15 pasos/min, 21:28–29 110/43 (andar), 21:30–21:37 0, 21:38 16, 21:39+ 69–133. Nuevo: si la regla de antes no recorta, el último
    tramo de ≥ 5 min con ≤ 5 pasos/min que acaba antes del 1.er minuto de núcleo (≥ 50 % de reserva) → empieza en el 1.er minuto con ≥ 10 pasos.
    Código real 31/10→11/11 (check/act25/D7.kt, OJO: BandSteps.read recibe la CARPETA): 11/11 21:20 → 21:38 (W 21:38); 31/10 18:16 y 3/11 21:11 igual;
    5, 6 y 7/11 sin cambios. Solo entrenos (las suaves no). Esfuerzo del partido 15,19 → 15,15 (W 14,89). `act_soft_clean` 3 / iOS 3.
  - **Recuperación con la referencia que describe la IA de WHOOP ("28 días con más peso a los 7 últimos")** (scratchpad rec30/w28.py, 206 noches,
    coeficientes reajustados): 28 d con los 7 últimos ×6: validación cruzada 3,93 → 3,85, en línea 3,65 → 3,52, desde 20/10 3,88 → 3,54; PERO
    ajustar con la 1.ª mitad y probar en la 2.ª 3,83 → 3,79 y al revés 3,95 → 4,03 (peor). Pesos ×1–×30, 5/10/14 últimos, 21–42 días: lo mejor
    ×6–×30 con 7 días. Ninguna variante arregla 10, 11 y 12/11 (84/90, 88/95, 52/59). Mejora pequeña y no en todas las pruebas → NO se cambia aún.
    Sus medias simples 13/10→11/11 (IA): VFC 90,8, FCR 57,9 (las nuestras con la API: 89,7 / 58,1).

- **12→13/11 (28.ª referencia)**: WHOOP (API) 22:38:08Z–06:59:16Z (23:38–07:59), 41/281/123/57, 12 despertares, 94 %, VFC 86,30, FCR 60, resp 13,7,
  calificación 88, recuperación 64. Código real (check/n13/k/N.kt, OJO: java con -Duser.timezone=Europe/Madrid): 23:24–07:56, 26/318/108/61, VFC 82,2,
  FCR 60 → app ~53 (−11). Con la VFC/FCR EXACTAS de WHOOP la fórmula da 58 → −6 de la fórmula y −5 de nuestra VFC. Inicio −14 min.
  **Recuperación: salto de WHOOP desde el 10/11** (fórmula con valores de WHOOP: 1–9/11 entre −5 y +4; 10/11 −8, 11/11 −8, 12/11 −8, 13/11 −6;
  26/10→13/11 sesgo −3,3). Probado (scratchpad rec30: per.py, wf.py, sdw.py, bias.py, corr.py, w28.py) y NADA lo arregla de forma general: reajustes
  con más peso a lo reciente o ventanas 60–120 d (peor), sd del percentil 60–365 d o fija (peor), corrección del sesgo de las últimas 7–28 noches
  (26/10+ 4,05 → 3,3–4,2 pero empeora sep–oct y no prevé el salto), 28 d con los 7 últimos ×6 (últimas igual). Temperatura, SpO2, respiración,
  sueño: |r| ≤ 0,3. Ajuste solo con 26/10+ da pendiente de VFC 57 (vs 41). Plan: si 2–3 noches más siguen en −6/−8 con los valores de WHOOP,
  es un cambio de WHOOP → recalibrar con las noches desde el 10/11 (escalón).
  **App de WHOOP (captura del App Store 13/11)**: 5.78.0 "hace 3 días" (≈ 10/11, el mismo día del salto), 5.77.0 hace 1 semana; notas genéricas.
  La IA de WHOOP no confirma ni niega cambios del 8–10/11. Coincidencia a vigilar (la recuperación se calcula en su nube).
- **Avisos falsos "Actividad completada" (13/11, sentado en la oficina)**: 09:35 y 10:20. Causa (check/n13/w: W.kt detección con la ventana
  deslizante de 36 h, S.kt simula guardar/avisar): el borde de la ventana cortaba el fútbol del 11/11 (21:38–22:38) → a las 09:35 se veía
  21:35–22:38 (sin el rato parado de antes, el recorte por pasos no actúa) y adelantaba el inicio; a las 10:20 un trozo "suave" 22:20–22:43
  alargaba el final; cada cambio contaba como detectada. **Arreglo (Android + iOS `AutoActivityScanner`)**: no se toca nada que empiece en las
  3 primeras horas de la ventana (`EDGE_MARGIN_MS` / `edgeMarginMs`) y solo avisan las actividades NUEVAS (alargar/recortar/clasificar no).
  Simulación 12/11 08:00 → 13/11 10:40: antes 4 avisos (= el registro) y fútbol 11/11 21:35–22:43; ahora 2 (18:19–18:44 y 20:52–22:01, los de verdad)
  y el fútbol se queda en 21:38–22:38. En el móvil del usuario el fútbol 11/11 ya quedó 21:35–22:43 (se puede editar a mano).

- **COMPARACIÓN COMPLETA PulseApp vs WHOOP 22/10→14/11 (14/11, código real; herramientas rehechas: /home/claude/check/kc.sh compila el núcleo
  SIN Android con stubs propios (Maven está bloqueado), run.sh ejecuta arneses; cmp/whoop.py = datos de la API; cmp/Nights.kt, Day.kt, Rec.kt,
  Cal.kt; sleep_cmp.py, day_cmp.py, sleepscore.py, calib.py)**. 23 noches (MAE / sesgo): inicio 1,8 min, fin 1,8, dormido 8,9, despierto 9,8 (+3),
  ligero 26,8, profundo 14,1 (−8,5), REM 21,0 (+8,7), VFC 1,9 ms, FCR 0,5, respiración 0,36 (−0,25), eficiencia 2,2 (−1,8). Calificación del
  sueño 1,8, horas vs necesidad 1,6, regularidad 3,4, necesidad 9,9 min (deuda −4,5). Recuperación de la app 4,1 (sesgo −1,2), con la VFC/FCR
  de WHOOP 4,0. Esfuerzo del día 0,99 (sin los 2 entrenos no detectados ~0,4), calorías del día ±1–2 % (salvo el ciclo doble 30/10, noche 30→31
  sin grabar), pasos con la pulsera ±0,3 %. Entrenos: 29 de 34 detectados (los 5 que no: funcional 29/10 y pesas 9 y 13/11 PUESTOS A MANO/con
  el entrenador en WHOOP, paseos 31/10 y 8/11 de FC media 90–95), esfuerzo ±0,42, kcal ±24, inicio ±2,7 min, fin ±7,2; 1 paseo de más (10/11).
  - **Escalón de WHOOP desde el 10/11 APLICADO (Android + iOS `Formulas.REC_WHOOP_STEP` 7,4 / `recoveryStep(fecha)`)**: con la VFC/FCR de
    WHOOP la fórmula da −8, −8, −8, −5, −8 del 10 al 14/11 (antes, 23/10–9/11, sesgo −0,9) y la app de WHOOP se actualizó a la 5.78 ese día.
    Constante de 59 a 95. Recuperación con datos WHOOP 4,13 → 2,70 (±5: 73 → 91 %); la de la app 4,14 → 3,50 (±5: 77 → 86 %).
    `Formulas.recovery(…, date)`: HomeData pasa el día (los días antes del 10/11 sin escalón). 14/11: app 81 vs WHOOP 78 (VFC 101,8 vs 94,2).
  - **Calibración personal con el export (Android `RecoveryCalibration.kt` + iOS `Core/RecoveryCalibration.swift`, al importar)**: ajusta los
    4 números de la recuperación con las noches importadas (misma línea base que la app) y SOLO los usa si hay ≥ 90 noches y en validación
    cruzada fallan ≥ 0,3 menos que la general (prefs `rec_personal_coef` / iOS `pulseapp_rec_personal_coef`; el mensaje del import lo dice).
    Con tu export: 190 noches, calibrada 3,91 / general 3,86 → se queda la general (correcto). Ajustando SOLO con el export y probando
    23/10–9/11: 30 noches 5,5 · 90 3,6 · 190 3,3 (general 3,2). Amigo simulado (mismo ruido, otra respuesta): general 8,2 → calibrada 4,1;
    otro 5,3 → 3,7; igual que tú: se queda la general. CI de iOS "Comprobar la calibración de la recuperación" (ios/Tests/reccal, Swift = Kotlin).
  - **Deuda de sueño**: WHOOP usa (necesidad − dormido) × 0,50 unas noches y × 0,643 (= 0,5 × 9/7) otras; en el export (abr–oct) igual,
    sin patrón claro (más 0,64 en fin de semana, no por recuperación/calificación/regularidad). Del 11 al 14/11 todas 0,643. Pregunta para la IA.
  - **Línea base para otras personas (14/11, Android + iOS `BaselineProvider.computeFrom`)**: la EWMA partía de 88 ms / 58,5 lpm (TU línea base
    de WHOOP) → un amigo con VFC 46 sin importar su export salía en rojo 2–3 semanas (simulado: 16–31 en vez de 37–74). Ahora parte de la
    MEDIANA de las noches de la ventana. Simulación "Nico" (tus noches con VFC ×0,5 y FCR +5, check/cmp/sim_*.csv): con 25 noches importadas
    = tus mismas recuperaciones; sin importar, iguales a las tuyas desde la 3.ª noche (con 1–2 noches la base es ruidosa). Tu app 23/10→14/11
    vs WHOOP 3,50 → 3,45 (solo cambia 7/11 64 → 63). Test reccal regenerado (CV del export 3,86 → 3,89).
- **14→15/11 (29.ª referencia)**: WHOOP (API) 23:09:12Z–08:30:42Z (00:09–09:30), dormido 8:58, 23/378/92/68, 9 despertares, 96 %, VFC 91,27,
  FCR 59, resp 13,7, recuperación 73. Código real (check/cmp/Nights.kt, hr_log_40 + motion_minutes_28): 00:19–09:50, 30/365/67/110, dormido 9:02,
  VFC 90,4, FCR 59, resp 13,5 → recuperación 71 (con la VFC/FCR de WHOOP 72). Inicio +10 (despertar 00:18 con FC 70), fin +20 (09:30–09:50 quieto,
  giro 1,4–15, FC 60–74; mismo caso que 26/10, una noche → no se toca). 14/11 con la versión nueva 88 (WHOOP 78): sin el escalón daba 81 porque
  dos errores se compensaban (fórmula −8 y nuestra VFC 101,8 vs 94,2); con la VFC de WHOOP da 78 exacto. App 10–15/11: con escalón MAE 4,0
  (91/90, 92/95, 62/59, 59/64, 88/78, 71/73), sin él 7,3.
  - Pendiente: VFC 14/11 +7,6 (noche de 10 h, REM 174 vs 133), fases (ligero ±27, REM ±21), paseos de FC ~90 sin detectar.
- **15→16/11 (30.ª referencia, domingo tranquilo tras funcional/entreno de 14,0 el 15/11)**: WHOOP (API) 21:12:52Z–06:55:28Z (22:12–07:55), cama 9:42, dormido 9:16,
  26/399/71/86, 8 despertares, 96 %, VFC 96,35, FCR 58, resp 13,2, calificación (rendimiento) 86, regularidad 70, recuperación 80. Código real (check/cmp/Nights.kt,
  hr_log_41 + motion_minutes_29, datos hasta 10:16 = 2 h tras levantarse): 22:13–07:53, dormido 9:10, 31/367/98/85, 11 despertares, 94 %, VFC 93,7, FCR 58, resp 12,9 →
  recuperación 76 (Rec.kt). Con la VFC/FCR EXACTAS de WHOOP la fórmula da 80 = WHOOP → los −4 son solo nuestra VFC (−2,6). Inicio/fin −1/−2 min. Fases: profundo +27,
  ligero −32 (REM y despierto bien). El fin queda en 07:53 aunque haya datos de después (no repite el patrón de 26/10, 10/11 y 15/11). 30 noches; escalón +7,4 sigue cuadrando.

- **17→18/11 (31.ª referencia, funcional 18:10–19:01 la víspera)**: WHOOP (API) 21:51:43Z–07:02:23Z (22:51–08:02), dormido 8:47, 24/291/108/128,
  12 despertares, 96,4 %, VFC 102,96, FCR 55, resp 13,2, calificación 95 (horas 100 / regularidad 84 / eficiencia 96,4), recuperación 87.
  Código real (check/cmp/Nights.kt, hr_log__3__1 + motion_minutes_3): 22:52–08:01, dormido 8:32, 38/343/84/85, 93 %, VFC 103,3, FCR 55 → recuperación 89
  (con la VFC/FCR de WHOOP 88). Calificación ≈ 90 (100/81,5/93); con los 3 valores de WHOOP la fórmula da 91,4 (−3,6, la peor junto a 30/10 de 24 noches
  de la API; MAE 1,67, reajustar no mejora: LOO 1,94). Fases mal esta noche (REM −43, profundo −24). 17/11: fin 07:52 vs 08:11 (−19).
  - **Esfuerzo 17/11**: app 12,1 = arnés (Day.kt) 12,07 vs WHOOP 11,39. Funcional con la ventana de WHOOP 11,29 (W 11,28: la fórmula clava); detectado
    18:08–19:05 → 11,70, y el resto del día suma 0,37 (WHOOP 0,11). Funcionales 10/11 10,93 (W 10,82), 12/11 11,23 (11,17) con su ventana.
  - **Fuerza con series (check/str18/St.kt)**: carga muscular que hace falta para dar el esfuerzo de WHOOP (ventana de WHOOP, FCR 59) frente al volumen
    efectivo de las series: 4/11 285 / 6844 · 9/11 302 / 5232 (app 6,49, W 7,35) · 16/11 1053 / 9838 (app 8,49, W 11,78; dominadas, fondos, copenhague 3×30).
    No sigue al volumen (ni separando peso externo / corporal, ni por repetición) → NO se cambia; pedidas capturas del registro de WHOOP de esas sesiones.

- **18→19/11 (32.ª referencia, fútbol 20:40–21:57 la víspera, WHOOP 13,4)**: WHOOP (API) 22:21:04Z–06:37:05Z (23:21–07:37), dormido 7:41,
  35/285/112/64, 10 despertares, 93,8 %, VFC 85,24, FCR 59, resp 13,7, calificación 90 (regularidad 86), recuperación 58, necesidad 469 + 28.
  Código real (check/n19, Nights.kt / k/S.kt / k/H.kt): 23:21–07:37 exacto, dormido 7:42, 34/311/70/81, VFC 80,2, FCR 59, resp 13,2,
  regularidad 86, calificación ≈ 89 → recuperación 51 (con la VFC/FCR de WHOOP la fórmula da 59 → los −7 son nuestra VFC).
  Fases: hipnograma leído de las capturas (profundo 115 / REM 59 ≈ API): de nuestros 70 min de profundo 68 caen en el de WHOOP, pero faltan
  02:47–03:11, 00:08–00:14, 02:01–02:05 y 06:21–06:28 (igual que 9/11: el modelo se queda corto de profundo, sesgo −8,5 en 23 noches).
  Con las fases EXACTAS de WHOOP la VFC sale 82,1 (W 85,2) → las fases explican ~2 de los 5 ms. Para la ronda de fases (capturas en check/n19/z).
  Día 18/11 (Day.kt): esfuerzo 13,66 (W 13,66), kcal 2329 (W 2331); fútbol 20:39–22:34 vs W 20:40–21:57 (fin +37: 22:00–22:34 a 95–126 lpm
  moviéndose; mismo patrón de finales, sin regla general), esfuerzo 13,39 (W 13,38), kcal 725 (W 656). Paseo 22:57–23:11 (FC 92–99,
  50–118 pasos/min) que WHOOP no registró. Sin cambios de código.
- **RONDA DE FASES 19/11 (Android + iOS)**: hipnogramas de WHOOP de 30 noches (16/10→19/11, sin 23–24/10 ni 7–8/11) leídos de TODAS las capturas
  de attachments (check/hyp2: py/find.py localiza las 4 pistas aunque la pantalla esté desplazada, py/dig.py + lab.py → labels.csv; totales a ±3 min
  de la API). Rasgos del código real (hyp2/k/F.kt, gancho `SleepStager.debugModelWindow` = ventana de la 2.ª pasada), entrenamiento en Python
  (py/common.py, exp.py, final.py, export.py). Nuevo modelo: mismos árboles (150 × 4, prof. 3) + la media de cada rasgo en ±7 min (`roll: [7]` en
  sleep_model.json, `SleepModel.features(…, roll)`), sesgo [1,5; 0; 0,3; 0,3], 30 noches. Validación justa dejando cada noche fuera, 27/10→19/11:
  acuerdo 76,8 → 79,1 %, MAE L/P/R 30,3/18,5/24,2 → 25,0/12,1/24,1, sesgo de profundo −11,1 → −1,6. Entrenando con octubre y probando noviembre
  P 18,5 → 15,0 / L 29,6 → 26,6. Con ±7 y ±20 no mejora. Kotlin = Python 99,9 % de minutos. 19/11 con la app: 34/291/107/64 (WHOOP 35/285/112/64).
  **La VFC NO mejora con mejores fases**: con las fases EXACTAS de WHOOP la VFC sale peor (MAE 1,93 vs 1,81 con las nuestras); con las nuevas 1,96;
  reajustar los coeficientes no mejora (LOO 2,1). Recuperación de la app 23/10→19/11 (27 días) 3,37 → 3,33, ±5 81 % (19/11 51 → 55, WHOOP 58).
  Con la VFC/FCR de WHOOP la fórmula (con el escalón) clava los últimos días (15–19/11: 72/80/99/88/59 vs 73/80/98/87/58) → lo que falla es nuestra VFC
  (±1,8 ms de media), que con los RR de la pulsera no baja más. Tests de iOS regenerados (sleep_ref.json, stager/nights.csv con check/regen/R.kt).
  `night_recalc_v22` / iOS 22.
- **Paseos (19/11, Android + iOS `Formulas.WALK_MIN_HRR` / `walkMinHrr` 0,28, antes 0,26)**: falsos al andar por casa tras cenar (10/11 95 lpm, 18/11 94);
  los de WHOOP 102–112 (24/10 ×2, 7/11 ×2). Con todo el pulso desde el 14/10 (check/n19/k/Wk.kt) quedan solo los 4 de WHOOP. No detectados (como antes):
  31/10 y 8/11 (WHOOP, ~90 lpm). Una vez al instalar (`walk_clean` 1 / iOS `pulseapp_walk_clean`) se borran los paseos automáticos sin editar de
  10 días que ya no salen. Final del fútbol 18/11 (ducha + coche 21:57–22:34, pulso 95–126 moviéndose): sin regla general, se deja.
- **VFC con los latidos del HISTORIAL de la pulsera (19/11, check/rawrr: parse.py lee los v18 del whoop_history_raw, Nights.kt con el hr_log cambiando
  los RR por los del historial)**: hr_log guarda los RR del pulso EN DIRECTO (con decimales, 2A37); los del historial (enteros) son otra medición de
  los mismos latidos (misma cantidad por noche, 28 260 vs 28 274, pero latido a latido no coinciden ni con desfase). 5 noches con historial completo
  (WHOOP / directo / historial): 20/10 78,0 / 81,9 / 83,3 · 21/10 91,7 / 89,2 / 91,5 · 10/11 102,8 / 102,5 / 105,1 · 18/11 103,0 / 105,0 / 106,6 ·
  19/11 85,2 / 83,4 / 84,1 → historial +2 ms de media y, quitando ese desplazamiento, MAE 2,1 = directo 2,1. NO mejora: lo que nos separa de WHOOP
  no es la fuente de los RR. Se deja el directo. iOS: Exportar ya incluye las copias `_anterior` (historial bruto, bio, registro).
- **Monitor de salud = percentiles 25–75 de las 30 noches CONTANDO HOY (19/11, Android + iOS `HomeData.vital`)**: la IA de WHOOP dio el rango de hoy
  (VFC 85–103, FCR 56–59) y la media de 30 noches 20/10→18/11 (92,4 / 57,8 = la nuestra con la API, 92,3 / 57,8). Con los valores de WHOOP:
  19/11 P25–P75 con hoy 85,4–102,7 / 56–59 ✓; 9/11 (2.ª comprobación, captura de entonces) 78,4–101,9 / 56–60,8 / resp 13,3–13,5 frente a WHOOP
  79–102 / 56–61 / 13,3–13,5 ✓. La de antes (media ± 0,85 sd) daba 82–103 hoy. "Dentro" se mira con los valores redondeados como se muestran
  (VFC 85 en 85–103 = dentro, como dice WHOOP). IA de WHOOP 19/11 sobre la VFC: promedio ponderado de VARIOS segmentos con más peso al profundo y al
  final; no publica la duración de los tramos, el filtro de artefactos, los pesos ni la referencia exacta de la recuperación (dice 30 días).
  Búsqueda de la VFC con 30 noches (check/vfc19: win.py, search.py; tramos 1/2/5 min, filtros 15–50 %, media/mediana/geométrica, con/sin pulso alto,
  P/L/R/toda la noche, fases nuestras o de WHOOP; 1440 variantes): la actual 2,0 ms dejando cada noche fuera, la mejor 1,9, ninguna mejor al probar
  noviembre con octubre → NO se cambia. Recuperación 23/10→19/11 (28 días): fórmula con la VFC/FCR de WHOOP MAE 2,36 (±5 93 %), app 3,33 (±5 81 %).
- **19→20/11 (33.ª referencia, funcional 18:21–19:06 la víspera)**: WHOOP (API) 22:11:10Z–07:42:13Z (23:11–08:42), 31/345/106/90, 14 despertares,
  94,6 %, VFC 104,76, FCR 56, resp 13,6, calificación 95 (regularidad 84), recuperación 88. Código real (check/n20): 23:26–08:49, 42/343/109/69,
  VFC 106,4, FCR 57 → recuperación 91 (con la VFC/FCR de WHOOP la fórmula da 89). Hipnograma leído (hyp2/zips/n20…, lab20.csv; totales a ±2 de la API):
  acuerdo 85,6 %, de nuestros 106 min de profundo 92 caen en el de WHOOP; REM 59 vs 92 (los 59 dentro del de WHOOP, se queda corto).
  - **Inicio (20/11, Android + iOS `ONSET_TURN_STEPS` 12 → 20, `ONSET_RUN` 10 → 8)**: quieto 23:11–23:19, dos vueltas en la cama (23:20 17 "pasos",
    23:25 16) → `motionBounds` paraba en el giro de 17 pasos y `trimBounds` exigía 10 min sin despertar (solo había 9). Con los dos cambios, de 35 noches
    (check/n20/on_*.csv) solo cambia la 20/11: 23:26 → 23:11 (W 23:11), 48/365/106/59, VFC 105,1; inicio MAE 2,14 → 1,71. Con solo uno de los dos no cambia
    nada. Tests de iOS (stager/nights.csv, motionBounds) siguen valiendo (check/regen2/B.kt). `night_recalc_v23` / iOS 23.
  - **Calentamiento al principio de un entreno (20/11, Android + iOS `Formulas.trimWarmup`, `WARMUP_MIN` 10)**: funcional 19/11 detectado 18:07–19:16
    (W 18:21–19:06): de 18:07 a 18:20 a 93–107 lpm moviéndose. Si los primeros ≥ 10 min están todos por debajo del inicio de la zona 1, empieza en el
    primer minuto ≥ zona 1 con 3 de los 4 siguientes ≥ zona 1. 27 entrenos de WHOOP (21/10→19/11, check/n20/pairs.pkl): solo cambian el funcional 19/11
    (−14 → −2) y el fútbol 11/11 sin pasos (−18 → +1); con 8 min o tolerando 1 minuto por encima empeoraban pádel 27/10 y fútbol 30/10. Inicio MAE 4,96 → 3,86.
    Código real (Day.kt): funcional 19/11 18:19–19:16, 12,65 (W 12,30; con la ventana de WHOOP 11,93), kcal 320 (W 287); día 13,27 (W 12,52). Sin clasificar
    daba 8,9 (falta la carga muscular) → importante que quede como funcional. El fin sigue +10 (pulso 95–104 tras acabar). `act_soft_clean` 4 / iOS 4.
  - Amigos: FC en reposo para zonas = la que cuadra con SUS zonas de WHOOP (pedir captura de "Ajustes de frecuencia cardiaca" con los 5 rangos y la FCmáx).
- **20→21/11 (34.ª referencia, fútbol 20:49–21:49 la víspera, WHOOP 11,5)**: WHOOP (API) 23:53:10Z–08:20:17Z (00:53–09:20), 39/264/113/91, 12 despertares,
  93 %, VFC 77,39, FCR 59, resp 13,36, calificación 84 (regularidad 68), recuperación 43. Código real (check/n21, hr_log_42 + motion_minutes_30):
  00:53–09:20 exacto, 29/306/95/78, VFC 78,7, FCR 60, resp 13,2 → recuperación 48 (con la VFC/FCR de WHOOP 47 → −4 de la fórmula). App (miércoles) 49 / 79 / 60,
  sueño 84 % (= WHOOP), 7:59 (W 7:48).
  - **Fin en tiempo real con el movimiento atrasado (21/11, Android + iOS `motionBounds`, `MOTION_LAG_MAX` / `motionLagMax` 60)**: a las ~09:35 la app marcaba
    despertar ≈ 09:35 y luego 09:21. Con el archivo completo cortado a cualquier hora 09:25–10:30 sale 09:20 (versión actual y la del miércoles); se reproduce
    SOLO si el movimiento va por detrás del pulso (pulso hasta 09:35, movimiento hasta 09:15–09:25 → fin 09:34: sin movimiento después la noche se alargaba
    hasta el final del pulso). Ahora si el movimiento acaba ≤ 60 min antes que el pulso, la noche se mira solo hasta el último minuto con movimiento
    (09:11/09:19/09:20). 37 noches con todos los datos: idénticas; cortes 10/11 y 7/11 iguales que antes; test de motionBounds de iOS sin cambios.
  - **Pablo (amigo, versión del miércoles)**: WHOOP 46 % (VFC 112 vs media 120–121, FCR 47 vs 46–47, resp 17,5, sueño 80 %, 7:08 dormido, horas 80 %,
    regularidad 64, eficiencia 97); PulseApp 63 %, VFC 112, FCR 46, sueño 89 %, 9:10. VFC/FCR CUADRAN; con la línea base de WHOOP (120) nuestra fórmula da 63 =
    la app → no es la línea base, es que WHOOP responde distinto a él (−7 % de VFC → 46; a ti → ~60). Remedio previsto: importar SU export de WHOOP →
    `RecoveryCalibration` (≥ 90 noches y mejora ≥ 0,3). Sueño +2 h: sin sus archivos no se puede saber (pedidos el lunes).
- **Pablo con su export de WHOOP (21/11; check/pablo, check/multi: m.py, p3.py, p4.py, Cal2.kt, P3.kt; NO subir sus datos al repo)**:
  - **WHOOP rehace la noche**: a las 11:18 mostraba 7:08 dormido / VFC 112 / recuperación 46; en el export (ya procesado) 01:31–11:26, 9:22, VFC 118,
    recuperación 57. PulseApp 01:28–11:25, 9:20 → PulseApp estaba bien. Ojo con las capturas tempranas de WHOOP.
  - **Suelo del giroscopio (Android + iOS `SleepStager.normalizeGyro`, `GYRO_FLOOR_REF/TOL/MIN_N` 1,4 / 0,3 / 60)**: quieta, su pulsera marca 0,7 °/s
    (la del usuario 1,4) → sus pequeños movimientos contaban como quietud. P10 del giro en los minutos quietos de la ventana; si se aleja > 0,3 de 1,4 se
    desplaza todo. Pablo 19→20: 01:32–10:02 → 02:49–10:02 (WHOOP 02:44–10:02), dormido 479 → 424 (433); 19 y 21 iguales (±5 min). Tus 37 noches idénticas.
    `night_recalc_v24` / iOS 24. Las siestas (`Formulas.detectNaps`, giro < 2,5) aún NO usan el suelo.
  - **REM = 0 en sus 3 noches** (WHOOP 155/117/131): el modelo de fases (solo tus noches) no ve REM en él (pulso 40–46, VFC que varía poco). Probado y no
    basta: suelo del giro, escalar ΔlnRMSSD/ΔFC, bajar la sd del pulso, cuantiles hacia tu distribución. Hace falta reentrenar con hipnogramas de Pablo.
  - **Respiración** 8,1 / 0 / 17,4 (WHOOP 17,3 / 17,4 / 17,5): las dos primeras noches el móvil solo recibió RR en ~45 % de los latidos.
  - **Recuperación: WHOOP NO usa los mismos números para todos** (192 noches de Pablo, 215 tuyas). Sd de ln VFC 30 d: tú 0,195, Pablo 0,113. Ajustes
    por persona: VFC 39 (tú) frente a 78 (Pablo); calificación del sueño 0 frente a +0,5/punto; escalón del 10/11 +7,4 frente a −5. Una fórmula común
    (o normalizada por la sd de cada uno, "z") ajustada con uno y probada con el otro falla 5,1–7,3 → la idea de "misma fórmula con su variación" NO se
    cumple. **Calibración v2 (Android + iOS `RecoveryCalibration`, `Formulas.recovery(…, sleepScore)`)**: con el export se ajustan base, VFC, FCR,
    percentil, calificación del sueño de WHOOP y su escalón propio desde el 10/11 (si ≥ 7 noches a cada lado); 7 números guardados (+ calificación media
    si falta la de hoy); con ellos NO se suma el escalón general. Pablo (código real): validación cruzada general 5,60 → 3,79; ajustando hasta el 15/9 y
    probando 68 noches después 6,22 → 3,71. Tú: sigue la general (3,96 vs 3,90). 19–21/11 con VFC/FCR de PulseApp: 61/65/57 (WHOOP 62/74/57).
    HomeData calcula la recuperación DESPUÉS de la calificación del sueño. Test de iOS reccal regenerado (CalRef.kt, days.csv con calificación).
    Pablo tiene que volver a importar su export tras instalar. El escalón general +7,4 (desde el 10/11) es TUYO, no global (a Pablo le perjudica +6).
- **Versión instalada (20/11, Android + iOS)**: al final de "Más" sale "Versión: <commit> · dd/MM HH:mm" (GitHub Actions: env `PULSE_BUILD_INFO` →
  `BuildConfig.BUILD_INFO`; iOS reescribe `Core/BuildInfo.swift`). Las compilaciones de antes de 6d5a84d no lo muestran. Recuperación 20/11 en la app 94
  (VFC 111) = compilación del miércoles 18/11 (84c810b): con el modelo de fases antiguo de 11 noches la noche 19→20 da VFC 109,9 (con el inicio viejo ~111);
  con el código actual 105,1 → ≈ 90 (WHOOP 104,8 / 88). Arnés: check/run_old.sh (pone check/oldm/sleep_model.json delante).
- **WHOOP Age 18/11 (capturas de las dos apps, semana 15–21/11)**: WHOOP <18,0 / 0,0x; PulseApp 18,9 / −0,2x. Por dato (6 meses, años) W vs P:
  regularidad 66 +0,5 / 65 +0,5 · horas 8:01 −0,2 / 8:01 −0,2 · Z1-3 4:38 −1,5 / 4:30 −1,4 · Z4-5 0:47 −0,2 / 0:46 −0,2 · fuerza 2:01 −1,6 / 2:06 −1,7 ·
  pasos 10 173 −0,4 / 7895 +0,0 · VO₂ 56 −2,6 / 51 −1,5 · FCR 57 −0,3 / 57 −0,3 → la diferencia es VO₂ (1,1 años) y pasos (0,4).
  **Pasos (iOS `Healthspan` + `BandSteps.coveredHoursPerDay`)**: la media solo con días con el contador de la pulsera ≥ 20 h (el export no trae pasos y los
  días del acelerómetro del móvil salen bajos: 15/10–14/11 7895 = app; 1–14/11 con pulsera 9455, WHOOP mismos días 9297) → −0,3 años. VO₂: pedida la
  tendencia de VO₂ de WHOOP (6M) antes de tocar la fórmula (15,3·FCmáx/FCR; con 56 a FCR 57 haría falta 16,4). IA de WHOOP: "<18" es solo lo que
  se muestra; el ritmo se calcula igual (30 días frente a 6 meses), 0,0x = estable. Notificación: ritmo −0,3x → 0,0x; fuerza 2:11 → 2:33,
  Z1-3 5:27 → 5:09, pasos 11 227 → 10 124 (30 días).
- **VO₂ máx (18/11, Android + iOS `Formulas.vo2Max` / `VO2_UTH_K` 16,45, antes 15,3)**: tendencia de WHOOP 6M jun 56 · jul 55 · ago 55 · sep 56 · oct 57 ·
  nov 57 (media 56, hoy 57). Con la FCR media de cada mes (export + API) y FCmáx 195: K 15,3 → 51–53 (error 4,1); K 16,45 → error 1,15. WHOOP no sigue
  1/FCR (oct–nov FCR más alta y VO₂ más alto: usa más cosas). El perfil se rehace si su VO₂ es de antes del 18/11 (`VO2_SINCE`); `night_recalc_v21` / iOS 21
  rehace el VO₂ guardado de cada día. WHOOP Age esperada: VO₂ −1,5 → −2,3, pasos +0,0 → −0,3 → 18,9 → ~17,8 ("<18,0" como WHOOP). Calibrado con UNA persona.
  IA de WHOOP sobre las zonas (18/11): actualizadas HOY con FCmáx 195, no da la FCR exacta; dice 113–140 / 141–154 / 155–168 / 169–181 / 182–195 (la pantalla
  dice 113–141 / 142–154: los segundos del funcional 17/11 cuadran con 142).
- **Zonas de WHOOP actualizadas (16–17/11)**: 113/142/155/169/182 (antes 112/141/155/168/182) con la pantalla aún en FCR 59. Con nuestra fórmula
  (ceil, 38,5/60/70/80/90 % de la reserva, FCmáx 195) solo salen con FCR 60,1–61,7 → poner 61. Segundo a segundo: funcional 17/11 con 61 1483/1506/105/25
  (API 1482/1507/105/25), con 59 1391/1570/133; fútbol 15/11 cuadra con 59 (zonas viejas). Esfuerzo con 61: casi igual (func 11,29 → 11,24, W 11,28).

- **17/11 (iOS, rama ios-whoop-ui)**: letra como WHOOP (WHOOP = Proxima Nova, no libre): Figtree (texto y etiquetas en mayúsculas,
  `Theme.text/label/medium`, etiquetas al 82 % y espaciado 0,11) + Sofia Sans Condensed ExtraBold (números, `Theme.number` ×1,04), comparadas
  sobre una captura de WHOOP (scratchpad fonts/cmp*.png). Vuelven paleta, anillos animados, degradado del logo (PULSE, pestaña, Coach) y barras
  que crecen de Pulse Beta (cherry-pick 1fef259). Diario como WHOOP (vídeo 2): `Core/JournalCatalog.swift` (~290 comportamientos, 10 categorías,
  personalizados en UserDefaults), `BehaviorPickerView`, `JournalView` nuevo, "Registro inteligente" escrito/hablado (`SmartLog`, `SpeechInput`;
  permisos de micrófono y voz en project.yml). Pendiente: Android.

- **Caminata puesta a mano (22/11, Android + iOS `ActivityRecorder.summarize` / `MetricsCalculator`)**: 21/11 19:00–20:00 a mano en las dos apps, FC media 87:
  WHOOP 0,2, PulseApp 6,9 (la carga propia de los paseos, pensada para los que WHOOP detecta solo, sumaba ~4,7). Ahora esa carga solo va en paseos
  automáticos; a mano solo el pulso → 2,06 (paseos automáticos sin cambios: 8/11 3,59, 7/11 5,21). El 0,2 de WHOOP no se explica con el pulso
  (8/11, 20 min a FC 90 → 2,97) → pregunta para la IA de WHOOP. `act_recalc` 7 / iOS 7.

- **Editar sueño (22/11, Android `SleepEdits.kt` + `SleepEditDialog.kt`, iOS `Core/SleepEdits.swift` + `UI/SleepEditSheet.swift`)**: noche 21→22/11 tumbado
  viendo una película desde las 21:50 (quieto, pulso 54–60): WHOOP la empezó a las ~22:00 y PulseApp a las 21:50; el usuario la cambió a mano en WHOOP a
  22:50. Ahora Sueño → "EDITAR SUEÑO" (inicio y fin; 12:00–23:59 = víspera) → sleep_edits.csv ("fecha,inicio ms,fin ms"; "fecha,0,0" = restablecer).
  `SleepStager.stageNight` con una edición que se solapa: exactamente ese tramo (`stage(…, forced = true)`: sin motionBounds ni trimBounds), las fases/VFC/
  FCR/respiración solo de él; el día se recalcula (`recalcDayOf`). Código real (check/n22/ed): 22:50–08:51, 45/329/121/107, VFC 105,7, FCR 55 (sin editar
  21:50–08:51, 47/425/83/107, VFC 100,3, FCR 56; WHOOP 28/336/107/129, VFC 110, FCR 54); 20 y 21/11 iguales; restablecer vuelve a lo de antes.

- **Deuda de sueño según el día (22/11, Android + iOS `SleepPlanner.debtFactor`)**: WHOOP pasa a la noche siguiente la mitad o 9/14 (0,643) de lo que faltó
  dormir. Export (110 noches, scratchpad en check/exp): 0,643 sobre todo cuando la noche SIGUIENTE acaba en jueves/viernes/sábado (31 de 49), 0,5 el resto
  (47 de 61). Regla aplicada: jue–sáb 9/14, resto 1/2. Error de la deuda export 2,00 → 1,79 min; API 9–22/11 (no usada para elegirla) 4,94 → 0,32 (solo
  falla el miércoles 11/11). La IA de WHOOP no sabe la regla (su "deuda resultante" y la "aplicada" difieren 7/9 o 9/7). Caminata 0,2: su curva = nuestro pulso
  (60 s/min sin huecos) → anomalía de WHOOP, no se toca.

- **Día de sueño a sueño como WHOOP (22/11, Android `DayCycle.kt` + iOS `Core/DayCycle.swift`; pedido por el usuario y Pablo)**: el día ya NO cambia a las
  00:00. API de WHOOP: cada ciclo empieza EXACTAMENTE al inicio del sueño (21/11 21:50:43Z = inicio editado) y se crea al despertar; el día lleva la fecha
  del despertar. Regla: la noche que acaba hoy "abre" el día si tiene ≥ 3 h dormido y acaba después de las 03:00 (export: dormido mínimo 3:29, despertar
  más temprano 06:29); si no, Inicio enseña AYER en directo (`MetricsCalculator.analyze(…, date)`: su noche y el esfuerzo desde que te dormiste hasta ahora).
  `DayCycle.today()` lo usan Inicio, Sueño, Esfuerzo, Recuperación y Estrés. Esfuerzo, FC media, calorías (ritmo × duración del ciclo), pasos
  (`BandSteps.perMinute` sumados por ciclo), fuerza, estrés y actividades del día = del inicio de su noche al inicio de la siguiente (HomeData
  `cycleStartOf/cycleEndOf`, DailyMetricsUpdater `detectNight` + ciclo). El día anterior se guarda cuando ya ha empezado el nuevo (o a las 15:00 sin noche),
  aunque hubiera fila guardada antes (marca `cycle_closed_day.txt` / iOS `pulseapp_cycle_closed_day`). `night_recalc_v25` / iOS 25. Zonas por día
  (`ZoneDayCache`) y `StressDays` siguen por día natural. Código real (check/cyc/T.kt, noche 21→22/11 cortada): 00:30 → día 21 (VFC 78,7, FCR 60, esfuerzo
  3,75; WHOOP ciclo 21/11 4,02), 02:00 dormido → día 21, 08:00 → día 22. El ciclo empieza en la noche RECORTADA (antes el inicio del detector).

- **22→23/11 (35.ª referencia, fútbol del domingo esfuerzo 19,2)**: WHOOP (API) 20:42:55Z–06:41:19Z (21:42–07:41), 32/364/119/84, 11 despertares, 95,5 %,
  VFC 97,97, FCR 56, resp 13,45, calificación 87 (regularidad 72), necesidad + 67 min por esfuerzo, recuperación 68. Código real (check/n23, hr_log_7 +
  motion_minutes): 21:42–07:53 (con datos hasta 07:54), 31/437/116/27, VFC 99,7, FCR 57 → recuperación 83 (app 83). Con la VFC/FCR EXACTAS de WHOOP la
  fórmula da 79 → −11, el mayor error de la fórmula visto (19–22/11: +1/+1/+4/+3). Sin explicar con una noche (¿esfuerzo 19,2 de la víspera? el 8/11, tras 19,0,
  cuadraba).
  Comprobado (check/r23, 217 noches export + API): el error de la fórmula NO depende del esfuerzo de la víspera (r −0,03; 22 noches tras ≥ 17:
  media −0,6, de −11 a +10) ni del cambio de VFC frente a la noche anterior (r −0,01); añadirlos empeora (CV 3,75 → 3,76–3,79, en línea 3,44 → 3,45–3,46).
  Igual pasó el 6/9 (−11,4). Ruido de WHOOP → no se toca. REM 27 vs 84 (capturas en check/n23/z para la ronda de fases).
  - **Fin de la noche que se alarga tumbado en la cama (23/11, Android + iOS `SleepEdits.capFor/saveCap`, sleep_caps.csv)**: pulsó "FIN DEL SUEÑO" a las 07:45 →
    07:44; a las 07:54, tumbado quieto, 07:53 (el rato quieto que llega al último dato cuenta como sueño). Reproducido cortando los datos: 07:45 → 07:44, 07:50 → 07:48,
    todo → 07:53. Ahora `SleepPending.markProcessed` guarda la hora en que se procesó y `SleepStager.computeNight` calcula esa noche solo con los datos de hasta
    entonces (pulso y movimiento) → 07:44 fijo (WHOOP 07:41). Las noches 21 y 22/11 iguales. Sin pulsar (procesado solo a las 2 h) no se fija.

- **Estrés vs WHOOP con 3 capturas mensuales (23/11, check/st23: dig.py lee las barras, SD.kt = código real con las ventanas de sueño/entreno de la API
  y línea base EWMA14 de WHOOP, Dump.kt + fit.py = misma cuenta en Python, idéntica)**. 27 días con pulso completo 25/10→22/11, error en puntos de %
  bajo/medio/alto: días de ajuste (≤ 4/11) total 5,7/4,2/3,1 · sin actividad 8,0/6,6/3,7 · sueño 7,1/5,5/1,6; días NUEVOS (5–22/11) total 7,9/7,3/2,9 ·
  sin actividad 12,3/11,6/3,8 (sesgo bajo −6, medio +8: los días tranquilos 16, 17, 19, 20/11 WHOOP 65–89 % bajo, PulseApp 36–62 %) · sueño 3,6/3,3/0,6.
  Minutos de alto medios: PulseApp 126 / 57 / 2 frente a WHOOP 120 / 69 / 4 (total / sin actividad / sueño). Reajustar solo K_HR y K_HRV (≈ 3,0 / 0,68)
  mejora los % en todas las pruebas (una mitad → la otra 6,18 → 5,74 y 5,08 → 5,06; cada semana fuera 5,70 → 5,30) PERO empeora el sueño (3,35 → 4,92) y
  los minutos de alto (sin actividad 57 → 49, sueño 2 → 14) → las dos comprobaciones no coinciden: NO se cambia. Las dos mitades piden más peso a la VFC.
  **APLICADO (23/11, Android + iOS `PersonalBaseline.stressHrv/stressRhr`, `BaselineProvider.STRESS_NIGHTS` 14)**: la IA de WHOOP dice que el estrés compara
  con una referencia de los ÚLTIMOS 14 DÍAS (la recuperación ~30) → referencia del estrés = media SIMPLE de las 14 últimas noches (antes la EWMA de la
  recuperación); mismos coeficientes, sin reajustar. Error 5,61 → 5,17 (1.ª mitad 5,08 → 4,63, 2.ª 6,18 → 5,75; las 4 semanas mejoran; total 5,42 → 5,00,
  sin actividad 8,05 → 7,35, sueño 3,35 → 3,14); minutos de alto iguales (127/58/2). Código real con BaselineProvider.computeFrom (SD2.kt) = Python.
  Excluye sueño + entrenos (detectados o a mano; andar sin registrar SÍ cuenta). stress_days.csv v3 (se recalcula la caché).

- **Datos para calibrar (23/11, Android `DataShare.kt` + `FriendsDataDialog.kt`, iOS `Core/DataShare.swift` + `Core/DataShareCodec.swift` +
  `UI/FriendsDataView.swift`, servidor `supabase/datos.sql`)**: cada móvil sube SOLO LO NUEVO de hr_log, motion_minutes, band_steps, sleep_edits y
  sleep_caps (como mucho cada 3 h: Inicio + servicio Android cada 15 min) a `pulse-data/<id anónimo>/<archivo>/<gen>-<byte>-<largo>.dfl` (trozos ≤ 8 MB
  que acaban en salto de línea, deflate sin cabecera = mismo formato en las dos) + `info.json` (nombre de Comunidad, plataforma, versión). Activado
  por defecto (decisión del usuario; se puede apagar). Solo el ADMINISTRADOR (el primero que pulsa "Hacerme administrador", `claim_data_admin`) ve las
  carpetas de los demás: Más → "Datos de amigos"/"Datos para calibrar" → elegir persona → descarga solo los trozos que faltan y comparte los archivos
  enteros (`<nombre>_hr_log.csv`…). Comprobado: Kotlin 30 MB del hr_log real en 6 trozos (5 MB comprimido) → reconstruido igual; Python zlib −15 lo lee;
  CI de iOS "Comprobar los datos para calibrar" (Swift lee los trozos de Kotlin, ios/Tests/datashare). Hay que ejecutar supabase/datos.sql UNA vez.
  El contenedor de Claude NO llega a Supabase (bloqueado): el usuario descarga y comparte.
  Ampliado (23/11 noche, a petición del usuario): también band_battery, whoop_bio_log, whoop_service_log y strength_logs; en iOS, si eres el
  administrador, Mi WHOOP enseña bajo "Exportar" una tarjeta "Datos de <amigo>" por persona con sus archivos (se actualizan solos al abrir, botón ↻).

- **Nico (24/11, export de WHOOP 34 noches 22/10→23/11 + hr_log/motion 18→23/11; check/nico, NO subir sus datos)**: WHOOP 23/11 63 % (VFC 54, FCR 58,
  resp 12,8, 11:50 dormido); PulseApp "90 y algo" = con su export importado y VFC 63,6 (fórmula 91). Con la VFC/FCR de WHOOP la fórmula da 69.
  - **Causa: latidos perdidos.** Su hr_log solo tiene RR del HISTORIAL (enteros, ≤ 1 por segundo) y solo en ~57 % de los latidos (patrón "xx.xx.");
    al juntar los RR de un tramo se restaban intervalos NO seguidos → RMSSD alto. Comprobado quitando a TUS datos 1 de cada 3 lecturas: VFC +15 %,
    el 43 % de los latidos al azar +7,5 %; respiración 8,6–9,6 (con todos 13,2). Pablo tenía lo mismo (resp 8,1 / nada).
  - **Arreglo (Android `NightMetrics.rmssdAdjacent/coverage` + `RespiratoryRateCalculator.estimate(lecturas con hora)/estimateSparse`, iOS igual)**:
    por tramo de 2 min, si los RR cubren ≥ 90 % del tiempo (pulso en directo) todo como antes; si no, solo diferencias entre lecturas seguidas
    (tiempo entre ellas ≤ sus RR + 0,5 s). Respiración: si la noche tiene < 90 % → cada RR en su hora y periodograma de Lomb-Scargle por tramos de
    2 min (≥ 30 latidos, huecos ≤ 8 s). Probado también "intervalos de hora de cada latido" (peor en tus datos con huecos) y tolerancias 300–900.
    Resultados (código real): tus 38 noches 16/10→23/11 VFC ±0,37 (media −0,05), respiración idéntica; tus datos con huecos VFC ±2 % / −4 %,
    respiración ±0,6; Nico 23/11 VFC 63,6 → 51,5 (W 54), resp nada → 11,7 (12,8), recuperación 91 → 64 (W 63); con las ventanas de WHOOP 20/11 42,9
    (W 45) y 23/11 48,6 (54); Pablo VFC 3,2 → 2,3 de error, resp 8,1/nada/17,4 → 17,4/18,0/17,4 (W 17,3/17,4/17,5). CI de iOS: tests/vfc con 2 noches
    más "-huecos" (VFC y respiración Swift = Kotlin). `night_recalc_v26` / iOS 26.
  - **Dormir de día tras trasnochar (Android + iOS `SleepDetector`, `LATE_SLEEP_MIN_MINUTES` 240 / `LATE_SLEEP_START_BEFORE_HOUR` 8)**: Nico 20/11
    06:46–14:38 en WHOOP y PulseApp no daba noche (regla de ≥ 30 min de madrugada). Ahora sin madrugada vale una ventana de ≥ 4 h que empieza antes
    de las 8 → 06:55–14:43, dormido 429 (W 426), VFC 43,0 (45), FCR 61 (60), recuperación 42 (44). Con "antes de las 12" colaba la mañana sin noche
    grabada del 31/10 (09:27–14:59) → por eso las 8. Tus 39 noches iguales.
  - **Su recuperación con los valores de WHOOP falla 7,3 de media** (22/11 4:56 dormido VFC 63 → WHOOP 65, fórmula 92; 14/11 y 8/11 noches cortas
    25/31 vs 45/51): a él le pesa mucho dormir poco (como a Pablo la calificación). La calibración personal necesita ≥ 90 noches (tiene 24 útiles).
    Probado bajar el mínimo (ajustar con 20–45 noches y probar las 30 siguientes): a Pablo le ayuda (6,3 → 4,4) pero a ti te empeora (3,5 → 5,9) aunque
    se pida que mejore 1–2 puntos en validación cruzada → NO se baja. Que Nico vuelva a importar su export cuando tenga ~3 meses.
  - **Fases de otras personas (24/11, Android `StagePrior.kt` + `SleepModel.classify(…, raw, shift)`, iOS `Core/StagePrior.swift` igual)**: el modelo
    (entrenado solo con tus noches) da a Pablo REM 0 (WHOOP 117–155) y a Nico REM 11–74 (85–139), todo a ligero. Probado antes: arreglar los RR con huecos
    en el rasgo de ln RMSSD del modelo → casi nada (descartado). Ahora: reparto habitual de WHOOP (ligero/profundo/REM de las noches importadas, 60 últimas)
    menos lo que da el modelo SIN corregir en sus noches de PulseApp (stage_raw.csv, 30 últimas), × n/(n+1), menos 0,02 de margen → se suma a la fracción
    del modelo de cada noche y se buscan los sesgos de ligero/profundo/REM (Viterbi, 25 iteraciones) que llevan a ese reparto. Siestas sin corrección.
    Comprobado usando solo las OTRAS noches (check/nico/sp/SP.kt): Pablo L/P/R 133/16/134 → 59/14/57 min de error, Nico 93/27/69 → 60/19/44; con todas
    (como en la app) Nico 23/11 45/494/94/114 (W 47/482/89/139), VFC 53,1 (54), recuperación 68 (63; con su VFC/FCR la fórmula da 69). Pablo VFC 2,3 → 2,8.
    Tú: diferencia ≤ 0,02 (−0,016/+0,006/+0,010) → sin corrección (sin margen subía +1 min). Recálculo v27 en dos pasadas (la 1.ª guarda stage_raw;
    si cambia la corrección se repite; iOS resumible "27"/"27b"); importar un export borra la marca del recálculo. CI de iOS: tests/stager con corrección fija.
  - **Dormir de día (pregunta del usuario: fiesta y dormir 12–18)**: en los 3 exports (≈ 450 sueños) NINGÚN sueño principal empieza entre las 08 y las
    20 h; todos los de día son siestas (Nico hasta 3,9–4,1 h, 13:07–17:15 y 12:25–16:21). Nico 24/10 no durmió de noche (ciclo sin sueño) y su sueño
    12:29–14:44 fue SIESTA; la noche siguiente 05:26–14:29 fue principal. Los principales "raros" empiezan 05:20–07:12 (tras trasnochar). PulseApp hace lo
    mismo: 12–18 → siesta (con fases, resta de la necesidad). Pendiente de la IA de WHOOP: ¿un sueño de 6 h de 12 a 18 sin dormir de noche es siesta?
  - Siestas de Nico: giro quieto 0,4–0,6 °/s (tú 1,4); 23/11 PulseApp 15:36–17:19 (W 16:03–17:20): tumbado quieto 15:26–15:57 con pulso de dormido;
    el suelo del giro no lo cambia.
- **23→24/11 (36.ª referencia, despierto en la cama 23:00–23:33, editado a 23:33 en las dos apps)**: WHOOP (API, editada) 23:33–07:43, dormido 7:38,
  31/248/102/108, 8 despertares, 93,8 %, VFC 105,79, FCR 55, resp 13,31, calificación 87 (regularidad 76), recuperación 81 (80 antes de editar).
  Código real (check/n24, hr_log__43_ + motion_minutes_31): sin editar 23:01–07:54, 43/297/79/115, VFC 105,3, FCR 56 → app 89; editada 23:33–07:43
  (sleep_edits forzado) 36/251/99/105 (fases ≈ WHOOP), VFC 108,0, FCR 55 → app 92 (= lo que vio el usuario). Con la VFC/FCR EXACTAS de WHOOP y su
  línea base la fórmula da 89 (W 81): 1–22/11 error −4…+4 (escalón +7,4 incluido), 23/11 +11 y 24/11 +8 → dos noches seguidas muy por encima.
  Si sigue 2–3 noches más = otro cambio de WHOOP (como el 10/11) → recalibrar; preguntar si la app de WHOOP se actualizó el 22–23/11. Sin cambio de código.
  App de WHOOP (captura App Store 24/11): 5.80.1 hace 6 días (≈ 18/11) y 5.80.2 hace 5 días (≈ 19/11); 5.78 ≈ 10/11. El salto de 23–24/11 no coincide con
  ninguna (salvo que su nube cambie más tarde).
- **Dormir poco en la recuperación (24/11, Android + iOS `Formulas.SHORT_SLEEP_MIN/K` 360 min / 6,0, parámetro `asleepMinutes`)**: error de la fórmula
  general con los valores de WHOOP (check/nico/k/Res.kt + scratchpad) por horas dormidas: < 5 h Nico −22 (3 noches), Pablo −10 (11), tú −5 (3); 5–8 h ≈ 0.
  Regla común: −6 puntos por hora por debajo de 6 h (solo con los coeficientes generales; la calibración personal ya lleva la calificación del sueño).
  Dejando a cada persona fuera del ajuste: Nico 7,28 → 6,32, Pablo 5,67 → 5,37, tú 3,95 → 4,01; ajustando con tú+Pablo hasta el 1/9 y probando después:
  Nico 7,28 → 6,32, Pablo 5,89 → 5,67, tú 4,28 → 4,38 (una noche de 3,5 h ya en 9). Código real: Nico 6,24, Pablo 5,41, tú 3,99. Con la calificación del
  sueño en vez de las horas sale peor (Nico 6,9). Va en Inicio y días pasados (HomeData); el despertador inteligente no la usa. Sin recálculo (se calcula al mostrar).
  Nico 22/11 (4:56) sigue lejos: 92 → 86 (WHOOP 65): a él le afecta mucho más; eso solo lo arreglará su calibración personal (≥ 90 noches).

- **24→25/11 (37.ª referencia)**: WHOOP (API) 21:38:34Z–06:28:28Z (22:38–07:28), dormido 8:13, 36/314/95/84, 14 despertares, 93,2 %, VFC 68,77,
  FCR 60, resp 12,90, calificación 92 (regularidad 81), recuperación 29. Código real (check/n25, hr_log__44_ + motion_minutes_32): 22:39–07:29, dormido 8:14,
  37/325/97/72, VFC 71,7, FCR 61, resp 12,0 (los tres métodos dan 12,0; cobertura de RR 0,90) → el sueño cuadra.
  **El escalón de WHOOP se acabó el 23/11 (Android + iOS `Formulas.REC_WHOOP_STEP_UNTIL` / `recWhoopStepUntil` "2026-11-22", `inStepWindow`)**: con la VFC/FCR
  de WHOOP la fórmula con el escalón daba +11, +8, +9 (23, 24, 25/11) y sin él +4, +1, +2; del 10 al 22/11 con él −1…+4 y sin él −3…−8; 1–9/11 sin él −4…+4.
  Ahora +7,4 solo del 10 al 22/11 (también el escalón personal de la calibración v2). 25/11: con valores de WHOOP 30 (W 29), app 32 (antes 39). Test reccal + 25/11.

- **Búsqueda completa de la fórmula de recuperación (25/11, check/f25: data.py/all.py/feat.py/search.py; tú 233 noches export+API, Pablo 206, Nico 32;
  con la VFC/FCR de WHOOP)**: línea base EWMA 5–30 × ventana 14–90 (36 combinaciones): la actual (14/30) está entre las mejores (diferencias ≤ 0,05).
  Añadir calificación, horas, respiración, temperatura, SpO2, esfuerzo de ayer, VFC de ayer, FCR z, separar hoy/base: tú nada mejora (4,06–4,4);
  Pablo mejora con la calificación (ya en su calibración); Nico/Pablo con dormir poco (ya aplicado). Techo con árboles y todo: tú 3,69, Pablo 3,83.
  **Los errores de WHOOP vienen por rachas**: autocorrelación del error tuyo 0,53 (1 día), 0,35 (3), 0,22 (5–7); rachas −5 en mayo-junio y −6,5 del 10 al 22/11
  (13 días exactos, empieza y acaba de golpe = huella de una ventana de ~14 noches con algo interno de WHOOP que no sale en la API). Ningún dato lo explica.
  Candidato SIN aplicar: media de la temperatura de la piel de los 7 días anteriores (tú 4,06 → 3,71 en validación y 4,11 → 3,62 hacia delante; Pablo no
  mejora; no explica la racha de noviembre; puede ser estacional) → revisar con los exports de más amigos.
  **Tarea programada "Vigilar recuperación WHOOP"** (trig_01UPGJmKwMTCZoDKDpmukMxd, 09:33 Madrid): calcula la fórmula con los datos de la API y avisa si 2 noches
  seguidas fallan > 6 del mismo signo (o la última > 10).

- **25→26/11 (38.ª referencia)**: WHOOP (API) 22:28:14Z–07:02:37Z (23:28–08:02), dormido 8:16, 18/320/105/72, 11 despertares, 96,8 %, VFC 65,74,
  FCR 65, resp 13,58, calificación 85 (100/85/97, estrés del sueño alto 10 %), recuperación 34. Quieto desde las 23:28 con el pulso alto (69–81) y una
  vuelta en la cama 01:01–01:05 (21 + 14 "pasos") → PulseApp empezaba a la 01:06. **`ONSET_TURN_STEPS` 20 → 30 (Android + iOS)**: 23:28 (W 23:28),
  20/332/103/59, dormido 8:14, VFC 67,7, FCR 63; de 43 noches solo cambia esta (inicio MAE sin las editadas 4,19 → 1,56; 30/40/60 iguales); Pablo y Nico
  iguales (check/n26b). `night_recalc_v28` / iOS 28. Recuperación: con la VFC/FCR de WHOOP la fórmula da 28 (W 34), la app 31.
  Estrés alto del sueño: PulseApp 1,2 % (con el inicio bien 1,4 %: 23:28–01:05 sale "medio") frente a WHOOP 10 %; en 30 noches de la tendencia de WHOOP
  el alto del sueño es 0–4 % salvo una de 9 % → muy pocos casos para reajustar; se guarda como referencia.
  **Revisado el mismo día (a petición del usuario) → APLICADO (Android + iOS `StressCalculator.seriesBetween(…, sleep)`, `SLEEP_HIGH_HR` / `sleepHighHr` 19)**:
  la de 9 % es el 4/11, y las tres noches con estrés alto en WHOOP (20/10 25 min, 4/11 9 %, 26/11 10 %) son las que tienen más minutos dormido con el pulso alto
  (36/69/68 min ≥ 74 lpm; el resto 0–23). Regla: dormido, un minuto con el pulso ≥ FCR de referencia del estrés + 19 = estrés alto. 31 noches (Python con FCR 57,5:
  X 17/18/19/20/21 → MAE 0,91/0,66/0,42/0,55/0,73; código real con la línea base de cada día, check/n26b/st2/SL.kt): % alto del sueño MAE 0,88 → 0,61;
  26/11 1,4 → 9,9 (W 10), 4/11 6,2 → 11,5 (9,3), 20/10 0,4 → 2,4 (5,0), 12/11 1,0 → 3,1 (4,1). Solo cambia el sueño (día y sin actividad igual).
  stress_days.csv v4.

- **27→28/11 (39.ª referencia, tumbado despierto en la cama al acostarse y al levantarse)**: WHOOP (API) 23:01:41Z–08:03:19Z (00:01–09:03), dormido 8:28,
  33/282/119/108, 13 despertares, 95 %, VFC 96,01, FCR 57, resp 13,42, calificación 90, recuperación 74. Antes PulseApp 23:09–09:39 (53/371/77/130, VFC 97,6, FCR 59):
  23:09–23:34 quieto con giros (23 % de minutos ≥ 3 °/s), despertar de 3 min 23:26–28 y despierto 23:35–00:01; al final despierto 09:03–09:07, dormita, 09:14–16 despierto
  y tumbado hasta 09:39. **Arreglo (29/11, Android + iOS `trimBounds`)**: inicio → vale cualquier despertar ≥ 5 min que empiece en los primeros 40 min (antes solo el
  primero); fin → los despertares cortos no paran la búsqueda hacia atrás (cuenta el dormido total tras el despertar ≥ 5 min, < 30). 44 noches (check/n28, base/new.csv):
  solo cambian 28/11 → 00:02–09:03 (15/286/114/126, VFC 94,7, FCR 58) y 17/11 fin 07:53 → 08:11 (WHOOP 08:11); inicio MAE 3,03 → 1,49, fin 4,35 → 2,76 (34 noches con
  WHOOP sin editar). Pablo y Nico iguales. Recuperación 28/11: con VFC/FCR de WHOOP 73 (W 74), app 70. 27/11 (38.ª): 23:30–08:09 (W 23:29–08:09), 16/318/119/67,
  VFC 88,6 (89,5), FCR 58, recuperación app 61 / fórmula con WHOOP 63 / WHOOP 59. `night_recalc_v29` / iOS 29.
- **28→29/11 (40.ª referencia, película en el sofá 21:43–23:30 muy quieto, editada en las dos apps a 23:34–09:25)**: las DOS apps empezaron la noche ~21:43
  (código real con todos los datos 21:25–10:03: giro 1,4, 60 s quieto, pulso 57–68 = igual que dormido → no se distingue; WHOOP tampoco). WHOOP (API, editada)
  22:34:56Z–08:25:42Z, 28/370/112/81, VFC 108,19, FCR 58, resp 13,58, recuperación 87. PulseApp con la edición (check/n29/e): 49/319/102/122, VFC 109,6, FCR 58
  → recuperación 86; sin editar VFC 97,2, FCR 59 → 73. Con la VFC/FCR de WHOOP la fórmula da 85. Fin sin editar 10:02 (W 09:25): tumbado quieto tras cambiar de
  postura a las 09:26, pulso +4–6 (como 26/10 y 15/11); la orientación de la muñeca NO sirve de pista (dormido también cambia: 07:10–07:50 gy 0,95). Sin cambio de código.
- **29→30/11 (41.ª referencia, editada en las dos apps a 23:30–08:06)**: WHOOP (API, inicio editado, fin automático) 22:30:57Z–07:06:34Z, 7/332/113/64, 4 despertares,
  98,7 %, VFC 98,01, FCR 58, resp 13,53, calificación 90 (regularidad 78), recuperación 75. PulseApp sin editar 23:25–08:12 (app 23:25–08:13, 8:37, recuperación 71),
  11/366/107/44, VFC 95,8; editada (check/n30b/e) 23:30–08:06, 11/354/108/44, VFC 95,7, FCR 58, resp 13,2 → recuperación 70. Con la VFC/FCR de WHOOP la fórmula
  da 73 → −2 fórmula y −3 nuestra VFC. REM −20. Sin cambio de código.
- **30/11→1/12 (42.ª referencia, sin editar)**: WHOOP (API) 23:11:37Z–07:17:09Z (00:11–08:17), 19/264/113/90, 11 despertares, 98,3 %, VFC 86,18, FCR 59,
  resp 13,54, calificación 91 (regularidad 80), recuperación 59. PulseApp: dormido 00:12–00:18, una vuelta en la cama a las 00:20 (28 "pasos", despertar 00:19–00:21)
  y `trimBounds` pedía 8 min seguidos al principio → empezaba 00:22. **`ONSET_RUN` 8 → 7 (Android + iOS)**: de 46 noches (check/n01d, b8/b7.csv) solo cambia esta
  → 00:12–08:16, 35/298/91/61, VFC 85,9, FCR 59 → recuperación 55 (con 6 y 5 sale lo mismo; Pablo y Nico iguales). Con la VFC/FCR de WHOOP la fórmula da 55 → −4 es
  la fórmula. `night_recalc_v30` / iOS 30.
- **1→2/12 (43.ª referencia, sin editar)**: WHOOP (API) 22:24:50Z–06:35:35Z (23:24–07:35), dormido 7:36, 34/294/103/60, 17 despertares, 94,6 %, VFC 78,53,
  FCR 58, resp 13,44, calificación 87 (regularidad 79), recuperación 51. Código real (check/n02d): 23:25–07:34, 29/259/98/104, VFC 82,1, FCR 59 → recuperación 49.
  Con la VFC/FCR de WHOOP la fórmula da 45 (−6); nuestra VFC +3,6 lo compensa. REM +44 / ligero −35. Sin cambio de código.

- **Hugo (5/12, export de WHOOP 221 noches 17/04→2/12; check/hugo, NO subir sus datos)**: FCmáx 201 (entrenos), VFC mediana 86 (sd ln 0,37, la más
  variable: tú 0,20, Pablo 0,11), FCR 48, duerme < 6 h en 71 noches, 67 siestas. Recuperación (hugo/H.kt, código real): general 7,33 (sesgo +4,9) →
  calibración personal (se activa sola: CV 8,1 → 6,0; ajustar hasta 15/9 y probar 74 noches 7,2 → 6,7). Regla de dormir poco comprobada con alguien que no
  se usó para ajustarla: < 5 h 15,0 → 8,8, 5–6 h 9,8 → 8,3, ≥ 6 h igual. Escalón 10–22/11 NO le va (como a Pablo). Desde mediados de noviembre VFC 85 → 45,
  FCR 48 → 58, resp 15,5 → 17,8 (WHOOP 19–30).
  **Deuda de sueño con tope (Android `SleepPlanner.DEBT_MAX` + iOS `debtMax` 127)**: WHOOP nunca pasa de 127 min (tú 1 vez, Pablo 29, Hugo 79). La regla
  de jue–sáb 9/14 NO generaliza (con tope: tú 3,0 vs siempre 0,5 3,3 / siempre 9/14 6,5; Pablo 7,5 / 10,0 / 6,2; Hugo 6,9 / 11,6 / 3,3): cada persona tiene
  su mayoría, no se sabe qué decide 0,5 o 9/14 (probado: día, falta, dormido, esfuerzo, deuda previa lineal). Se deja la regla de la semana (es la tuya).
  IA de WHOOP (5–6/12): deuda que queda tras la noche × 7/9 (a veces) o × 1 = deuda incorporada a la siguiente (9/14 × 7/9 = ½). Ejemplos: 24→25/11
  18:22 → 14:17 (7/9), 2→3/12 30:45 → 23:55 (7/9), 1→2/12 3:45 → 3:45 y 3→4/12 2:37 → 2:37 (×1). Las dos con deuda previa 0, sin siestas, con actividad:
  no da la condición ni confirma el tope. TEMA CERRADO hasta tener una pista nueva.

- **7→8/12 (44.ª referencia, película tumbado desde las 21:30, editada en las dos apps a 23:15)**: WHOOP (API, editada) 22:15:28Z–07:41:51Z, dormido 9:01,
  25/350/96/95, 95,6 %, VFC 90,73, FCR 55, resp 13,27, calificación 85 (regularidad 67), recuperación 68. PulseApp editada (check/n08d/e) 23:15–08:41, dormido 9:01,
  26/380/103/58, VFC 88,6, FCR 56, resp 12,9 → app 59 (captura), calificación 86. Con la VFC/FCR de WHOOP la fórmula da 62 (−6). **Racha desde el 1/12**: con los
  valores de WHOOP la fórmula sale −4, −6, −4, −3, −5, −3, −3, −6, −9 (1→9/12) → misma huella que el escalón del 10–22/11; si sigue, escalón nuevo desde el 1/12.
- **8→9/12 (45.ª referencia, dos partidos de fútbol la víspera, editada a 22:44–07:51)**: WHOOP (API) 21:44:40Z–06:50:13Z, 23/397/82/44, 96,3 %, VFC 79,80, FCR 60,
  resp 13,71, calificación 85, recuperación 52. **iOS cerró PulseApp a las 05:28 sin aviso** (el registro se corta en seco tras "🚶 Minuto" de las 05:28:04; no hubo
  "♻️ iOS ha reabierto") hasta que el usuario la abrió a las 07:51 → 2 h 23 min sin pulso ni movimiento (WHOOP ya había descargado el historial). Igual el 3/12 a las 03:12.
  Pedido: Ajustes → Privacidad → Análisis → Datos de análisis, buscar "PulseApp" o "JetsamEvent" de esas horas. Código real hasta 05:28: VFC 80,0, FCR 61, resp 13,8 (= WHOOP).
  **Respiración con la noche editada sobre un corte (9/12, Android `NightMetrics.coverage` + iOS `Calculators.coverage`, `COVERAGE_GAP_MS` 60 s)**: la cobertura de
  latidos contaba el corte de 2 h 23 min como latidos perdidos → < 0,9 → método de latidos sueltos → respiración 15,0 (W 13,7) → penalización −23 → recuperación 17 %
  (captura; sin ella 43; WHOOP 52, con su VFC/FCR la fórmula da 43). Ahora los huecos > 60 s sin lecturas no cuentan: 13,8. Tus 47 noches 16/10→9/12 idénticas;
  Pablo 19–21/11 y Nico 20 y 23/11 idénticos (siguen con el método de latidos sueltos). `night_recalc_v31` / iOS 31.
  **Partidos 8/12**: WHOOP 2 fútbol (17:22–19:27 17,98, 1413 kcal; 19:56–20:57 11,48, 383 kcal); PulseApp UNO 17:21–20:29 (descanso 19:28–19:57 a 104–134 lpm),
  18,78, 1850 kcal. Día: esfuerzo 18,89 (W 19,16), kcal 3296 (W 3319), pasos 17 281 (W 17 240). Probado partir una actividad con ≥ 15/20/25 min sin minutos intensos
  (check/split/S.kt): parte bien la del 8/12 pero también el funcional 21/10, el pickleball 13/11 y el pádel 26/11, que en WHOOP son UNA → NO se aplica.
  **Por qué iOS cerró la app (9/12, informe PulseApp.cpu_resource_fatal 05:29)**: "cpu usage, Process killed: 48 s de CPU en 49 s (límite 80 % en 60 s)",
  en segundo plano, memoria 116 → 320 MB. Causa: `HrLog.refreshCacheLocked` rehacía la caché de 3 días cada 12 h leyendo el hr_log ENTERO desde el byte 0
  (126 MB, ~50 días). **Arreglo (iOS `HrLog`)**: al deslizar la ventana solo se filtra la memoria; al construirla (arranque) y en las lecturas largas
  (`readings(from:to:)` fuera de la caché, `readings(in:)` de HomeData) se salta con búsqueda binaria (`HrLog.offsetBefore`) a 2 días antes
  (`seekMarginMs`). Comprobado en Python con tu hr_log real: arranca en el MB 113,7 de 125,9 (lee ~10 veces menos), 0 líneas anteriores con hora
  dentro de la ventana, retraso máximo de una línea del historial 3,1 h. Android no tiene este límite (servicio en primer plano).

- **9→10/12 (46.ª referencia) y 2.º escalón de WHOOP (10/12, Android + iOS `Formulas.REC_WHOOP_STEP2` 4,6 desde "2026-12-01", `recoveryStep`)**:
  WHOOP (API) 23:06–07:31, 40/267/110/88, 95,6 %, VFC 86,21, FCR 59, resp 13,62, recuperación 57. Código real (check/n10d):
  23:11–07:29, 34/277/122/66, dormido 465 (= WHOOP), VFC 80,9, FCR 59, resp 13,5 → app 48. Con la VFC/FCR de WHOOP la fórmula daba 54 (−3).
  Desde el 1/12, con los valores EXACTOS de WHOOP, la fórmula sale −4, −6, −4, −3, −5, −3, −3, −6, −9, −3 (10 noches seguidas, media −4,6) = misma huella
  que el escalón del 10–22/11 → +4,6 desde el 1/12 (abierto; cuando WHOOP lo quite, poner fecha de fin como `REC_WHOOP_STEP_UNTIL`). 1→10/12 con valores
  de WHOOP: 60/50/72/99/37/81/96/66/48/58 vs W 59/51/71/99/37/80/95/68/52/57 (MAE 4,6 → 1,2; dentro de muestra: la constante es la media). Solo la fórmula
  general (la calibración personal no lo usa). Hoy la app pasa de 48 a ~51-53 (W 57): el resto es nuestra VFC (80,9 vs 86,2, −5,3; FCR igual).

- **10→11/12 (47.ª referencia, 1.ª noche NUEVA para el escalón del 1/12)**: WHOOP (API) 22:39:41–07:32:36, 41/333/91/68, 9 despertares, 94,5 %, VFC 84,19,
  FCR 58, resp 13,13, calificación 93 (regularidad 84), recuperación 55. Código real (check/n11d): 22:39–07:31, 41/341/69/82, dormido 492 (= WHOOP), VFC 85,5,
  FCR 59, resp 12,9 → app 59. Con la VFC/FCR de WHOOP la fórmula da 57 con el escalón (+2) y 52 sin él (−3) → el escalón aguanta; 1→11/12 sesgo ≈ 0. Profundo −22.

- **OBJETIVO (11/12, pedido por el usuario)**: bajar el error de la recuperación de la APP (con nuestra VFC) de ~3–3,5 a < 3. La fórmula con la VFC/FCR de
  WHOOP ya va a ~1–2,4 → lo que falta es la VFC (±1,8 ms, noches malas ±5). Cada noche: VFC app vs WHOOP + fórmula con valores de WHOOP; ir guardando
  qué noches fallan y con qué rasgos; ronda de VFC/fases cuando haya ~10 noches nuevas desde el 1/12 (pedir capturas del hipnograma de las noches malas).

- **11→14/12 (48.ª–50.ª referencias; contenedor nuevo: arnés rehecho en check/kb/N.kt (kotlinc 2.0.21 de GitHub en /opt/kotlinc, compila los archivos
  del núcleo sin Android; java -Duser.timezone=Europe/Madrid) y check/n14d/rec.py (fórmula de recuperación en Python = Kotlin: 1→11/12 idénticos))**.
  Escalón +4,6 desde el 1/12, noches NUEVAS con la VFC/FCR de WHOOP: 12/12 44 (W 47; sin escalón 39), 13/12 63 (62; 58), 14/12 36 (34; 32) → aguanta.
  13→14/12 editada en las dos apps (WHOOP 00:12:56–09:15:42): PulseApp editada 00:12–09:16, 30/306/120/88 (W 22/318/120/82), VFC 65,0 (W 63,5), FCR 61 (60),
  resp 13,5 (13,6) → recuperación ≈ 37 (W 34). Sin editar empezaba 22:46. 12/12: PulseApp 22:58–08:49, VFC 79,2 (W 23:16–08:49, 74,7); 13/12 VFC 86,3 (86,7).

- **19→20/12 (53.ª referencia, acostarse 03:34)**: WHOOP (API) 02:34:17Z–10:20:21Z (03:34–11:20), cama 7:46, 25/278/108/56, 6 despertares, 94,8 %,
  VFC 74,76, FCR 61, resp 14,62 (+1,05 sobre su media de 30, la más alta), temp 34,69 (+0,98), SpO2 95,2, calificación 74 (81/34/95), recuperación 29.
  Código real (check/n20d): 03:35–11:20, 15/271/127/52, dormido 450, VFC 73,7, FCR 62, resp 14,4 → el sueño cuadra. App 39 / 71 (81/35/96).
  Con la VFC/FCR de WHOOP la fórmula da 47 (−18). **Castigo de respiración + temperatura (20/12, Android + iOS `Formulas.ILL_*` / `ill*`)**: 18/12 y 20/12
  son las DOS únicas noches de 202 (export + API) con respiración ≥ +0,7 rpm Y temperatura ≥ +0,8 °C sobre sus 30 noches (errores −11 y −18); con solo
  una de las dos (11 + 10 noches) error ≈ 0. Ahora −14 cuando coinciden (diferencia con `b.respMean` y `SkinTemp.deviation`; HomeData hoy y días pasados)
  y se QUITA el castigo de −12 por z > 2 de respiración (con los valores de WHOOP empeoraba: 3,711 → 3,723; el nuevo 3,604). PROVISIONAL (2 noches).
  Hoy: fórmula de la app 46 − 14 = 32 (W 29); antes 39 por el castigo viejo. Calificación con los 3 valores de WHOOP 71 (W 74). Monitor de salud de la app
  1/4 con "alta > 61"/"bajo < 79" = versión sin los márgenes del 18/12 (con ellos 3/4: solo la respiración fuera; WHOOP 4/5 con la respiración en rojo).
- **20→21/12 (54.ª referencia)**: WHOOP (API) 22:39:30Z–06:49:58Z (23:39–07:49, fin con ms .000 = editado/"fin del sueño"), 22/292/118/58, 8 despertares,
  95,5 %, VFC 122,38, FCR 55, resp 14,36 (+0,75 sobre su media de 30), temp 34,10 (+0,3), calificación 78 (89/48/96), recuperación 93. Código real (check/n21d):
  23:37–07:49, 21/248/136/87, dormido 471 (W ~468), VFC 120,3, FCR 55, resp 14,7 → la noche cuadra. App (versión antigua) 90 (castigo viejo de respiración),
  81 (90/65/95). Fórmula con la VFC/FCR de WHOOP 100,5 → 99 (W 93, −7); con la versión del 20/12 la app daría 99: el castigo nuevo NO salta (temp +0,3) y
  eso cuadra con la regla (solo respiración alta → sin castigo en 11 noches del export), pero WHOOP sale −7 (en lo alto la fórmula se pasa, ya visto).
  Tres noches seguidas con respiración alta (18, 20, 21/12: −11, −18, −7) → vigilar. **Regularidad 48 en WHOOP**: nuestra fórmula con SUS horas da 65 (las
  7 noches anteriores 14–20/12 cuadran a ±4: 74/85/83/77/88/70/35 vs 75/84/83/81/90/71/34). Probado "consecutivas" y "todos los pares": peor en el resto.
  Una sola noche rara → no se toca. Calificación con los 3 valores de WHOOP 76 (W 78).
  **Respiración sola (21/12, a petición del usuario)**: 203 noches, 12 con respiración ≥ +0,6 sin temperatura: errores +6/+1/−1/+1/0/+3/−1/−0,5/−6/−1/+4/−7,5
  (media ≈ 0) → castigos por respiración sola (umbral 0,5–0,7, 3–10 puntos) empeoran todos (3,62 → 3,63–3,69). IA de WHOOP: puede influir, sin regla publicada
  ni penalización acumulativa. CANDIDATO sin aplicar: respiración ≥ +0,7 dos noches seguidas → −8 (3,62 → 3,59) = solo lo apoya el 21/12 (una noche;
  el 3/8 con +0,65 no penaliza). Si se repite, aplicar. Fórmula ≥ 95 con valores de WHOOP: 17/11, 4/12, 7/12, 19/12 cuadran (±1,3) → no es sesgo en lo alto.
- **21→22/12 (55.ª referencia) y FIN del 2.º escalón (22/12, Android + iOS `REC_WHOOP_STEP2_UNTIL` / `recWhoopStep2Until` "2026-12-19")**: WHOOP (API)
  22:22:11Z–07:06:55Z (23:22–08:06), 21/273/104/127, 14 despertares, 96,4 %, VFC 101,47, FCR 57, resp 14,06 (+0,43), temp 32,86, calificación 84 (98,6/64/96),
  recuperación 76. Código real (check/n22d): 23:22–08:06 exacto, 33/312/117/62 (REM −65), dormido 491, VFC 99,5, FCR 57, resp 14,1. Calificación con los
  3 valores de WHOOP 83,9 (W 84). Recuperación con la VFC/FCR de WHOOP: con escalón 82 (−6), sin él 77 (−1); 21/12 99/96 (W 93). 1–17/12 con escalón MAE 1,2.
  Suma de errores 18–22/12 (con el castigo resp+temp) según el último día con escalón: 17/12 13 · 18–19/12 8 · 20/12 12 · 21/12 15 · nunca 20 → hasta el 19/12.
  Con 2–3 noches de apoyo (20 depende del castigo provisional); si vuelven noches a −4/−6 sin escalón, revisar. App con la VFC de hoy: 80 → ~75 (W 76).
- **24→25/12 (58.ª, Nochebuena, acostarse 04:35)**: WHOOP (API) 03:35:37Z–11:53:32Z (04:35–12:53), 36/243/108/111, 92,9 %, VFC 82,36, FCR 60, resp 13,54,
  calificación 75 (regularidad 17), recuperación 49. Código real (check/n26d, hr_log_ultimos + motion_minutes_ultimos): 04:36–12:54, 18/275/121/84, VFC 82,6, FCR 61,
  resp 13,2. Fórmula con la VFC/FCR de WHOOP 50 (W 49), con las nuestras 50.
- **25→26/12 (59.ª)**: WHOOP (API) 22:35:52Z–07:55:06Z (23:35–08:55), 27/337/126/69, 8 despertares, 95,2 %, VFC 91,67, FCR 57, resp 13,65, calificación 78
  (regularidad 36; con sus 3 valores la fórmula da 79), recuperación 57. Código real: 23:11–08:55, 29/335/101/119, dormido 555 (W 532), VFC 89,9, FCR 58, resp 13,8.
  Inicio −24: 23:11–23:32 quieto en la cama (giro 1,4 con 4 roces de 3–6 °/s, pulso 59–69), vuelta 23:33–35 (pulso 79) y quieto desde 23:36 (WHOOP 23:35:52);
  el despertar de 3 min no llega a los 5 de `trimBounds` → sin cambio (una noche). Recuperación: con la VFC/FCR de WHOOP la fórmula da 64 (W 57, −7), app ≈ 62.
  Sin castigo resp+temp (resp +0,15). Tras dos noches muy irregulares (regularidad 17 y 36): vigilar si WHOOP castiga eso (probado antes con regularidad sola: no).
  Usuario: se acostó 23:35 y editó en PulseApp → código real editado 23:35–08:56, 26/319/97/119, VFC 91,0, FCR 57 (= WHOOP) → app 66 (fórmula con base de
  WHOOP 63; el resto, la línea base propia). IA de WHOOP: no confirma castigo por irregularidad. Comprobado con el export (check/irr): 9 noches con esa y la
  anterior a < 45 % de regularidad → error de la fórmula −1,4 de media (−10…+3), o sea WHOOP NO baja por eso. 26/12 = ruido de WHOOP, sin cambio.
- **26→27/12 (60.ª, noche corta 21:21–03:44) y 27→28/12 (61.ª)**: WHOOP (API) 26→27 21:21:50–03:44:35, 12/266/83/22, VFC 100,89, FCR 60, resp 14,71,
  temp 34,84, calificación 70 (regularidad 29), recuperación 60; 27→28 22:38:02–07:58:03, 21/275/142/122, 6 despertares, 96,2 %, VFC 101,55, FCR 58,
  resp 13,55, calificación 78 (regularidad 45), recuperación 66. Código real (check/n28d): 26→27 21:30–03:45, 11/234/91/39, VFC 97,5, FCR 59, resp 14,85.
  Fórmula con la VFC/FCR de WHOOP: 27/12 73 (W 60) → con el castigo resp+temp (+1,2 rpm, ~+1,0 °C) 59 = 3.ª noche que lo apoya; 28/12 74 (W 66, −8);
  26/12 −7. Vigilar: si siguen −7/−8, escalón negativo desde el 26/12.
  **Movimiento perdido 00:55–06:30 y 06:36–07:58 del 28/12**: el pulso en directo (RR con decimales) se corta a las 00:55 y el pulso de la noche llega
  después del historial (RR enteros) → iOS volvió a cerrar o dormir la app (como 3/12 y 9/12); falta whoop_service_log/informe de Análisis para la causa.
  Sin movimiento (28 % de la ventana) `stageNight` daba null → noche solo por pulso: 22:32–08:09, despierto 75, 87 %, sin fases, VFC 107,3.
  **Arreglo (Android + iOS `SleepStager.fillMotionGaps`, `MOTION_GAP_FILL_MIN` 30 / `MOTION_GAP_FILL_HR` 5)**: hueco ≥ 30 min entre dos minutos con
  movimiento y con la mediana del pulso ≤ la de la ventana + 5 → minutos quietos (giro 1,4, 0 pasos). 28/12 → 22:37–07:58, 21/285/142/113, VFC 102,0
  (W 101,5), FCR 58. 21 noches de diciembre quitando el movimiento de inicio + 2 h a fin − 80 min (check/gap28/run.py): mismos inicio/fin y FCR,
  VFC ±0,9 ms, despierto −17 min de media. Sin la condición del pulso, 8/11 alargaba el fin 09:53 → 10:24 (sofá 10:23–11:02 sin el móvil, pulso 78);
  con ella las 46 noches 16/10→30/11 y las 24 de diciembre idénticas. También en noches editadas (9/12 tenía un hueco 05:27–07:51). Test de iOS en
  tests/stager. `night_recalc_v32` / iOS 32.
- **28→29/12 (62.ª) y 3.er escalón de WHOOP, hacia ABAJO (29/12, Android + iOS `Formulas.REC_WHOOP_STEP3` −7,7 desde "2026-12-26", `recoveryStep`)**:
  WHOOP (API) 23:50:06–07:59:50 (inicio .000 = editado), 15/257/123/95, 98,2 %, VFC 96,29, FCR 58, resp 14,03, temp 34,79, calificación 79 (regularidad 56),
  recuperación 60. Código real (check/n29d): 23:50–08:00, 8/272/124/86, dormido 482, VFC 95,9, FCR 58, resp 13,8 → la noche cuadra. App (versión 28/12) 69.
  Con la VFC/FCR EXACTAS de WHOOP la fórmula sale 26/12 +7, 27/12 +13 (−1 con el castigo resp+temp), 28/12 +8, 29/12 +8 → −7,7 = media de las 3 noches sin
  señales de enfermedad (aviso de la tarea programada del 27 y 28/12). Con el escalón: 26 0, 28 +1, 29 0, PERO 27/12 −9 (escalón + castigo se pasan: sin
  castigo +5) → una noche; vigilar si el castigo de −14 es demasiado con el escalón. 29/12 con nuestra VFC ≈ 60–62 (W 60). Abierto: cuando WHOOP lo quite, fecha de fin.
- **29→30/12, 30→31/12 y 31/12→1/1 (63.ª–65.ª)**: WHOOP (API) 30/12 22:24:35–06:56:10, 50/307/86/69, VFC 89,61, FCR 59, resp 13,89, temp 35,68, rec 52 ·
  31/12 21:02:00–07:25:36, 18/338/123/144, VFC 83,52, FCR 60, resp 13,49, rec 47 · 1/1 00:18:46–07:40:29, 20/221/126/75, VFC 71,65, FCR 61, resp 13,83, rec 31;
  siesta 1/1 16:24–17:27. Código real (check/n01j): 30/12 22:25–06:56, 31/291/113/76, VFC 84,9, FCR 60 · 31/12 21:02–07:30, 52/338/106/132, VFC 85,6, FCR 60 ·
  1/1 00:19–07:38, 18/233/133/55, VFC 72,7, FCR 62; siesta con la regla de la app 16:21–17:28. **El 3.er escalón (−7,7) se confirma con noches nuevas**: con la
  VFC/FCR de WHOOP 30/12 51 (W 52; sin escalón +7), 31/12 43 (47; +4), 1/1 29 (31; +6). Con nuestra VFC 44/46/30 → falla el 30/12 (−8) por la VFC (−4,7).
  31/12 despierto +34 (una noche). Sin cambio de código.
- **Batería "modo como WHOOP" (25–26/12, PARA UNA FUTURA MEJORA, a petición del usuario)**: con PulseApp la pulsera dura ~6 días y con solo WHOOP ~14 porque PulseApp pide
  pulso en directo (orden 3) 24 h y movimiento en bruto (100 Hz). Plan: sin movimiento en bruto (minutos de movimiento sacados del historial v18: [41] f32 nivel de
  actividad por segundo + gravedad @45/49/53; comprobado check/bat/parse.py + cmp.py con whoop_history_raw de 26–30/10 y 17–19/11: minutos quietos iguales en el
  98,9 % / 99,1 %, log act vs log giro r 0,96–0,98, giro ≈ 440·act^1,138), pulso en directo solo con la app abierta, historial cada 15 min, y si el historial no trae RR
  en la última hora volver a encender el directo (el 14/10 sin la app de WHOOP el historial vino sin RR; con ella 48 % de segundos). Recalibrar la VFC (+2 ms con RR del
  historial). Validar sueño/fases/VFC y medir band_battery.csv.

## Actividades como WHOOP (20/10, Android + iOS)
Referencia: entrenamiento funcional 19/10 con la pulsera en PulseApp y WHOOP a la vez. WHOOP: 18:16–18:54 (38:59), detectado solo,
esfuerzo 11,5, 271 kcal, FC media 127 (la media aritmética de esos segundos es 133: WHOOP no usa la media simple), máx 170,
zonas 0–4 = 3:48/21:16/9:07/4:40/0:08 con rangos 112/141/155/168/182 (WHOOP los actualizó solo el 19/10).
PulseApp iPhone (manual 18:15–19:00): 12,2, 484 kcal, 1082 pasos, zonas por % FCmáx 192 (en el iPhone NO estaba puesta la FC máx 199).
- Con nuestro pulso y los límites de WHOOP las zonas salen 3:51/21:13/9:07/4:40/0:08 → el pulso es el mismo; lo que cambia es el cálculo.
- Esfuerzo: con FCmáx 199, FCR 58 y la ventana de WHOOP sale **11,5 exacto** con la fórmula de siempre (no se toca).
- **Zonas = % de la reserva de FC** (40/60/70/80/90): `Formulas.zoneBounds/zoneOf`, FCR = `avgRestingHr` de la línea base guardada en
  prefs (`rhr_zone`). Con FCR 58/FCmáx 199 → 115/143/157/171/185 (WHOOP 112/141/155/168/182 → WHOOP parece usar FCmáx ≈196):
  CONFIRMADO 20/10 con "Ajustes de FC" de WHOOP: "fórmula de FC de reserva", FCR de referencia 59, FCmáx 195 (WHOOP la bajó de 199),
  zonas 112/141/155/168/182 = ceil(FCR + p·reserva) con p = 0,385/0,60/0,70/0,80/0,90 (`ZONE_HRR`). Con 195/59 el funcional sale
  3:49/21:14/9:07/4:39/0:08 (WHOOP 3:48/21:16/9:07/4:40/0:08), esfuerzo 11,7 (WHOOP 11,5; con 199 daba 11,5: la curva se ajustó con 199),
  kcal 291 (WHOOP 271). El usuario debe poner FC máxima 195 en Sobre mí. `ZoneDayCache` cabecera v3 con los límites.
  IA de WHOOP: autodetección = subida mantenida de pulso y movimiento, mínimo 12 min y esfuerzo ≥ 0,1; la FC media de WHOOP filtra
  artefactos y recorta (no es la media simple: media 133, mediana 132, armónica 130,5, WHOOP 127). Detección ahora ≥12 min y ≥8 de núcleo.
- **Calorías de actividad = minutos por zona × factor × metabolismo basal/min** (`Formulas.ZONE_KCAL_BMR` = 1,09/5,13/10,14/10,14/14,56/16,53,
  ajustado con 173 entrenos del export, MAE 13 kcal). Funcional: 272 (WHOOP 271). Keytel daba 484.
- **Calorías del día**: sin el ×1,15. Export: fuera de entrenos 1644 kcal/24 h de mediana ≈ metabolismo basal. Las calorías del día NO
  dependen de llevar la pulsera: base por la hora del día + actividades guardadas (por eso salían 2300 con 1,5 h conectada).
- **Detección automática** (`Formulas.detectActivities` + `AutoActivityScanner`, cada 5 min desde el servicio y al abrir Inicio, sobre
  las últimas 36 h de hr_log): núcleo ≥50 % reserva con huecos ≤5 min, inicio hacia atrás mientras ≥40 %, ≥15 min y ≥10 min de núcleo,
  solo si acabó hace ≥10 min y no se solapa. Funcional 19/10 → 18:16–18:54 exacto; en 7 días solo encuentra además 15/10 18:11–18:37
  (por confirmar con WHOOP). Sustituye la regla en directo (60 %/55 % FCmáx, que daba 18:18–19:00).
- `recalcAllOnce` (prefs `act_recalc`=1): al instalar, rehace zonas/kcal/esfuerzo de todas las actividades guardadas.
- Pasos: WHOOP no muestra pasos en el funcional (sí en fútbol: 6217). Los de PulseApp solo cuentan con el movimiento activado y
  cuentan de menos (~50 %): falta la prueba de 100 pasos. Arnés: /home/claude/check/ftest7/C.kt.

## MCP de WHOOP (20/10, conectado por el usuario en Claude — SOLO para calibrar, la app sigue sin usar la API)
Herramientas mcp__Whoop__get_workouts / get_sleeps / get_recoveries / get_cycles / get_body_measurements: datos oficiales ya puntuados
(no hay pulso segundo a segundo; un entreno aparece ~15 min después de acabar). Ya no hace falta pedir capturas de WHOOP: solo los archivos
de PulseApp (hr_log, motion_minutes). Perfil: 1,69 m, 68 kg, FCmáx 195.
- Entrenos con ms ".000" en inicio/fin = puestos A MANO en WHOOP (p. ej. funcional 15/10 17:56–19:01); los automáticos tienen ms sueltos.
- Calorías por zona (`ZONE_KCAL_BMR`) con las duraciones por zona de la API: 8 entrenos 14–20/10 dentro de ±8 %
  (func 20/10 250 vs 261, fútbol 19/10 666 vs 643, func 19/10 291 vs 271, pickleball 469 vs 434, fútbol 15/10 435 vs 423, fútbol 14/10 540 vs 543).
- Funcional 20/10 (automático en WHOOP 18:20:00–19:04:59, 12,6, 121 de media, 261 kcal, zona 0 22:30): WHOOP alarga la actividad mientras
  sigues moviéndote con el pulso ~100–120 (no corta en la bajada como el 19/10). PulseApp (versión antigua) 18:22–18:48, 11,0. Falta el
  hr_log/motion de ese día para ajustar el FINAL de la detección con movimiento.
- **Detección v2 (20/10, con hr_log_17 + motion_minutes_5)**: tramo ≥26 % reserva (tolera 2 min), núcleo ≥50 % (≥8 min), inicio = 1.er núcleo
  adelantado mientras ≥ zona 1, fin = último núcleo o el último minuto en que el pulso VUELVE A SUBIR ≥5 lpm sobre el mínimo desde entonces.
  19/10 → 18:16:00–18:54:59 y 20/10 → 18:20:00–19:04:59, los dos EXACTOS a WHOOP; sin falsos positivos del 14 al 20/10.
  (El movimiento no hizo falta: el 19/10 tras el núcleo el pulso solo baja; el 20/10 hay subidas de 104→115 y 98→104 con pasos.)
- Esfuerzo con la ventana y zonas de WHOOP (FCmáx 195/FCR 59): func 19/10 11,7 (WHOOP 11,5), func 20/10 12,0 (12,6), func manual 15/10
  10,6 (12,1). En funcionales WHOOP da más peso a la duración moderada (y separa cardio/muscular). Probado: zonas ponderadas y curva
  reajustada con export+API → no mejora (MAE ~1,5–1,8). NO se toca hasta tener ~10 entrenos con pulso segundo a segundo + API.
- Siesta tomada como noche (20/10, 20:28–21:58 en el sofá): `MetricsCalculator.analyze` ahora mira de las 18:00 de ayer a las 14:00 de hoy.

## Pendiente (en orden)
0. ~~Deslizar para actualizar~~ HECHO 24/10: Android `ui/PullScrollView` (umbral 80 dp, flecha ↓ que gira al pasar el umbral, logo girando,
   pide historial a la pulsera y recalcula; aviso negro "DATOS ACTUALIZADOS · SINCRONIZADO ✓ HH:MM" 2,2 s). iOS: el `PullOffsetKey` NO
   funcionaba en el iPhone → `.refreshable` nativo (ruedecita de iOS) + logo girando + mismo aviso (24/10).
0b. ~~Cambio de hora~~ HECHO 25/10 (desfase en las líneas cercanas al cambio + arreglo único del 25/10, ver 24→25).
1. ~~Prueba de 100 pasos~~ HECHA 24/10 16:34 (iPhone): 5166 → 5266 = 100 contados de 100 reales (motion_minutes: 16:34 90 pasos, 16:35 59).
   Andando normal (84–115 pasos/min) cuenta bien; no se toca. Falta: andar rápido/escaleras.
   25/10: fregar/gesticular de pie 1 min (12:59–13:00, ENMO 1825 mg) → 0 pasos. Sentado simulando andar (pierna + brazo) cuenta los pasos
   (inevitable: la muñeca no ve las piernas) y solo con el brazo suma a ratos 4–20/min (13:01–13:07). Racha mínima con ritmo 4 → 8
   (`ImuStepCounter.MIN_RUN` / iOS `minRun`; se suman los 8 al llegar). 12–25 % de los pasos de cada día están en minutos con < 20 pasos:
   validar con los pasos diarios de WHOOP.
   25/10 13:21: WHOOP NO contó esos pasos sentado. Gravedad media por minuto (motion_minutes): andando de verdad gx ≥ 0,8 en el 97 % de
   127 minutos (mediana 0,95: brazo colgando); sentado simulando gx −0,13…0,50. Posible filtro por orientación (contar solo con el brazo
   abajo) pero falta saber qué pasa andando con el móvil en la mano / manos en los bolsillos (12:42–12:43 y 12:55–12:57: 72/59/26/42 pasos con
   gx −0,77…−0,14, sin explicar). iOS: botón "Grabar prueba de pasos (20 min)" en Mi WHOOP → imu_prueba.csv (crudo 100 Hz,
   `ImuTestRecorder`) para afinarlo con una prueba guiada antes de tocar el contador.
   25/10 20:41 (imu_prueba.csv, check/imu/p1.csv, arnés check/imu/S.kt): el grabador BORRABA lo anterior al pulsar otra vez → solo llegó la
   última prueba (las de andar/escaleras se perdieron; arreglado: ahora añade con "#inicio,ms"). Contador actual: sentado pierna+brazo 15
   de 30, sentado solo brazo 29 de 30, de pie balanceando 20 de 30. **La orientación NO sirve**: brazo colgando ahora da gx −0,97 (por la
   mañana +0,95: la pulsera se puso al revés u otra muñeca) y sentado con el brazo colgando |gx| 0,8–1,0 = igual que andando. Giro medio
   en esas simulaciones 110–280 °/s (filtro actual > 250); falta el giro andando de verdad para decidir un umbral → repetir andar normal /
   móvil / bolsillos / rápido / escaleras en una grabación.
   25/10 20:58 (check/imu/p2.csv, 26 pasos cada una): contador actual andar normal 27, mirando el móvil 27, mano en el bolsillo 25 → bien.
   El usuario NO cambió la pulsera (brazo colgando gx −0,9 en las dos pruebas de hoy; el +0,95 de motion_minutes era otro dato, no fiarse).
   Rasgos (check/imu/feat.py): giro medio andar normal 118 °/s (por segundo hasta 164), móvil 31, bolsillo 57; sentado pierna+brazo 242,
   sentado brazo 209, de pie balanceo 116 (= andar, indistinguible). Candidato: bajar el tope de giro 250 → ~180 °/s (quita lo de sentado)
   PERO falta andar rápido y escaleras (más balanceo) antes de aplicarlo. sd|a|/giro no separa (andar 0,25 vs sentado 0,23).
   26/10 08:14 andar rápido 40 pasos (check/imu/rap.csv) → el contador daba **12**: giro 200–300 °/s (= sentado simulando), picos de 3 g y
   intervalos irregulares (0,32/0,63…) que rompían la racha. Escaleras 22 escalones + 3 pasos (esc.csv) → 26 bien. NINGÚN rasgo separa andar
   rápido de simular sentado (giro, sd|a|, alta frecuencia, frecuencia dominante: check/imu/feat2.py). Se prioriza andar de verdad:
   MAX_STEP_G 3 → 4, MAX_STEP_GYRO 250 → 350, ritmo 1,6 → 2,2 (Android + iOS; port Python check/imu/sc.py = Kotlin). Resultado: normal/móvil/
   bolsillo/rápido/escaleras 27/27/27/42/26 (reales 26/26/26/40/25); simulaciones sentado/de pie 64 → 84 falsos (inevitable).
2. ~~Orden de parar el IMU~~ HECHO: 106 `[0,0]` (ver Acelerómetro).
3. ~~Clasificador de sueño en 4 fases~~ HECHO v1 (16/10, ver arriba). Falta validar la colocación con más noches y usar fases en recuperación (VFC en profundo).
4. Integrar movimiento en Sueño, Recuperación, Strain, actividades automáticas y pasos en el inicio.
5. Historial de la pulsera con ACK (caso fútbol). 6. ~~Frecuencia respiratoria por análisis espectral~~ HECHO 17/10. 7. Coach (en espera).

## iOS (carpeta ios/)
- SwiftUI + CoreBluetooth, iOS 16, proyecto generado con XcodeGen (`ios/project.yml`); .ipa sin firmar vía `.github/workflows/build-ios.yml` (macos-15).
- `ios/PulseApp/Core` es el port 1:1 del núcleo Kotlin (verificado numéricamente contra Kotlin con datos reales). No tocar fórmulas sin cambiarlas también en Android.
- Mismas reglas: nunca enviar opcodes 25, 29, 32, 36, 37, 38, 45, 99; no perder datos.
- Los CSV usan hora LOCAL "yyyy-MM-ddTHH:mm:ss" (igual que Android).

## Aspecto WHOOP (17/10, Android; iOS pendiente)
Copiado de capturas reales de la app de WHOOP del usuario (Inicio entero, Monitor de salud, Monitor de estrés, menú "+", detalle de Pickleball).
- `MainActivity` (Inicio): cabecera (perfil, racha 🔥 = días seguidos con ≥1 h de pulso, píldora "< HOY >" que navega a días pasados,
  pulsera con punto verde/ámbar/gris → Mi WHOOP), marca PULSE, 3 anillos finos (`CircularRingView.strokeRatio/numberRatio/suffixRatio`),
  tarjetas Monitor de salud (DENTRO DEL RANGO x/y métricas) y Monitor de estrés, "Mi día" con "+" (menú: agregar/iniciar actividad, Mi WHOOP),
  Perspectiva diaria (texto propio, `Insight`), Actividades de hoy (píldoras), El sueño de esta noche (hora de dormir + hora de despertar EDITABLE,
  `SleepPlanner.wakeMinute`), Mi panel de control (16 filas con valor, tendencia y media de 30 días; PERSONALIZAR oculta filas) y "Más" (ajustes).
  Cabecera fija con anillos pequeños al bajar.
- Todos los números de Inicio salen de `HomeDataLoader.load(dayOffset)` (`HomeData.kt`): hoy en directo con las fórmulas de siempre; días pasados
  recalculados con lo guardado (recuperación con la línea base de los días ANTERIORES, `BaselineProvider.computeFrom`). Zonas semanales con
  `ZoneDayCache` (una pasada por hr_log.csv, caché `zone_days.csv` solo de días cerrados hace ≥3 días). Zonas = % FC máx de la app (no las de WHOOP).
- `HealthActivity` = Monitor de salud (pulso en directo + zona, respiración/FCR/VFC con etiqueta "dentro de / elevado > / baja <", temp sin datos).
- `StressDetailActivity` = Día total / Sin actividad / Sueño frente a un día habitual a la misma hora (`StressBreakdown`).
- `ActivityDetailActivity` (nuevo): esfuerzo y pasos vs media del deporte, gráfica de pulso, zonas con segundos y rango típico, estadísticas clave.
  Menú ··· = editar / eliminar (`ActivitySessionDao.delete`). Tipos: añadido "Pickleball".
- Vistas nuevas en `ui/WhoopViews.kt`; piezas por código en `WhoopUi.kt` (objeto `W`); colores `w_*` en colors.xml; estilos TitleW/HeadingW/ButtonW.
- Comprobado 17/10 con datos reales: compila, recursos enlazan con aapt2, y las gráficas se dibujaron a PNG con un "lienzo" Java2D
  (ver abajo). Estrés del sueño 16→17: 7:20/0:35/0:05 (WHOOP 7:39/0:19/0:00).
- Logo (17/10): anillo con degradado azul→verde (#02A9F7→#16EC06) atravesado por un latido blanco, sobre negro. `drawable/ic_logo.xml`,
  icono adaptativo `mipmap-anydpi-v26` + PNG en todas las densidades, arranque Android 12 en negro (`values-v31/themes.xml`).
  Pantalla de carga animada `ui/LoadingView.kt` (anillo que gira, latido que se dibuja con estela, onda al latir, letras de CARGANDO
  que saltan) en `loadingOverlay` de Inicio; se quita al tener los datos (mínimo 1,6 s, máximo 9 s).
- Sueño (`SleepDetailActivity`, 17/10) y Esfuerzo (`ActivitiesListActivity`) rehechos como WHOOP; reciben `EXTRA_DAY_OFFSET` desde Inicio.
  Gráficas semanales con `ui/WeekChartView.kt` (barras/apiladas, rangos de horas, líneas), `SleepTimelineBar`, `TriSegmentView`.
  `DayRecord` lleva fases, despertares, latencia, tiempo en cama, desglose de la necesidad, fuerza y zonas 1–5 (`ZoneDay` v2).
  Umbrales de los 3 tramos (deficiente/suficiente/óptimo): horas vs necesidad 70/85, regularidad 65/80, eficiencia 80/90, estrés alto 0/5 %.
  Esfuerzo recomendado (marca blanca): recuperación verde 16, amarilla 12, roja 8.
- Pendiente de aspecto: Recuperación y Sobre mí siguen con el diseño anterior.
- **iOS (17/10, rama `ios-whoop-ui`)**: portado el mismo diseño. `Core/HomeData.swift` = HomeDataLoader/DayRecord/ZoneDayCache/Insight/StressBreakdown
  (mismas cuentas que Android). `UI/HomeStore.swift` calcula en una cola y guarda 50 s; `Route` para navegar. Pantallas: `HomeView`, `SleepScreen`,
  `StrainScreen`, `DetailScreens` (Salud, Estrés, Actividad). Piezas en `WComponents.swift`, gráficas con `Canvas` en `WCharts.swift`, carga animada
  `LoadingView.swift`, barra de pestañas flotante en `Screens1.swift`. Icono nuevo (AppIcon 1024) y arranque negro con logo (LaunchLogo/LaunchBackground).
  `DailyMetrics` iOS guarda fases (light/deep/rem/awake/wakeEpisodes/latency, opcionales) y `BaselineProvider` usa `newMethodSince` como Android.
  Compila en GitHub Actions (macos-15). El workflow saca los errores de Swift como avisos (`::error`) legibles por la API sin login.
- **Pasar datos de Android a iOS (17/10)**: Android Más → "Exportar datos (para iPhone)" comparte hr_log.csv, motion_minutes.csv y
  pulse_daily_metrics.csv / pulse_activity_sessions.csv / pulse_profile.csv (primera línea "#pulseapp_… v1"). iOS Más → "Importar datos de Android"
  (`Core/AndroidImport.swift`): mezcla pulso (sin duplicar segundos, `HrLog.mergeImport/finishMerge`) y movimiento; días, actividades y perfil solo
  rellenan lo que falta. En la rama, `build.yml` también compila el APK en `ios-whoop-ui`.
- **Comunidad (17/10)**: equipos como WHOOP sobre **Supabase** (REST sin librerías). Script `supabase/comunidad.sql` (tablas profiles, teams,
  team_members, day_stats, messages + RLS: solo ves a gente de tus equipos; RPC create_team/join_team con código de 6). Probado en Postgres 16 +
  PostgREST 12 local. Cada móvil entra con cuenta ANÓNIMA (hay que activar "Allow anonymous sign-ins"). URL/clave: `CommunityConfig`
  (`BUILT_IN_URL/KEY` en Android `Community.kt`, `builtInUrl/Key` en iOS `Core/Community.swift`; proyecto del usuario neqnpiscmaslyymrmqws con clave publishable, puestas el 18/10; se acepta la URL con /rest/v1).
  Sube hoy+ayer (`CommunitySync`, máx. cada 10 min) al calcular Inicio. Pantallas: Android `CommunityActivity`/`TeamActivity` (pestaña "Equipos"),
  iOS `UI/CommunityScreens.swift`. Ganadores del lunes 17:00 = mensaje calculado en la app (`WeeklyWinners`, medias lun–dom), no hay cron.
- **Instalar en el iPhone sin Mac**: iloader (Windows, con iTunes de la web de Apple) → SideStore + LocalDevVPN; el .ipa se mete con "Import IPA".
  Certificado gratuito = 7 días (refresca SideStore o volver a "Import IPA"). Errores vistos: 502 anisette (cambiar servidor), SMS 2FA 403 (esperar),
  SideStore -80045 al iniciar sesión (cambiar servidor anisette en SideStore).

## Herramientas de comprobación (en el contenedor de Claude, no van en la app)
- Recursos: `/tmp/claude-0/rescheck/run.sh` (aapt2 de PyPI `aapt2==0.2.1` + stubs de Material3 → R.java real).
- Kotlin: `/tmp/claude-0/rescheck/kt.sh` (kotlinc + android.jar + stubs de /home/claude/check/stubs + coroutines).
- Dibujo de vistas a PNG: `/tmp/claude-0/shim` (clases android.graphics/View falsas sobre Java2D) + `h/Render.kt`.

- **Sueño % y Monitor de salud (17/12, capturas 14–17/12 + hr_log__36 + motion_minutes_24)**: WHOOP 89/92/94/91 (horas/regularidad/eficiencia
  100/75/96, 100/84/92, 100/83/95, 98/81/95), PulseApp 85/90/89/87 (100/67/94, 100/83/94, 100/80/91, 96/75/94). La API da
  `sleep_performance_percentage` = calificación. (1) **Fórmula** (con los 3 datos de WHOOP daba 88/90/90/89): nueva con curva en la
  regularidad y redondeo (ver Fórmulas) → 88/92/93/90. (2) **Regularidad**: con las horas de WHOOP la fórmula da 74/85/83/77 (WHOOP 75/84/83/81)
  y con las horas del código actual 74/83/82/78 → los 67/75 de la app son de la versión instalada (5/12) o de noches guardadas antes de editar;
  no hace falta cambio. Noches 28–29/11 y 5–6/12 (editadas o con siesta) fallan 15–21 puntos con las horas de WHOOP: WHOOP no recalcula su regularidad
  al editar. (3) **Eficiencia** ±2–4 (16/12 91 vs 95: despierto 48 vs ~26): fases, sin regla general.
  Noches (código real check/n17d): 15/12 22:57–09:37 (W 22:56–09:20), 16/12 22:51–08:15 (22:50–08:12), 17/12 23:04–07:39 (23:04–07:31), VFC 89,1/89,8/94,8
  (W 91,1/89,9/97,2). **Monitor de salud**: respiración 13,9 con rango 13,4–13,7 → WHOOP "cerca de 13,7" en verde; su ayuda: "Verde = 14,1 e inferior,
  Naranja 14,2–14,3, Rojo ≥ 14,4" → ahora (Android `HomeDataLoader.RESP_OK_MARGIN` + iOS `respOkMargin` 0,4) la respiración cuenta como bien hasta el
  límite + 0,4 y la etiqueta dice "cerca de X" (PulseApp 13,8 con rango hasta 13,5 → 5/5 como WHOOP). VFC y FCR sin margen (no hay datos de dónde corta).
- **17→18/12 (51.ª referencia)**: WHOOP (API) 21:57:38Z–06:53:12Z (22:57–07:53), VFC 69,49, FCR 63, resp 14,30 (la más alta de 30 noches, z 3,8), temp 34,81
  (+1,1), calificación 87 (98/90/98, estrés del sueño alto 8 %), recuperación 30. Código real (check/n18d): 22:58–07:53, 28/331/90/86, VFC 71,6, FCR 62,
  resp 14,1 → app 44 (captura), calificación 93 (96/88/94, estrés alto 2 %). 17/12 con los datos de hoy: fin 07:20 (antes 07:39; W 07:31).
  - **Recuperación −11 de WHOOP**: con su VFC/FCR la fórmula da 41 (W 30). No es la respiración: export + API, 10 noches con la respiración por encima del
    verde de WHOOP (14,0–14,7, z 2,1–3,2) → error medio +0,8 (sin castigo); temperatura +0,8…+1,7 °C → sin patrón (check/n18d resp.py, flag.py, temp.py).
    Única noche con respiración z 3,8 + temp +1,2 + FCR +5 (¿empezando a ponerse malo?). Sin cambio. Ojo: nuestro castigo de −12 por z > 2 de respiración
    NO lo hace WHOOP en esas 10 noches (revisar si salta a menudo en la app).
  - **Calificación del sueño: WHOOP castiga el estrés del sueño alto**: con sus 3 valores la fórmula da 95,7 (W 87). Residuos frente a su estrés alto del
    sueño: 17/12 0 % +0,8 · 16/12 0 % +1,7 · 14/12 0 % +0,4 · 15/12 2 % −0,3 · 12/11 4,1 % −2,3 · 4/11 9,3 % −4,0 · 18/12 8 % −8,7 · 26/11 10 % −8,6 →
    ≈ −1,1 por punto por encima del 2 % (provisional, 8 noches). NO aplicado: nuestro estrés alto del sueño hoy da 2 % (W 8 %): la regla `SLEEP_HIGH_HR`
    (pulso ≥ FCR ref + 19) cuenta 14 min; con +17 saldrían ~6–7 %. Para la ronda: reajustar `SLEEP_HIGH_HR` con 14–18/12 y luego meter el castigo en
    `sleepScore` (HomeData hoy y días pasados, Android + iOS).
  - **Monitor de salud: límites de verde de WHOOP (ventanas de ayuda 18/12)**: VFC rango 79–98 → verde ≥ 65, naranja 52–64, rojo ≤ 51; FCR 56–59 →
    verde ≤ 65, naranja 66–68, rojo ≥ 69; temperatura 33,1–34,1 °C → verde ≤ 34,9, naranja 35,0–35,5, rojo ≥ 35,6; respiración (17/12) 13,4–13,7 →
    verde ≤ 14,1, naranja 14,2–14,3, rojo ≥ 14,4. Media ± k·sd de 30 noches da k distinto por métrica (1,5–3,2) → no es una regla común. Aplicado
    (Android `HomeDataLoader.HRV_OK_REL/RHR_OK_MARGIN/TEMP_OK_MARGIN`, iOS igual): VFC verde hasta el límite −18 %, FCR +6, temperatura ±0,8 (antes 0,5),
    respiración +0,4. Hoy: PulseApp 3/4 (respiración alta) = WHOOP 4/5 (respiración elevada). PROVISIONAL (un día, una persona).
  - **IA de WHOOP (18/12)**: medias 18/11→17/12 VFC 90,5 / FCR 57,7 / resp 13,5 = las nuestras con la API (media simple de las 30 noches ANTERIORES:
    90,51 / 57,73 / 13,53, check/n18d/thr.py) → confirmado. Respiración y temperatura "pueden influir" según tu patrón y junto a otras alteraciones, sin
    umbral ni peso publicados; el umbral del Monitor de salud NO es el de la recuperación. Sin noches anteriores con respiración y temperatura altas a la vez
    → no se puede comprobar; si se repite, probar un castigo solo cuando coincidan (resp z > 3 y temp > +0,8).
- **18→19/12 (52.ª referencia, película tumbado desde las 22:10, editada en las dos apps a 00:30–08:56)**: WHOOP (API, editada) 23:30:27Z–07:55:36Z,
  dormido 7:34, 50/263/103/90, 92,0 %, VFC 130,11, FCR 52, resp 13,54, calificación 85 (96/71/92/0), recuperación 98 (sin editar: 22:12–08:55, VFC 119, FCR 54,
  resp 14,1, sueño 87 (100/78/88/0), recuperación 94). PulseApp editada (código real check/n19d) 00:30–08:57, 48/303/89/67, dormido 459, VFC 133,8, FCR 52,
  resp 13,8 → app 99 (captura), calificación 83 (94/70/90/1); sin editar 22:10–08:55, VFC 116,9, FCR 54, resp 14,1 → 99, calificación 89 (100/78/88/2).
  Con su VFC/FCR la fórmula da 99 (W 98; tope arriba). La calificación nueva con los 3 valores de WHOOP da 85 exacto (editada); la diferencia de la app
  (83) es horas 94 vs 96 y eficiencia 90 vs 92. Sin editar, monitor de salud: resp 14,1 "alta > 13,6" en PulseApp y verde en WHOOP (su rango acaba en 13,7,
  el nuestro en 13,6: nuestra respiración sale ~0,2 baja) → borde, no se toca. Sin cambio de código.
- **22→23/12 (56.ª referencia)**: WHOOP (API) 21:35:39Z–06:44:48Z (22:35–07:44, fin con ms .000 = pulsado/editado), 53/290/109/98, 8 despertares, 90,3 %,
  VFC 135,33, FCR 52, resp 13,65, calificación 85 (regularidad 66), recuperación 96. Código real (check/n23d): 22:28–07:44, 31/374/76/75, dormido 525, VFC 129,8,
  FCR 53, resp 13,8. Inicio −7: tumbado quieto desde las 22:28 con pulso 52–56 (= dormido) → no se distingue. Fórmula con la VFC/FCR de WHOOP 99 (W 96; sin
  escalón ya), con las nuestras 97. Calificación con sus 3 valores 84 (W 85). Profundo −33. Sin cambio de fórmulas.
  **Exportar últimos 3 días (iOS `Core/RecentExport.swift`, Mi WHOOP → Exportar)**: hr_log ya ~160 MB; "Preparar últimos 3 días" copia el final de hr_log
  (HrLog.offsetBefore desde las 00:00 de hace 3 días) y motion_minutes de esos días a hr_log_ultimos.csv / motion_minutes_ultimos.csv (≈ 15 MB + 0,5 MB). Basta para el arnés.
- **23→24/12 (57.ª referencia)**: WHOOP (API) 22:01:36Z–07:09:12Z (23:01–08:09), 37/311/105/95, 8 despertares, 93,2 %, VFC 83,50, FCR 59, resp 13,91,
  calificación 90 (regularidad 78), recuperación 52. Código real (check/n24d): 22:59–08:12, 27/352/128/46, dormido 526, VFC 82,4, FCR 59, resp 13,5.
  Fórmula con la VFC/FCR de WHOOP 51 (W 52, sin escalón), con las nuestras 49. Calificación con sus 3 valores 90 (= W). REM −49 / profundo +23. Sin cambios.
- **Instalar y renovar en iPhone con SideStore (24/12)**: funciona en el iPhone del usuario (iOS 27.2.1, SideStore 0.7.0 estable instalada con iloader).
  Problemas y arreglos: (1) "rppairing UDID not found" → iloader Delete Stored Pairing + Manage Pairing File → Place; (2) iniciar sesión daba
  401 PTM/TK y luego -45063 = fallo de Apple con el anisette "en el dispositivo" (SideStore#1789) → User Customizations: On-Device Anisette OFF,
  servidor SideStore (New) con Auto Rotation OFF, Anisette Client Configuration → Fetch → Save as Overrides (el de abajo), Reset adi.pb, cerrar y entrar;
  (3) PulseApp instalada con iloader NO sale en SideStore → instalarla desde SideStore (+ → .ipa) con PulseApp CERRADA (si está abierta, por el
  Bluetooth en segundo plano, `installIpa` por instproxy se queda colgado sin error). Mismo App ID com.pulseapp.ios.F28GC9MCKG → conserva los datos.
  Renovar con PulseApp abierta sí funciona (5 s, solo perfil). Atajo 4:30 diario: Enable LocalDevVPN → Refresh All Apps. Amigos: misma cuenta del usuario
  (su PulseApp ya está firmada con ella → no pierden datos); OJO cuenta gratuita: límite de dispositivos registrados (~3 por semana).
  **Fuente de SideStore** (build-ios.yml, `ios/Tools/make_source.py`): cada compilación de ios-whoop-ui lleva versión 1.0.<run_number> (build = run_number)
  y sube PulseApp-<N>.ipa + icon.png + apps.json a la release fija `sidestore` (quedan los 3 últimos .ipa). URL para SideStore → Sources:
  https://github.com/dtorress7/pulse-app/releases/download/sidestore/apps.json
  Funciona desde la compilación 135 (24/12): hizo falta CFBundleVersion/ShortVersionString = $(CURRENT_PROJECT_VERSION)/$(MARKETING_VERSION) en
  project.yml y el CI de iOS va en `macos-15-intel` (los Mac arm64 de GitHub se quedaban sin hueco: "job was not acquired"; tarda ~25 min).
