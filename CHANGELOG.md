# Historial de cambios

Notas de cada versión publicada del launcher, de la más reciente a la más antigua. La 0.5.0 es
la primera versión pública.

Cada versión publicada en GitHub Releases usa como notas su sección de este archivo.

## 0.5.20 — 2027-01-01

Versión Android: `versionCode 81`, `versionName 0.5.20`.

- Combustible: depósito de 52 L (se daba por 42) y aforador recalibrado con los llenados conocidos.
  La calibración guardada se adapta sola al actualizar.
- Combustible: los litros que quedan se calculan restando al último lleno lo que inyecta el motor, con
  el contador que envía el coche (SW-CAN `0x130`). La escala se ajusta en cada lleno y el aforador solo
  corrige una diferencia clara y mantenida. Ajustes muestra lo gastado desde el lleno.
- Aforador: curva nueva a medio depósito, donde marcaba unos 7 L de menos. Aprende de cada depósito.
- Consumo instantáneo y medio: salen del contador de inyección, sin necesidad del ELM327. Al soltar el
  gas el instantáneo baja casi a cero.
- Trayectos: litros y coste de cada uno, y del actual en el panel, con el precio del último repostaje.
- Autonomía: mezcla el consumo medido entre llenos con el de los últimos 100 km, que pesa más cuanto
  más se circula. Hasta conocer dos llenos, la media
  aprendida incluye el ralentí, reparte el peso entre los últimos 100 km y no se reinicia al repostar.
- Repostajes: se detectan también si se hicieron con el contacto quitado, al minuto de arrancar.
- Repostajes: los litros se calculan con el importe y el precio, y el último se puede corregir.
- Música al arrancar: ya no se intenta con el contacto quitado, cuando la ROM reinicia el launcher;
  espera a que vuelva. Insiste durante un minuto y devuelve el panel al navegador a los 20 s.
- Música: si Android no conecta el acceso a notificaciones tras un arranque en frío, las sesiones se
  leen directamente, así que el botón de play y el arranque funcionan, y se intenta reconectar.
- Actualización automática: el diálogo de instalación no se abre con el contacto quitado.
- Registro: estado de la app de música en cada intento y motivo de los fallos al consultar túneles.
- Motor: aviso si no mantiene la temperatura en marcha (posible termostato abierto) y si alcanza
  110 °C; este último suena al aparecer y cada 30 s mientras dure.
- Coche 3D: más fluido, con un objetivo de 30 imágenes por segundo en lugar de 12. En marcha se
  reutiliza la imagen del coche y solo se dibuja lo que se mueve; con el intermitente puesto en
  parado solo se dibuja al cambiar la luz.
- Cambio de carril: se reconoce también por el desplazamiento lateral del coche, medido con la
  diferencia de velocidad entre las ruedas traseras, más precisa que el volante en carretera.
- Límite de velocidad: en autovía se descargan 2 km por delante y se conservan los tramos ya
  recibidos, para que la señal no se quede con el límite del tramo anterior.

## 0.5.19 — 2026-12-27

Versión Android: `versionCode 80`, `versionName 0.5.19`.

- Conducción inglesa: ajuste nuevo en Pantalla que pone el navegador a la izquierda y el panel del
  launcher a la derecha, con sus elementos espejados en posición.
- Música: al dar el contacto, la reproducción arranca aunque la ROM haya matado el launcher y el
  aviso de contacto se pierda. Si la app tiene sesión pero ignora el play, se abre en el panel,
  empieza a sonar y vuelve la app que estaba. El botón de play del launcher hace lo mismo.
- Música: si la app que sonaba se cierra sola en marcha, se intenta reanudar sin abrirla en el panel.
- Objetos, personas y semáforos: el ajuste enciende también la visión local, sin la que no hacía
  nada, y la vista del coche cambia al activarlo.
