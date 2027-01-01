# Guía de OmniShelf

OmniShelf es la evolución de SteamShelf. Los juegos que ya tienes aparecen en la biblioteca multimedia y conservan sus fichas, tiempos, listas, importaciones y valoraciones. La aplicación mantiene el identificador Android `dev.steamshelf`, el servicio de Docker y el volumen de datos existentes.

## Empezar

1. Si ya usas el servidor, actualízalo antes de actualizar la app. Conserva una copia de su volumen de datos. Desde el directorio del proyecto ejecuta `git pull && docker compose pull && docker compose up -d`. La alternativa JVM se compila en tu equipo con `STEAMSHELF_BUILD_TARGET=jvm` en `.env` y `docker compose up -d --build`.
2. En la web, **Inicio** (`/`) pregunta cuánto tiempo tienes esta noche y propone lo que cabe. **Biblioteca** (`/library`) reúne juegos, películas, series, anime y libros. En **Todos los filtros**, el bloque **Juegos** conserva los filtros de ProtonDB, Steam Deck, HowLongToBeat, jugadores, tienda y reseñas de Steam, y solo acota los juegos. Los enlaces antiguos a `/` y `/media` llevan a la página equivalente. En Android, OmniShelf abre directamente **Inicio** una vez configurada la cuenta.
3. En **Explorar** busca, por ejemplo, *Dune* en todas las categorías. Abre el libro de Frank Herbert y la película de 2021 para comparar las opiniones. Guarda cada ficha por separado. Puedes añadir una obra manualmente si falta en el catálogo, aunque esa ficha carecerá del identificador necesario para importar reseñas.
4. En **Biblioteca** filtra por categoría, título, autor y estado. Guarda una página o un porcentaje de lectura, temporada y episodio en una serie, o episodios vistos en un anime. Las notas personales admiten hasta 2.000 caracteres y la puntuación va de 1 a 10 en pasos de 0,5. Los juegos que ya tenías se editan desde **Gestionar juego**.
5. Crea una lista en **Listas**, añade obras desde sus fichas y ordénalas por prioridad. Todas las listas admiten cualquier categoría: las antiguas listas de juegos se convierten en listas normales la primera vez que se abre la nueva versión, y se guarda una copia en `library-cache/lists-before-merge.json`. **Estadísticas** (en Android, **Datos**) reúne el recuento por categoría, las valoraciones y los cambios de seguimiento. El tiempo estimado suma minutos de juego, películas terminadas, páginas y episodios con duración conocida, también los de temporadas anteriores.

### Registrar, diario y copias

- **Un toque desde Inicio**. Las tarjetas de **Esta noche** y **Retoma lo que dejaste** apuntan los episodios vistos, las páginas leídas o que has terminado, y el aviso permite deshacerlo.
- **Fechas y repeticiones**. Al empezar o terminar una obra se guarda la fecha. Puedes corregirla en su ficha. **Volver a leer**, **Volver a ver** y **Volver a jugar** conservan las veces anteriores. Las obras que ya tenías terminadas toman la fecha del historial, si consta.
- **Diario**. En **Estadísticas** verás qué terminaste cada mes y un resumen de cada año.
- **Episodios**. El servidor consulta cuántos episodios tiene cada temporada y cuándo se emite el siguiente. **Próximos episodios** muestra los de las tres semanas siguientes. Una serie en emisión sigue en curso aunque estés al día.
- **Sagas**. Al terminar un volumen, **Sigue tus sagas** propone el siguiente. Puedes descartarlo.
- **Duración**. En la ficha, **Corregir duración** cambia páginas, minutos o episodios, y ese dato ya no se sustituye. Las obras añadidas a mano se pueden editar enteras. En **Ajustes** puedes indicar tus páginas por hora.
- **Notas**. Los juegos también tienen notas privadas y fechas. El buscador de la Biblioteca encuentra texto de tus notas.
- **Vistas**. **Guardar esta vista** conserva los filtros, la búsqueda y el orden de la Biblioteca con un nombre.

### Importar de Goodreads, Letterboxd y MyAnimeList

En **Ajustes → Backup and import** (en Android, **Copia de seguridad e importación**) elige el archivo que descargas de cada servicio: el `.csv` de Goodreads, el `.zip` de Letterboxd o el `.xml.gz` de MyAnimeList. El archivo se lee en tu servidor y a los catálogos solo se les preguntan los títulos. Después ves cuántos se han encontrado, marcas los dudosos y confirmas. Hasta entonces no se guarda nada. Lo que ya tenías conserva tu nota, notas y progreso.

