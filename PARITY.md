# Paridad Android ↔ Web y agente de sesiones

Regla principal (inspirada en la disciplina de paridad de Hydra Mobile, aplicada a nuestras superficies): **una funcionalidad no está terminada hasta que existe en Web y en Android con el mismo comportamiento**, o está marcada explícitamente aquí como diferencia de plataforma con su motivo.

## Qué tiene que coincidir

- **Acciones y reglas**: mismo modelo (`core`), mismos límites, validaciones, estados y permisos. Toda regla que decide datos va en funciones Kotlin puras de `core` (no duplicada dentro de un composable o una vista HTML).
- **Estados**: carga (`loading`), vacío (`empty`), error (`error`), sin conexión / último dato bueno (`offline`), conflicto de sincronización (`conflict`), oculto/spoiler (`private/spoiler`), proveedor sin configurar (`not-configured`) y sin permiso (`forbidden`). Si un estado existe en una superficie, la otra muestra también una salida comprensible.
- **Sincronización y rollback**: las ediciones optimistas vuelven al valor anterior si el servidor las rechaza; los reintentos llevan `opId` idempotente y no duplican efectos; los conflictos indican el grupo de campos y los valores concretos en ambas versiones.
- **Palabras**: los textos compartidos salen de **un único fichero canónico**: `core/src/main/resources/i18n/shared_strings.json`. De ahí se generan los `<string>` y `<plurals>` de `app/src/main/res/values/strings.xml` y `values-es/strings.xml`, y el servidor los lee mediante `SharedStrings` / `Tx.shared(key)`. Los tests de Android, core y servidor comparan claves, plurales y valores byte a byte y verifican especificadores de formato (`%1$s`, `%d`, …) compatibles.
- **Fixtures JSON compartidos**: los casos de DTO, cambios, conflictos y reportes del agente viven en `core/src/test/resources/parity-fixtures/` y se añaden al classpath de test de `:server`, de forma que core y servidor decodifican los mismos ficheros.

## Cómo editar strings

```bash
# 1. Edita core/src/main/resources/i18n/shared_strings.json (claves nuevas en en y es)
python3 tools/sync-strings.py --write   # actualiza strings.xml y values-es/strings.xml y verifica
python3 tools/sync-strings.py --check   # CI comprueba que no hay drift
```

Si editas directamente un XML de Android, importa primero y corrige cualquier diferencia en español o placeholders:

```bash
python3 tools/sync-strings.py --import-android
```

Los textos solo de Android (por ejemplo integraciones con permisos de sistema) pueden seguir en XML, pero al añadirlos al JSON quedan protegidos por la paridad automática. Los textos del servidor que ya existen en `strings.xml` usan `SharedStrings.en(key)` en `Text.kt` para que inglés coincida literalmente.

## Matriz de superficies

Leyenda: **A** = Android autónomo, **A+S** = Android vinculado al servidor, **W** = Web en servidor propio, **Agente** = proceso opcional en PC.