- Vista de presión de neumáticos: la actividad y la ventana flotante ya no se disputan la cámara 3D.
- Límite de velocidad: a velocidad de autovía ya no se toma el de una calle paralela.
- Temperatura exterior: se lee de la sonda del coche (HS-CAN `0x381`, 10 bits). La trama anterior,
  `0x445`, daba siempre 21 °C. Se descarta el calor acumulado con el coche parado.
- Túneles: al perder el GPS dentro de uno, el límite y los carriles continúan siguiendo su trazado
  en OpenStreetMap con la velocidad del coche, hasta recuperar la posición a la salida.

## 0.5.18 — 2026-12-20

Versión Android: `versionCode 79`, `versionName 0.5.18`.

- Control de crucero: cuando está regulando, aparece su testigo encima del redondel de la marcha.
  También figura en Ajustes y en el informe. Señal confirmada con la captura del 19-12
  (SW-CAN `0x145`, byte 5, bit `0x02`).
- Música al arrancar: un aviso del Bluetooth de la radio sin canción («unknow») ya no cambia la
  fuente elegida. La orden de reproducir llega también a una app que la ROM haya detenido y, si aun
  así no arranca, se abre en el panel, empieza a sonar y vuelve la app que estaba.
- Límite de velocidad: un ramal sin límite en OpenStreetMap ya no recupera el de la autovía, y desde
  una autovía no se salta a una calle cercana con la que no conecta.
- Combustible: el aforador ya no se descarta cuando baja el consumo medio reciente; solo si marca
  menos de lo posible gastando 15 L/100 km desde el último ancla, con 3 L de margen.
- Diagnóstico: el registro guarda cuándo se da y se quita el contacto.

## 0.5.17 — 2026-12-19

Versión Android: `versionCode 78`, `versionName 0.5.17`.

- Indicador de marcha: el redondel de la escena muestra la marcha en grande (1-5, R o N) en
  lugar del esquema en H, que apenas se distinguía. N solo aparece con el motor en marcha, el
  coche parado y el embrague suelto; si no se puede saber la marcha, muestra «-».
- Coche 3D en marcha: con la detección de coches desactivada, la cámara mira menos por delante
  y el coche sube en la imagen hasta verse entero sobre los puntos del carrusel. Con la detección
  activa se mantiene el encuadre que deja carretera libre para el tráfico. Depende del ajuste,
  no de la velocidad, para que el encuadre no salte a 10 km/h.
- Combustible: el aforador ya no se da por averiado cuando se separa poco a poco de la estimación
  por kilómetros. Una foto del cuadro confirmó la lectura del aforador (`0x9E` con la aguja en 1/2
  a 171 580 km), mientras la estimación por distancia sumaba 4,9 L de más porque la media
  aprendida no incluye el ralentí. Ahora solo se descarta el aforador si cae más de 3 L o del 40 %
  de lo consumido desde el último ancla, lo que sea mayor.
- Menos CPU con el GMLAN-USB: la definición de cada trama CAN (unas 700 por segundo) se busca en
  una tabla por bus sin crear objetos, y el paso a hexadecimal del detector de averías y de la
  captura CAN ya no usa `String.format` byte a byte.

## 0.5.16 — 2026-12-15

Versión Android: `versionCode 77`, `versionName 0.5.16`.

- Cambio de carril: un cambio hecho justo al salir de una rotonda ya se cuenta. Antes se
  descartaba como giro porque el volante aún se estaba enderezando; ahora la referencia de
  línea recta se toma cuando el volante vuelve al centro.
- Cambio de carril en curva: se descuenta el giro de volante que pide la curva según
  OpenStreetMap. Así, un cambio hacia el exterior de la curva ya no se confunde con un giro.
  No se aplica en rotondas ni en curvas de menos de 120 m de radio.
- Música al arrancar: nuevo interruptor en Ajustes › Aplicaciones que da al play a la app de
  música activa, o a la predeterminada, al arrancar el coche. Si ya suena algo, no hace nada; la
  radio de fábrica queda fuera porque la ROM ya la reanuda sola.
- Arranque más rápido: la APK incluye un Baseline Profile del launcher. Android compila por
  adelantado el código del arranque y del panel en lugar de interpretarlo las primeras veces.