Letterboxd solo da la fecha en que viste una película si la apuntaste en su diario, y Goodreads si rellenaste **Date Read**. Las demás aparecen como terminadas sin fecha. Las listas y estanterías propias no se importan.

### Copia de seguridad

**Download backup** guarda en un archivo tus obras, notas, listas, valoraciones, fechas, estados de juegos y vistas. No incluye la clave de Steam, tokens ni servicios conectados, pero sí tus notas privadas. Al restaurarla puedes añadir lo que falte o sustituir lo que haya. Si sustituyes, el estado anterior queda en `library-cache/before-restore.json`. La hoja de cálculo (CSV) sirve para consultar los datos y no se puede restaurar.

### Sagas y títulos relacionados

En **Explorar** escribe el nombre de una saga, por ejemplo *Nacidos de la bruma*, *trilogía de los tres cuerpos* o *Geralt de Rivia*. Encima de los resultados aparecen sus títulos en orden, aunque ninguno lleve ese nombre. Con **Todo** seleccionado sale una fila por categoría, como los libros y las películas de *Harry Potter*.

Cada ficha muestra debajo del seguimiento hasta tres grupos: la saga, con el título abierto señalado; más obras del mismo autor, director o estudio; y títulos parecidos. En Android, los de un juego que ya tienes están en **Opiniones**. Las obras añadidas a mano y los juegos sin correspondencia en Steam no tienen relacionados.

| Categoría | Saga | Mismo creador | Parecidos |
| --- | --- | --- | --- |
| Libros | Wikidata y, si no la tiene, Open Library | Open Library | Open Library, por temas compartidos y un libro por autor |
| Cine | Wikidata, o la colección de TMDB en las fichas de TMDB | Wikidata o TMDB | Wikipedia o TMDB |
| Series | Wikidata | | Wikipedia y TVmaze, o TMDB |
| Anime | Kitsu, temporadas y obras derivadas | | Recomendaciones de AniList |
| Videojuegos | Wikidata | Steam | Steam |

El orden y los números son los de Wikidata. Una saga puede estar incompleta si falta allí un volumen o su enlace al catálogo. Si una fuente no responde solo desaparece su grupo.

### Idioma de los resultados

En **Explorar** escribe el título que prefieras. Por ejemplo, *El nombre del viento* y *The Name of the Wind* abren ediciones del mismo libro. En libros, películas, series y anime, OmniShelf da prioridad al título que coincide con la búsqueda, incluso si omites las tildes. Si el catálogo solo ofrece otro idioma, se conserva ese resultado. Cuando el título es idéntico en ambos idiomas, la búsqueda puede ser ambigua.

Open Library aporta la portada y el ISBN de la edición cuando los tiene. Para cine y series, TMDB aporta fichas en español e inglés si lo has conectado. También se consultan los títulos alternativos de TVmaze y Kitsu y las correspondencias de Wikipedia y Wikidata. Las portadas y las sinopsis dependen del material disponible y pueden estar en otro idioma. Las opiniones mantienen sus idiomas originales.

Abrir un resultado deja intacta tu biblioteca. Para actualizar una ficha guardada, busca el título en el otro idioma, abre el resultado y pulsa **Guardar** en **Mi seguimiento**. Si comparte el identificador de catálogo, conserva tus listas, notas y progreso. Comprueba el número de página si cambias de edición.

### Cuenta y sincronización