| Función / acción | A | A+S | W | Agente | Notas y diferencias permitidas |
| --- | --- | --- | --- | --- | --- |
| Importar biblioteca Steam / filtrar / HLTB / ProtonDB / Deck | Sí | Sí (datos del servidor) | Sí | No | El móvil vinculado no vuelve a consultar HLTB/Steam por su cuenta. |
| Integridad de biblioteca Steam y horas offline | Sí | Sí (el servidor guarda la última copia buena) | Sí (aviso en cabecera/Ajustes) | No | Si `game_count` no cuadra o hay caída absurda, se conserva la biblioteca buena y queda marcada como desactualizada. |
| Merge de 3 vías por grupos y `opId` | Sí (local) | Sí (cola offline + conflictos por grupo) | Sí (edición + avisos de conflicto) | Reportes por ID | Los grupos de progreso son atómicos; notas, valoración, fechas, ocultar y longitud manual se combinan por separado. |
| Temporizador de sesión manual | Sí | Sí (sincronizado en Shelf) | Sí | No (usa reportes reales) | Uno activo por dispositivo; límite inicial de 4 h con extensión +2 h o cierre corregido. |
| Agente de escritorio voluntario | No | Ajustes del token y vista de historial | Ajustes del token, estado y reportes | Sí | Token con alcance solo `SESSIONS_WRITE`, revocable, mostrado una vez; nunca el token completo del móvil. |
| Logros oficiales de Steam | Sí (clave Steam local) | Sí (calculados en servidor) | Sí | No | Solo desbloqueos de juegos jugados; schemas perezosos para no jugados; corte global en 429. Ocultos ocultos por defecto. |
| Diario de hitos de logros (50/100 %, etc.) | Sí | Sí (calculados de horas/timestamps) | Sí | No | Fecha histórica del logro exacto que cruza el umbral, no la fecha de sincronización. Umbrales configurables. |
| Souvenir privado (captura adjunta a hito/diario) | Sí (local) | Sí (binario en servidor, copia local) | Sí (binario en servidor) | No | Privado siempre; sin overlay; opcional en copias (ZIP con `backup.json`, `souvenirs/` y `artwork/`). |
| Arte override: portada, hero, logo, subida y SteamGridDB | Sí | Sí (override sincronizado; imágenes cacheadas en ambos) | Sí | No | SteamGridDB en servidor con clave cifrada en `integrations.key` (o env). URLs custom con defensa SSRF por DNS y validación de bytes. |
| SteamGridDB en Android autónomo | Sí (clave local excluida de backups) | Sí (usa la del servidor) | Sí | No | La clave del móvil solo va a `steamgriddb.com`. |
| Identidad canónica (`gameUuid`, externalIds, plataformas) | Sí | Sí | Sí | Mapeo por Steam ID/clave | `appId` negativo sintético queda como handle de migración; enlace Steam es un overlay opcional. |
| Importar RetroArch `.lpl`, LaunchBox XML, Playnite rico | Sí (o en servidor) | En servidor (recomendado) | Sí | No | Vista previa y confirmación; multi-disco unido; rutas de ROM nunca guardadas ni enviadas; XML sin entidades externas. |
| Relacionados y sagas sin Steam (IGDB/Wikidata) | Si hay credenciales o fuentes disponibles | Sí (servidor consulta fuentes) | Sí | No | Con IGDB si hay Twitch Client ID/Secret; Wikidata/Wikipedia como fallback; juegos sin Steam ya no quedan fuera. |
| Recap anual multimedia compartible | Sí (PNG local) | Sí (PNG local del dispositivo) | Sí (SVG y PNG por Canvas local) | No | Vista previa obligatoria; sin notas; ocultos excluidos por defecto; nada se sube para generar la imagen. |
| Traducción individual de una reseña | Si hay IA configurada | Sí (proxy del servidor) | Sí | No | Ollama/local por clic explícito; OpenRouter solo si la fuente está autorizada. Caché solo en memoria, jamás en disco. |
| Aviso de cierre al terminar (nota + mini reseña privada) | Sí | Sí (vía outbox) | Sí | No | Guarda en notas privadas/valoración existente; nunca publica en una red social. |
| Ordenar listas arrastrando (`MOVE`) | Sí | Sí (una sola operación, también sin conexión) | Sí | No | Alternativa sin arrastrar: menú del asa en Android (principio, subir, bajar, final) y flechas en Web. |
| Textos ES/EN y estados de las pantallas nuevas | Sí | Sí | Sí | Mensajes CLI ES/EN | `PARITY.md` + tests de strings; cualquier diferencia nueva debe anotarse aquí. |

## Diferencias de plataforma permitidas (cómo se hace, nunca qué se puede hacer)

- Android usa navegación del sistema, Snackbar con deshacer, WorkManager/notificación para sync largo e `ImageView`/Coil para imágenes; Web usa URLs canónicas (`Back` funciona), formularios GET/POST y fragmentos htmx. La **regla de negocio y el resultado guardado** son los mismos.
- Las descargas de Recap se ofrecen como PNG/SVG en Web y PNG en Android (Compartir / Guardar en Fotos); ambas usan el mismo `AnnualRecap` calculado en `core` y el mismo diseño conceptual sin llamadas externas.
- La web no puede seleccionar carpetas ROM en el PC del servidor por seguridad: importa el **archivo exportado** subido por el usuario.

## Checklist antes de dar por terminada una funcionalidad

- [ ] La lógica nueva está en `core` con tests unitarios (incluyendo errores parciales, límites, `CancellationException` propagada y JSON de versiones anteriores).
- [ ] Android (autónomo cuando procede y vinculado) y Web muestran la acción o el estado equivalente, incluyendo offline, error y conflicto.
- [ ] Textos nuevos añadidos a `shared_strings.json` en `en` y `es`, ejecutado `python3 tools/sync-strings.py --write`.
- [ ] Si la API JSON cambia, hay fixture compartido y tests en `core` y `server`; si hay reflexión/recursos nuevos en el servidor, actualizado metadata de GraalVM.
- [ ] `PARITY.md` actualizado con cualquier diferencia real y su motivo.