## 0.5.15 — 2026-12-08

Versión Android: `versionCode 76`, `versionName 0.5.15`.

- Fluidez en la TS10: con Waze, música y la dashcam grabando, la 0.5.14 dejaba el coche 3D a
  3-12 fps, con huecos de hasta 1,2 s, y YOLO a una detección por segundo. Esta versión
  recorta lo que este hardware no puede mover con fluidez.
- Visión local apagada por defecto, también en las instalaciones existentes (una sola vez).
  Mientras está apagada no se captura imagen de la dashcam.
- Fuera las líneas de carril por cámara (confianza máxima de 0,28) y los candidatos a señal de
  velocidad sin lectura del número. El carril sale de intermitentes, volante y OSM; el límite,
  de OSM.
- Detección de objetos opcional: arranca 30 s después del launcher, solo trabaja desde 10 km/h
  y en el 3D muestra únicamente el vehículo de delante, con su aviso rojo orientativo.
- Coche 3D más ligero: modelo de 129k a 81k triángulos sin cambio visible, sin MSAA y con un
  tope de 12 fps y del 40 % de la GPU para dejar sitio a Waze.
- OSM: si un servidor Overpass responde con un aviso en XML en vez de datos, se usa la API
  oficial de OpenStreetMap como respaldo en lugar de quedarse sin límite de velocidad.

## 0.5.14 — 2026-12-07

Versión Android: `versionCode 75`, `versionName 0.5.14`.

- Tráfico en el coche 3D: los vehículos detectados por la cámara dejan de ser bloques y pasan a
  ser siluetas de turismo, camión o autobús, moto y peatón. Los pilotos ya no parpadean contra
  la carrocería.
- La cámara de la vista de carretera mira más adelante y algo más rasante: el coche queda más
  abajo y hay más espacio para el tráfico.
- Distancia más fiable: se combinan la fila donde el vehículo toca el suelo y el ancho de su
  silueta, y se usa el horizonte calibrado por Grabadora HD cuando existe. El informe incluye
  `Distance samples` para calibrar la cámara con datos reales.
- Cada vehículo se coloca en su carril según las líneas detectadas por la cámara, también en
  curva.
- Movimiento continuo: entre detecciones los vehículos siguen avanzando a su velocidad medida y,
  si la cámara los pierde un instante, se mantienen hasta 2 s en vez de parpadear.
- Los vehículos parados (aparcados o en el arcén) se dibujan apagados y, fuera de la calzada,
  en el arcén. Los que vienen de frente se dibujan girados, con los faros encendidos, y pueden
  ocupar el carril contrario.
- Aviso de colisión propio: un vehículo del carril propio al que se alcanzaría en menos de 2 s
  se pone en rojo, sin depender de los avisos de Grabadora HD.
- Palanca en H: en punto muerto no se ilumina nada; solo la marcha estimada.
- Resumen de Telegram: muestra el combustible gastado en el trayecto y el consumo medio, con el
  porcentaje medido si faltó el caudal en parte del recorrido. **Hay que actualizar `Code.gs`
  en Apps Script** y publicarlo como nueva versión de la implementación existente.
- Waze se abre siempre a todo el alto del panel, la opción que mejor ha funcionado en la radio.
  Se retira el selector de prueba «Ventana de Waze» de Ajustes › Avanzado.

## 0.5.13 — 2026-12-05

Versión Android: `versionCode 74`, `versionName 0.5.13`.

- Ajustes › Pantalla: el círculo arcoíris ya no cierra el launcher al abrir la paleta de color
  desde la ventana superpuesta (pendiente de probar en la radio).
- Coche 3D: con el maletero abierto, abrir otra puerta ya no hace que la cámara amague un giro.
  El CAN Box QF no informa del maletero y su paquete de puertas lo daba por cerrado un instante;
  ahora, si el ESP32 lee las puertas por SW-CAN, sus datos mandan (pendiente de probar en el coche).