Se conserva la configuración inicial de [SteamShelf](README.md#setup). El servidor usa la cuenta de Steam de su propietario y su clave de la API de Steam. Android puede funcionar de forma autónoma con Steam o vincularse al servidor mediante el token de **Settings → Mobile app & API**. Para vincularlo, elige **OmniShelf server** en el acceso inicial o en los ajustes. Las búsquedas públicas no requieren vincular otras cuentas personales.

Al pasar de modo autónomo al servidor de la misma cuenta se mezclan las listas por nombre y se conservan las entradas del servidor en caso de conflicto. Si tu servidor es antiguo y tienes obras en el móvil, la app bloquea la migración hasta que lo actualices. En modo vinculado, Android guarda una copia para usarla sin conexión. Los cambios en obras, listas, estados y notas de juegos se quedan en el móvil y se envían cuando el servidor vuelve a responder. Si la misma obra cambió en los dos sitios, **Inicio** te pregunta qué versión conservar. Actualiza primero el servidor y después la app.

Los datos multimedia residen en `library-cache/media.json` dentro del directorio de datos de cada instalación. El servidor usa `/data` en Docker. Las escrituras sustituyen el archivo de forma atómica. Se conservan hasta 5.000 fichas añadidas, 100 listas y los últimos 2.000 cambios de seguimiento. Quitar una obra la retira también de las listas y conserva su historial. **Cerrar la sesión borra los datos de esa instalación**: descarga antes una copia. Desconectar un teléfono no borra el catálogo del servidor. Protege las copias del volumen porque también contienen claves y notas personales.

## Qué se importa

Se consulta una muestra de opiniones al abrir cada ficha. Las notas de comunidad y crítica se muestran por separado con su fuente, escala, fecha y votos cuando están disponibles. Los enlaces permiten consultar el original.

Steam y TMDB consultan **español e inglés a la vez**. Si falla un idioma se conservan los resultados del otro. El orden **Destacadas** alterna fuentes e idiomas y el filtro **Idioma** muestra cuántas opiniones hay de cada uno. Las fuentes que no indican el idioma pueden aparecer como **Sin identificar**. Los filtros se aplican a la muestra cargada y solo ocultan los spoilers identificados por la fuente o detectados en el texto. Una opinión sin nota ni señal positiva o negativa queda fuera de los filtros de valoración.

| Categoría | Fuentes disponibles sin claves adicionales | Opciones del servidor |
| --- | --- | --- |
| Videojuegos | Steam, reseñas en español e inglés y horas jugadas cuando constan | IGDB, notas de usuarios y crítica |
| Cine | Wikipedia en español e inglés y datos de Wikidata, incluidas puntuaciones históricas con fecha cuando constan | TMDB, Trakt y MDBList |
| Series | TVmaze, ficha, duración y nota de la comunidad | TMDB, Trakt y MDBList |
| Anime | Kitsu, ficha, puntuación y reacciones | MDBList si hay correspondencia con MyAnimeList |
| Libros | Open Library, autor, edición, extensión aproximada y valoraciones | Hardcover, reseñas y nota si coincide el ISBN |

Las puntuaciones históricas de Wikidata pueden diferir de las actuales. En una obra sin correspondencia fiable o sin reseñas disponibles se muestran las fuentes que sí respondieron. Los accesos a FilmAffinity, Letterboxd, Goodreads, Hardcover, MyAnimeList, AniList, OpenCritic y otros sitios llevan a sus páginas externas. No se replica el contenido entero de esos sitios. Tampoco se importa automáticamente el historial personal de servicios de streaming.

### Portadas y lectura sin conexión

Al añadir una obra, OmniShelf descarga su portada en segundo plano. Si ya la viste en **Explorar**, se conserva el mismo archivo. Las fichas anteriores se completan automáticamente al abrir la aplicación o iniciar el servidor. El fondo de la ficha y la miniatura usan la misma imagen. Si el proveedor cambia la dirección de la portada, OmniShelf usa una copia nueva al guardar esa dirección.

El servidor y Android guardan sus copias en `library-cache/artwork`. Un móvil vinculado pide cada imagen al servidor y la conserva para abrirla sin conexión. En modo autónomo la descarga del catálogo. La web utiliza la copia del servidor y el navegador puede reutilizarla durante 30 días. Las descargas de imágenes se limitan a 4 MiB por archivo y se reintentan al volver a solicitarlas pasado un minuto si fallan.

Las portadas de las obras guardadas se conservan aparte del límite de 128 MiB por instalación para búsquedas, imágenes de juegos importados y portadas de obras retiradas. Estas se descargan cuando se muestran por primera vez y se eliminan por orden de uso al necesitar espacio. **Borrar caché** vuelve a descargar las portadas guardadas. **Cerrar sesión** borra las copias de esa instalación.

### Datos y opiniones

La ficha muestra primero los datos guardados. Las opiniones pendientes se cargan por separado y el texto de las reseñas externas queda fuera del almacenamiento persistente. El servidor mantiene hasta 48 consultas en memoria. Las búsquedas duran cinco minutos, las opiniones de juegos diez minutos y las demás hasta una hora. Si un libro guardado no tiene descripción, la ficha la pide a Open Library junto con las opiniones, primero la de su edición y después la de la obra, y la recuerda un día. Las sagas y los títulos relacionados se cargan aparte y duran doce horas. Los fallos parciales se vuelven a intentar tras 30 segundos, o cinco minutos en los relacionados. Los proveedores reciben las consultas o identificadores necesarios.

En disco se conservan hasta 512 registros públicos de Open Library y Wikidata durante 24 horas en `library-cache/catalog-facts.json`. Incluyen puntuaciones, duración e identificador de IMDb cuando están disponibles. Si la búsqueda de un libro ya incluye su nota, la ficha la reutiliza. Al volver a una vista, Android comprueba la revisión de la biblioteca multimedia y solo descarga sus datos si ha cambiado.

## Configuración opcional

### IA y opiniones desde la web o Android

En la web abre **Ajustes → IA y opiniones** (`/settings/integrations`). En Android vincula primero la aplicación a tu servidor y abre **Ajustes → IA y opiniones → Gestionar conexiones**. Utiliza HTTPS para conectarte al servidor desde otro dispositivo. También puedes entrar desde una ficha sin comentarios. Cada servicio es independiente.

- **Reseñas en películas y series**. Copia el **API Read Access Token** de [TMDB](https://www.themoviedb.org/settings/api) en el campo de lectura. El formulario necesita el token largo de lectura, que es distinto de la clave v3. Pulsa **Comprobar y guardar** y vuelve a la ficha. Para añadir comentarios de [Trakt](https://trakt.tv/oauth/applications) basta con el **Client ID** de tu aplicación. Puedes utilizar cualquiera de los dos servicios o ambos.
- **Un ejemplo con Severance**. TVmaze aporta la ficha y la nota. OmniShelf usa el identificador de IMDb guardado para consultar la misma serie en las fuentes que conectes, sin perder tu episodio ni tus listas. La disponibilidad de reseñas depende de la obra y del proveedor. Si hay un identificador de IMDb y faltan opiniones, **Leer opiniones en IMDb** abre directamente su página externa.
- **IA gratuita**. Crea una [clave de OpenRouter](https://openrouter.ai/settings/keys), pégala en **OpenRouter** y pulsa **Comprobar y guardar**. La comprobación valida la clave sin solicitar una generación. Las peticiones usan únicamente [`openrouter/free`](https://openrouter.ai/docs/guides/routing/routers/free-router), sujeto a [cuotas](https://openrouter.ai/docs/api_reference/limits) y disponibilidad. La IA recomienda obras y resume opiniones ya importadas. Para autorizar resúmenes selecciona las fuentes en **Análisis de opiniones** y pulsa **Guardar permisos**. Al solicitar un resumen, la muestra combina idiomas disponibles y el asistente responde en español.

El servidor verifica cada credencial antes de sustituir la anterior. Los cambios se aplican al guardar, sin reiniciar. Puedes comprobar su estado, sustituirla o eliminarla desde ambos dispositivos. El servidor guarda las credenciales de este formulario cifradas con AES-GCM en `server.preferences_pb` y la clave de cifrado en `integrations.key`. Protege ambos archivos y las copias del volumen. Al cerrar la sesión de propietario en el servidor se elimina la configuración guardada desde la interfaz.

Si el modelo gratuito tarda demasiado, devuelve una respuesta vacía o agota los tokens antes de terminar, OmniShelf puede repetir la consulta una vez. También lo intenta de nuevo ante fallos temporales del proveedor. El segundo intento puede consumir cuota y comparte los 85 segundos de espera con el primero. Los errores de credenciales y de cuota no generan otro intento.

Si existe otra configuración en el entorno, los datos introducidos en la interfaz tienen prioridad. Al quitar una clave vuelve a aplicarse el valor del entorno para ese servicio. OpenRouter tiene su propia selección de fuentes para resúmenes, vacía por defecto. Los permisos del modelo configurado en el servidor se gestionan por separado.

### Variables del servidor

Añade al archivo local `.env` únicamente las variables que necesites. Docker Compose ya las pasa al servidor. Recrea el contenedor tras cambiarlo. En una ejecución JVM sin Docker, exporta las variables en el entorno del proceso. Las claves de estas integraciones permanecen en el servidor.

| Variable | Qué habilita |
| --- | --- |
| `OMNISHELF_TMDB_TOKEN` | [TMDB](https://developer.themoviedb.org/docs/getting-started), token de lectura de la API sin el prefijo Bearer. Activa búsqueda, detalles y reseñas en español e inglés. |
| `OMNISHELF_TRAKT_CLIENT_ID` | [Trakt](https://trakt.tv/oauth/applications), notas y comentarios de películas y series identificadas por TMDB o IMDb. |
| `OMNISHELF_MDBLIST_KEY` | [MDBList](https://docs.mdblist.com/docs/api_usage), puntuaciones agregadas y extractos enlazados según disponibilidad y plan. |
| `OMNISHELF_HARDCOVER_TOKEN` | [Hardcover](https://hardcover.app/account/api), valoraciones y reseñas por ISBN-13. También puede conectarse desde **IA y opiniones**. |
| `OMNISHELF_TWITCH_ID`, `OMNISHELF_TWITCH_SECRET` | [IGDB](https://api-docs.igdb.com/), credenciales de aplicación Twitch. Solo funciona cuando se identifica el juego a través de su ID de Steam. |

El uso de cada fuente está sujeto a sus condiciones. Los textos abreviados de [TVmaze](https://www.tvmaze.com/api) y [Wikipedia](https://es.wikipedia.org/) se atribuyen en las fichas y están sujetos a sus licencias [CC BY-SA](https://creativecommons.org/licenses/by-sa/4.0/). [Wikidata](https://www.wikidata.org/wiki/Wikidata:Licensing) aporta datos estructurados. Las recomendaciones de anime proceden de [AniList](https://anilist.co/). Data via [MDBList](https://mdblist.com/). This product uses the TMDB API but is not endorsed or certified by TMDB.

## Elegir qué ver, leer o jugar

En **Inicio**, prueba «Quiero ver ciencia ficción en dos horas». Las recomendaciones locales combinan el estado, los géneros, tus valoraciones y las obras terminadas de todas las categorías. La afinidad es una estimación que se explica en la tarjeta. **Descubrir** busca obras de ese tema fuera de tu biblioteca.

El filtro de duración necesita una duración conocida. «Con buenas críticas» exige una nota de crítica guardada de al menos el 75 % de su escala. «Bien valorada» aplica el umbral a la comunidad. El buscador local interpreta un conjunto limitado de expresiones. No puede verificar, por ejemplo, si el final de una serie es cerrado.

### Asistente opcional

Por defecto la aplicación no llama a ningún modelo. Puedes activar OpenRouter desde los ajustes o configurar otro servicio compatible con Chat Completions. Este ejemplo es para un servidor JVM que se ejecuta en el mismo equipo que Ollama con el modelo indicado.

```dotenv
OMNISHELF_AI_URL=http://127.0.0.1:11434/v1/chat/completions
OMNISHELF_AI_MODEL=nemotron-3.5-bolt:e4b
OMNISHELF_AI_REASONING=none
OMNISHELF_AI_SOURCES=
```

Desde Docker, `127.0.0.1` apunta al propio contenedor. Utiliza una dirección privada accesible desde el servidor. Si tu servicio requiere autenticación, indica `OMNISHELF_AI_KEY`. Omite `OMNISHELF_AI_REASONING` si el modelo no acepta ese parámetro.

- **Consultar a la IA** envía la petición, tus temas favoritos y datos descriptivos de hasta 16 candidatos de tu biblioteca. No incluye tus notas privadas.
- **Analizar opiniones con IA** solo aparece si hay reseñas de fuentes habilitadas expresamente. Deja `OMNISHELF_AI_SOURCES` vacío hasta comprobar los permisos de uso. Admite los nombres `steam`, `kitsu`, `tmdb`, `trakt` y `hardcover` separados por comas. Al pulsar el botón se envían el título, los temas favoritos y hasta 18 extractos de 850 caracteres sin marca de spoiler. Se numeran las opiniones para poder comprobar las referencias del resumen. El modelo puede equivocarse.

## Verificación

Las rutas de Android requieren el mismo token del servidor que la biblioteca de juegos. `GET /api/v1/media` devuelve la biblioteca multimedia, `POST /api/v1/media/change` aplica una edición con su revisión y `POST /api/v1/media/lookup` consulta las fuentes. `GET /api/v1/integrations` devuelve el estado y la revisión, sin credenciales. `POST /api/v1/integrations` requiere la revisión actual para cambiar una conexión o los permisos de análisis.

```bash
./gradlew :core:test :server:test :app:assembleDebug :app:lintDebug
docker compose config --quiet
# Comprobación opcional contra los catálogos públicos
OMNISHELF_LIVE_TEST=1 ./gradlew :core:test --rerun --tests '*MediaTest'
# Prueba opcional de Ollama local con datos sintéticos
OMNISHELF_TEST_MODEL=nemotron-3.5-bolt:e4b ./gradlew :core:test --rerun --tests '*MediaTest'
```