- Luces: el mando giratorio se lee por SW-CAN `0x305` (apagado, posición, cruce y AUTO). Con solo
  las de posición, el coche 3D ya no dibuja el haz de cruce.
- Los botones SPORT y ESP se reconocen también con las luces encendidas.
- Indicador de marcha en la escena de carretera: una palanca en H de 5 marchas, abajo a la
  derecha, resalta la marcha estimada; con embrague, parado o relación dudosa queda en punto
  muerto. El estimador pasa de 6 a 5 marchas, las de la caja del Astra H.
- La próxima señal de OSM va debajo del límite de velocidad, en la misma columna que el volante,
  en vez de a su derecha.

## 0.5.12 — 2026-11-29

Versión Android: `versionCode 73`, `versionName 0.5.12`.

- Botones del volante en Spotify: la corrección de su sentido necesita el acceso a notificaciones
  y Android lo concede por nombre de servicio. Ese nombre cambió en la 0.5.0, causa probable de
  que volvieran a ir al revés (pendiente de confirmar en la radio). **Hay que volver a activar el
  acceso una vez**: si falta y no hay título que mostrar, el panel multimedia muestra «Permitir
  acceso a la música», que abre la pantalla de Android. También está, con su estado, en
  Ajustes › Aplicaciones. Con el permiso dado, el launcher pide a Android que reconecte el servicio.
- El informe de diagnóstico incluye el estado de ese servicio y las últimas teclas del volante.
- Luces del coche 3D más realistas: la luz de cruce (con corte asimétrico), carretera y
  antiniebla se calcula sobre el asfalto desde cada faro. El haz en el aire es tenue y sin bordes
  duros, y los faros deslumbran vistos de frente.
- Las señales de OSM ya no van atrasadas: frente a Waze, la distancia a una rotonda iba 10–20 m
  por detrás. Se compensan el retraso del GPS, la distancia de la antena al morro y que OSM marca
  el centro del paso o del anillo de la rotonda (valores estimados, por ajustar en carretera).
- La distancia a la señal sigue bajando con la velocidad del coche entre posiciones del GPS, llega
  hasta 5 m y la señal desaparece al alcanzarla; en las rotondas pasa a la azul.
- Al detenerse se conserva el rumbo: la señal de rotonda podía desaparecer al parar.
- Ajustes: el tipo de combustible y los selectores con cuatro opciones o más son desplegables.

## 0.5.11 — 2026-11-28

Versión Android: `versionCode 72`, `versionName 0.5.11`.

- La rotonda se anuncia antes de llegar: el launcher recorre la vía de OSM por delante del coche
  (y las que la continúan) y muestra la señal de peligro de rotonda desde 250 m, con la distancia
  debajo. Dentro de la rotonda sigue la señal azul.
- Más señales de OSM con su distancia: STOP, ceda el paso, semáforos, paso a nivel, mini-rotondas,
  pasos de peatones marcados y resaltos. Solo las que se aplican al sentido de marcha; el ceda de
  la entrada a una rotonda no tapa la señal de la rotonda.
- Radares fijos solo en países donde avisar de ellos está permitido (España, Portugal, Italia,
  Países Bajos, Polonia, Reino Unido e Irlanda). El país sale de la misma consulta a OSM; si es
  otro o aún no se conoce, no se muestran. La caché de OSM se vuelve a descargar una vez.
- Cambio de carril más fiable en ciudad: se calcula el giro del coche con el volante y la
  velocidad para no confundir rotondas y salidas con un cambio de carril, el umbral de volante se
  adapta a la velocidad (ahora desde 10 km/h) y se aprende el desvío del sensor en recta.
- Consumo medio por viaje en Viajes, calculado solo con el tramo de caudal de combustible conocido.
  En el detalle de un viaje, la flecha de la cabecera vuelve primero al historial y el botón
  «volver» es más grande.
- El tema automático pasa a oscuro en cuanto se encienden las luces del coche (CAN), sin esperar al
  modo noche del sistema; ya no depende de la hora.
- Con las luces encendidas (MS 0x450) el coche 3D muestra el haz de cruce.
- La temperatura del aceite indica «No disponible en la ECU» si la ECU no admite el PID 5C.
- La ventana de Waze usa por defecto el alto completo.

## 0.5.10 — 2026-11-28

Versión Android: `versionCode 71`, `versionName 0.5.10`.

- OSM más estable en la misma vía: la señal de velocidad y los carriles ya no desaparecen unos
  segundos en enlaces o vías paralelas. Seguir la misma carretera pesa más al elegir la vía, un
  salto a otra carretera solo se acepta si dura 3 segundos, el límite se conserva hasta un minuto
  en tramos (o rotondas) que no lo tienen y se mantienen los carriles reales si el tramo nuevo
  solo los estima.
- La posición de carril ya no vuelve al carril derecho cuando OSM pierde los carriles un momento:
  menos carriles solo se aplican si se mantienen 10 segundos. Antes un cambio real a la derecha
  se rechazaba después de esa pérdida.
- El cambio de carril se anima: la carretera se desliza al carril nuevo en 1,8 segundos, en 3D y
  en 2D, en vez de saltar.
- Los vehículos detectados se colocan en los carriles de la vía, centrados en su carril, sin
  solaparse; se descartan los que quedan fuera de la calzada y las pistas duplicadas del mismo
  coche.
- En una rotonda aparece su señal azul junto al límite de velocidad.
- Instalación de actualizaciones más robusta sin root: se descartan sesiones anteriores sin
  terminar, la pantalla de confirmación se abre en una tarea limpia, cada paso queda en el log y,
  si Android no responde en 20 segundos, se avisa para volver a pulsar instalar.
- Las imágenes de detecciones (recortes de señales y semáforos en `Pictures/AstraVision`) ya no se
  guardan por defecto: se activan en Ajustes › Avanzado solo para reunir datos de reconocimiento.
  Al arrancar se borran las de más de 14 días y nunca quedan más de 400; también se pueden borrar
  todas desde el mismo apartado.
- Prueba de la ventana de Waze en Ajustes › Avanzado: actual, alto completo, más ancha (5 % más
  hacia la izquierda) o ambas. Si Waze está en el panel se aplica al momento sin reiniciarlo, y el
  log registra la elegida.

## 0.5.9 — 2026-11-28

Versión Android: `versionCode 70`, `versionName 0.5.9`.

- Al pararse, la vista ya no pasa enseguida a «coche parado»: espera 10 segundos (30 si la cámara
  ve un semáforo en rojo), así que un stop o un paso de cebra no gira el coche para volver a
  girarlo segundos después. Con el freno de mano o una puerta, el capó o el maletero abiertos
  cambia al momento. Vale para el coche 3D, la escena 2D y el límite de velocidad.
- Unidades y formatos en Ajustes › Pantalla: velocidad en km/h o mph, temperatura en °C o °F,
  hora automática, 12 h (AM/PM) o 24 h, y fecha automática, española, inglesa o americana. Con
  mph todo pasa a imperial: distancias, autonomía y cuentakilómetros en millas y consumo en mpg.
- La fecha del panel muestra el día de la semana y el número («Viernes 27»).
- Ajustes con estilo Tesla: las opciones son controles segmentados, todos los botones comparten
  el mismo aspecto y las listas largas (idioma, formato de fecha) se eligen en un desplegable.
- Color del coche 3D con círculos de color y una paleta para elegir cualquier tono.
- Nuevo color del suelo 3D: suelo de estudio, negro, gris, cinco colores o la paleta.
- Escena 3D tipo sala de exposición: el coche está sobre un disco con reflejo nítido, delante
  de una pared de estudio que se funde con el panel, y con una sombra de contacto más definida.
  Faros, haces y luces sobre el suelo se ven mucho más al encenderlos.
- Rendimiento: el coche 3D ya no ocupa la GPU sin pausa. Limita su uso al 60 % (en la TS10, unos
  11 fps al circular) y, al abrir una app en el panel derecho, baja a 4 fps durante 6 segundos
  para que arranque antes. Corrige que Spotify o la radio tardaran en aparecer y que la barra
  superior de QF se quedara en blanco.
- La señal de límite de velocidad ya no lleva poste.
- Nuevos idiomas: neerlandés y polaco. Se eligen en Ajustes › Pantalla › Idioma o se activan solos
  si Android está en uno de ellos; se guardan por perfil de conductor como los demás.

## 0.5.8 — 2026-11-25

Versión Android: `versionCode 69`, `versionName 0.5.8`.

- El coche 3D muestra los vehículos, motos y peatones que detecta la cámara, sobre la carretera
  y en su carril: rojos los de tu carril y azules los demás. Se mueven suavemente entre
  detecciones y aparecen y desaparecen con un fundido. Antes solo los veía la escena 2D.
- El coche 3D ya no copia cada fotograma desde la GPU: se dibuja en un búfer que la pantalla
  muestra directamente. La copia costaba unos 49 ms por fotograma en la radio. Si el sistema no
  lo admite, vuelve solo al método anterior; el informe indica cuál usa (`Frame output`).
- Los intermitentes de la pantalla (flechas de la barra superior y coche 3D) siguen a los reales:
  se sincronizan con la trama SW-CAN `0x260` que la centralita envía en cada destello, con 380 ms
  encendidos y 300 ms apagados. Antes parpadeaban con un temporizador propio de 900 ms.
- El indicador del freno de mano ya no parpadea con el coche parado. La caja CAN de la ROM envía
  en este coche paquetes vacíos que lo apagaban; ahora, mientras el GMLAN-USB da el dato, esos
  paquetes no pisan el freno de mano, los intermitentes ni las luces.
- Nueva detección de cambio de carril: el intermitente abre la ventana y la confirma la forma del
  giro de volante (hacia el lado indicado y contravolanteo) o la cámara (cruce de línea). OSM
  limita el carril a los que tiene la vía y los giros en cruces se descartan. Funciona también con
  el panel oculto. Cada intento queda en el informe como `LANE_CHANGE` para afinarlo.
- Botón GRABAR en Log y diagnóstico: graba la pantalla completa sin sonido en
  `Movies/AstraLauncher`, en H.265 si la radio lo admite (si no, H.264) a 24 fps. Se para desde
  el mismo botón, que muestra el tiempo, o desde la notificación.
- Buscador en Ajustes: escribe, por ejemplo, «log» y aparecen las pantallas que contienen esa
  palabra; al tocar una se abre directamente. No distingue mayúsculas ni acentos.

## 0.5.7 — 2026-11-22

Versión Android: `versionCode 68`, `versionName 0.5.7`.

- El coche 3D anima con cadencia fija: el siguiente fotograma se cuenta desde el inicio del
  anterior y no desde que termina el render, así que gana fluidez cuando el render es lento.
- El informe QF mide el coche 3D en el último minuto: fotogramas, FPS reales, render medio, p95 y
  máximo, y el reparto entre dibujo, copia desde la GPU y conversión a bitmap. Cada animación
  terminada deja una línea `VEHICLE_3D_OFFSCREEN animation` con sus FPS.
- Nueva sección `QF WINDOW POLICY` en el informe: el launcher que la ROM tiene registrado
  (`persist.sys.qf.launcher`) y si coincide con este, el rectángulo freeform forzado
  (`sys.qf.freeform.bound`) y las listas de `/system/config` que deciden qué apps admiten ventana
  y cuáles se restauran al despertar.

## 0.5.6 — 2026-11-22

Versión Android: `versionCode 67`, `versionName 0.5.6`.

- Waze vuelve a su hueco del panel derecho cuando queda a pantalla completa. Sin root no se puede
  cambiar el modo de una tarea ajena, así que el launcher cierra esa tarea de Waze y la abre de
  nuevo en ventana libre, como al cerrarlo y abrirlo a mano. Lo hace al abrir Waze y cuando la ROM
  lo pasa a pantalla completa después, como máximo una vez por minuto. El informe QF indica si las
  actividades de Waze son redimensionables.
- Se retira la referencia manual del cuentakilómetros de Ajustes › OBD: el kilometraje se lee de
  la trama HS-CAN.
- Nuevo botón FRAMEWORK en Diagnóstico: copia en un ZIP, en el USB u otra ubicación elegida, el
  framework y las aplicaciones del sistema legibles sin root, para analizar la ROM en el PC. El
  botón muestra el porcentaje, Diagnóstico indica los MB copiados del total y una notificación
  lleva la barra de progreso; al acabar se indica si el ZIP está completo.
- Tras actualizar el GMLAN-USB por OTA, el launcher reabre el USB y comprueba la versión que está
  en marcha. Antes seguía mostrando la versión anterior hasta apagar la radio.

## 0.5.4 — 2026-11-21

Versión Android: `versionCode 65`, `versionName 0.5.4`.

- Las ventanas de meteorología, Aplicaciones, Teléfono, cambio de conductor y fuentes multimedia
  tienen el mismo tamaño: el máximo, con 16 px de margen a los cuatro lados y esquinas
  redondeadas, para que se vea la aplicación de detrás. Ajustes sigue a pantalla completa.
- El carrusel del panel izquierdo ya no pasa por debajo de los botones de teléfono, micro, mapa,
  aplicaciones y cámara ni de los puntos de página. Parado, el coche 3D llena el hueco bajo los
  botones y se funde con el fondo, sin el recuadro de la escena. Al conducir, en 3D y en 2D, la
  carretera sube por debajo de los botones y se difumina hasta la línea de la fecha.
- El volante dibujado baja a la esquina inferior izquierda de la escena y la temperatura junto al
  icono del tiempo es más grande.
- Las páginas del carrusel van sin card, la de neumáticos con el título arriba como las demás, y
  la línea del climatizador baja un poco.
- Abrir Motor, Interior o Combustible en Ajustes desde otra página del carrusel lleva al coche 3D
  para ver la animación; al cerrar Ajustes se vuelve a la página anterior.
- En la página de neumáticos, una rueda sin datos muestra `--` (antes salía "SIN" cortado).
- En Teléfono, el aviso de conexión Bluetooth ya no queda tapado bajo el título.
- Con tema oscuro, la vista interior (Confort) muestra un atardecer por los cristales en vez de
  negro, para que el salpicadero contraste.
- Ajustes > Neumáticos nombra las ruedas en el idioma elegido (salía siempre en español).
- README: capturas nuevas con el diseño actual, más el coche circulando (3D claro, 3D oscuro y 2D)
  y la apertura de puertas, maletero y capó.

## 0.5.3 — 2026-11-21

Versión Android: `versionCode 64`, `versionName 0.5.3`.

- Las tramas CAN ya no están fijadas en el código: IDs, bits y escalas se leen del perfil de
  vehículo `vehicle_profiles/opel_astra_h_gtc.json`, para adaptar el launcher a otros coches. El
  formato se documenta en `docs/CAN_SIGNALS.md`.
- Nuevo **Ajustes > Sistema > Perfil del vehículo**: exporta el perfil activo, importa uno propio
  (se valida al importarlo) y elige cuál usar. Por defecto, el del Opel Astra H GTC. El cambio se aplica
  al momento, sin reiniciar. Borrar un perfil importado pide confirmación y
  un enlace abre en GitHub la explicación del formato.
- El perfil incluido se llama **Opel Astra H GTC**: sus tramas son del GTC de 3 puertas y no
  incluye puertas ni elevalunas traseros.
- Las etiquetas de origen de Ajustes (`SW-CAN 0x230`…) salen del perfil activo en vez de estar
  fijadas, y se quitan los avisos "(en español)" de Log y diagnóstico y Configuración avanzada.

## 0.5.2 — 2026-11-21

Versión Android: `versionCode 63`, `versionName 0.5.2`.

### Actualizaciones

- Al pulsar **Descargar** o **Instalar**, la lista vuelve arriba para ver el estado y el botón
  muestra el porcentaje de descarga.
- Durante la instalación aparece el aviso flotante "Instalando, por favor espere…".
- Con root real (Magisk con `su` concedido), la actualización se instala sin diálogo, el launcher
  se reabre solo y se compila AOT para que el 3D no vaya lento tras actualizar; al terminar la
  compilación se reinicia una vez. Sin root se mantiene el instalador de Android.

### Diagnóstico

- La app de Magisk instalada sin binario `su` ya no se muestra como **Root detectado**, sino
  como **Root posible**.

## 0.5.1 — 2026-11-20

Versión Android: `versionCode 62`, `versionName 0.5.1`. Primera actualización publicada para
probar la descarga desde GitHub en la TS10.

- El coche del panel ya no abre la configuración al tocarlo. Con la vista 3D toda la escena era
  zona táctil y un toque que fallaba por poco el botón de **Aplicaciones** abría Ajustes. La
  configuración sigue disponible desde **Aplicaciones**.
- La aplicación se llama **Astra H Launcher** también en el instalador (quedaba "Astra H
  Launcher Lab").

## 0.5.0 — 2026-11-20

Versión Android: `versionCode 61`, `versionName 0.5.0`. Primera versión pública.

### Idiomas

- Interfaz en español, inglés, alemán, francés, italiano y portugués. Por defecto sigue el idioma
  de Android (inglés si no está soportado); se puede fijar en **Pantalla** y se guarda por perfil
  de conductor. El cambio es inmediato, sin reiniciar.
- Todo lo visible está traducido, incluidos Log y diagnóstico, Configuración avanzada y la prueba
  de capacidades OBD2. Los informes exportados, la telemetría y los logs pasan a inglés.

### Actualizaciones desde GitHub

- El launcher busca nuevas versiones en GitHub Releases. Modos: no comprobar, solo avisar,
  descargar y avisar, o instalar sin avisar. Verifica SHA-256, paquete, versión y firma, e instala
  solo con el coche parado; al terminar vuelve a HOME sin pedir conductor.
- El firmware del GMLAN-USB se actualiza igual desde su propio repositorio al conectarlo.

### Rendimiento y estabilidad

- Al abrir una aplicación a pantalla completa el panel se oculta en vez de destruirse: la vuelta
  al launcher es inmediata. La vista 3D y la animación de la carretera se pausan mientras está
  oculto.
- La caché OSM se carga fuera del hilo principal y las animaciones se detienen en reposo.
- El APK de entrega pasa al build `release` con R8: unos 27 MB frente a 113 MB.

### Limpieza

- Retirados recursos y código sin uso (Filament, imágenes, modelos y guías de marcha atrás).
- Retirados del repositorio los datos personales y del vehículo de pruebas.
- Documentación unificada; README en inglés y español con capturas y licencia GPL-3.0.
- Icono nuevo de la app, renderizado desde el modelo 3D y sin logotipos de marca.

### Correcciones

- Una fila de Ajustes con un valor largo ya no aplasta su etiqueta.
- El kilometraje y el historial de trayectos muestran el nombre actual del perfil, en el idioma
  elegido, en lugar del guardado al registrarlos.

### APK entregado

- Archivo: `astra-h-launcher-0.5.0.apk`, build `release` con R8, solo `arm64-v8a` y `armeabi-v7a`.
- Versión verificada con `aapt`: `versionCode 61`, `versionName 0.5.0`.
- Firma verificada con `apksigner`: esquema V2, un firmante y certificado SHA-256
  `3baa3785b4cf5e83d854f5adf6969195b97e1fb296f4ea440c185ca0c5d321c5`, idéntico a 0.4.47.
- Tamaño: `28042581` bytes (0.4.47, build debug: `112861712`). Compilación limpia
  (`clean testDebugUnitTest assembleRelease`); 301 pruebas unitarias sin fallos.
- SHA-256 del APK: `eddd9ba736524499db856698e97e871eb434557b5a6ed45b586fbeaf6f65c9c1`.
