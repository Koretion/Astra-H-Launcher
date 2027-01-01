# Astra H Launcher

[English](README.md) · **Español**

[![Android build](https://github.com/Koretion/Astra-H-Launcher/actions/workflows/android.yml/badge.svg)](https://github.com/Koretion/Astra-H-Launcher/actions/workflows/android.yml)
[![Release](https://img.shields.io/github/v/release/Koretion/Astra-H-Launcher?label=release)](https://github.com/Koretion/Astra-H-Launcher/releases/latest)
[![Platform](https://img.shields.io/badge/platform-Android%2010%2B-3DDC84.svg?logo=android&logoColor=white)](#hardware)
[![Tested on](https://img.shields.io/badge/tested%20on-TS10%20%C2%B7%20Opel%20Astra%20H-informational.svg)](#hardware)
[![Status](https://img.shields.io/badge/status-active%20development-orange.svg)](CHANGELOG.md)
[![License](https://img.shields.io/badge/license-GPL--3.0-blue.svg)](LICENSE)
[![Ko-fi](https://img.shields.io/badge/Ko--fi-support%20the%20project-FF5E5B.svg?logo=ko-fi&logoColor=white)](https://ko-fi.com/koretion)

Launcher Android para radios de coche. Sustituye la pantalla de inicio por un panel fijo con los
datos del vehículo, el clima, la multimedia y el teléfono, y deja el resto de la pantalla a una
aplicación Android como Google Maps o Waze (totalmente compatible). No modifica el firmware de la
radio ni necesita root.

Es un APK normal, así que se instala en cualquier radio con Android 10 o superior. Los datos del
vehículo llegan de una o varias fuentes opcionales: la información QF de la radio (CAN box de la
TS10), un adaptador OBD2 ELM327 y/o el capturador GMLAN-USB (recomendado).

> [!IMPORTANT]
> Solo se ha probado en una **radio TS10 (firmware QF) en un Opel Astra H**. En otras radios no
> estarán las integraciones QF (clima, puertas, radio FM), y las señales CAN que decodifica
> el GMLAN-USB son las del Astra H. Con otro coche siguen funcionando los datos OBD2 estándar a
> través del ELM327.

Cambios de cada versión: [CHANGELOG.md](CHANGELOG.md).

## Capturas

Tomadas en una TS10 real en un Opel Astra H. El mapa está difuminado y el nombre del conductor sustituido por privacidad.

<p align="center">
  <img src="docs/img/es/driving_full.jpg" alt="Circulando de noche: vista 3D del carril con límite de velocidad y señal de rotonda junto a la app de navegación">
</p>
<p align="center"><em>En marcha — vista 3D del carril junto a la app de navegación</em></p>

<p align="center">
  <img src="docs/img/es/driving.jpg" alt="Panel izquierdo circulando: vehículos detectados en sus carriles, faros de noche, señal de rotonda con intermitente y cambio de carril">
</p>
<p align="center"><em>Circulando — vehículos detectados, tema de día y de noche, señales de OSM, intermitentes y cambio de carril</em></p>

<p align="center">
  <img src="docs/img/es/doors.jpg" alt="Parado: puerta del conductor, maletero, maletero y puerta del copiloto, y capó abiertos en el coche 3D">
</p>
<p align="center"><em>Parado — puertas, maletero y capó siguen al coche</em></p>

| | |
| :---: | :---: |
| <img src="docs/img/es/engine.jpg" alt="Ajustes de motor con el capó 3D abierto"> | <img src="docs/img/es/body.jpg" alt="Carrocería: luces, llave y diagnóstico CAN"> |
| Motor: el coche 3D abre el capó | Carrocería |
| <img src="docs/img/es/comfort.jpg" alt="Ajustes de confort con la vista 3D del interior"> | <img src="docs/img/es/tyres.jpg" alt="Presión de neumáticos con vista cenital del coche"> |
| Confort: vista del interior | Presión de neumáticos |
| <img src="docs/img/es/fuel.jpg" alt="Combustible: historial de precio y avisador de batería"> | <img src="docs/img/es/display.jpg" alt="Ajustes de pantalla: idioma, tema, unidades y vista 3D"> |
| Combustible | Pantalla: idioma, tema y unidades |
| <img src="docs/img/es/dark_body.jpg" alt="Carrocería con tema oscuro"> | <img src="docs/img/es/dark_display.jpg" alt="Pantalla con tema oscuro: colores de carrocería y suelo 3D"> |
| Tema oscuro | Tema oscuro: color del coche y del suelo 3D |
| <img src="docs/img/es/apps.jpg" alt="Cajón de aplicaciones"> | |
| Cajón de aplicaciones | |

## Qué ofrece

- **Pantalla de inicio híbrida:** panel izquierdo fijo y aplicación Android a la derecha, con
  restauración tras HOME, Recientes, llamadas y aplicaciones a pantalla completa. La opción de
  conducción inglesa espeja la distribución.
- **Vehículo:** velocidad, RPM, temperaturas, batería, puertas, cierre, luces, intermitentes,
  freno de mano, autonomía y consumo, con una vista 3D del coche que refleja su estado.
- **Combustible y motor:** litros restantes y consumo con el contador de inyección del propio coche,
  coste de cada trayecto y avisos si el motor se sobrecalienta o no llega a calentarse.
- **Clima y multimedia:** climatización de la radio, radio FM, sesiones multimedia de Android y
  Spotify.
- **Teléfono:** llamadas Bluetooth a través de la radio.
- **Conducción:** límite de velocidad y contexto vial desde OpenStreetMap, aviso sonoro de
  velocidad y meteorología de Open-Meteo.
- **Cámaras y visión:** cámara USB o dashcam. Detección de objetos local y opcional que muestra
  el vehículo de delante; viene apagada porque la TS10 no puede con ella junto a la navegación y
  la música. Es **informativa**, no un sistema ADAS.
- **Trayectos:** registro local en SQLite y subida opcional a una hoja de Google Sheets propia.
- **Perfiles de conductor** reconocidos por la llave de contacto (con el GMLAN-USB).
- **Idiomas:** español, inglés, alemán, francés, italiano, portugués, neerlandés y polaco; automático según Android o
  elegido por conductor.
- **Actualizaciones:** comprueba GitHub Releases para nuevas versiones del launcher y del firmware
  GMLAN-USB; solo avisar, descargar y avisar, o instalar sin avisar con el coche parado.
- **Diagnóstico:** monitor de datos, exportación de informes y captura CAN.

No todas las funciones tienen el mismo grado de validación en el coche. Los cambios y su estado
están en el [historial de cambios](CHANGELOG.md).

## Hardware

Solo es imprescindible la radio. Cada fuente de datos es opcional y el launcher muestra lo que
cada una puede aportar.

| Elemento | Necesario | Aporta |
| --- | --- | --- |
| Radio con Android 10 o superior | Sí | Base del launcher. Probado en una TS10 con firmware QF |
| Información QF (CAN box de la TS10) | No | Clima y puertas desde la CAN box, y radio FM, en radios TS10 |
| Adaptador OBD2 ELM327 Bluetooth | No | RPM, velocidad, temperatura, caudal de aire y consumo estimado, en cualquier coche con OBD2 |
| Capturador [GMLAN-USB](https://github.com/Koretion/GMLAN-USB) (ESP32-C3) | Recomendado | Lectura pasiva de HS-CAN, MS-CAN y SW-CAN en el Astra H: odómetro, combustible, luces, cierre, llaves, neumáticos… |
| Cámara USB o dashcam compatible | No | Imagen para la cámara y la ayuda visual |
| Receptor TPMS USB | No | Presión de neumáticos |

> [!NOTE]
> El **[GMLAN-USB](https://github.com/Koretion/GMLAN-USB)** es un proyecto propio de hardware abierto que complementa al launcher:
> allí se publican el esquema, la PCB, los archivos de fabricación y la caja. Es un prototipo
> todavía en validación. Con el launcher funciona **solo en escucha**: no transmite nada al coche.
> Cada proyecto funciona sin el otro; juntos ofrecen los datos más completos.

> [!NOTE]
> Se irán añadiendo más datos OBD2 y tramas CAN reconocidas conforme avance la investigación.

## Instalación

1. Instala el APK en la radio (desde [Releases](../../releases)).
2. Selecciónalo como aplicación de inicio (HOME) cuando Android lo pida.
3. Concede el permiso para mostrarse sobre otras aplicaciones y los permisos de ubicación,
   Bluetooth y notificaciones. Activa también el *acceso a notificaciones* del launcher: hace
   falta para el título, el estado de reproducción y la corrección de los botones del volante en
   Spotify. En Ajustes › Aplicaciones se ve su estado y se abre la pantalla de Android.
4. En **Ajustes** del launcher elige las aplicaciones del panel derecho y activa las fuentes de
   datos que tengas instaladas.

## Compilación

Requisitos: JDK 17 y Android SDK 34.

```powershell
.\gradlew.bat testDebugUnitTest   # pruebas unitarias
.\gradlew.bat assembleDebug       # APK de depuración
.\gradlew.bat assembleRelease     # APK de entrega (R8)
```

El APK de depuración queda en `app/build/outputs/apk/debug/app-debug.apk`. Ambos builds se firman
con tu clave de depuración local de Android, así que un APK compilado por ti no se puede instalar
encima del oficial: desinstala antes el oficial.

```text
app/        Aplicación y pruebas unitarias
docs/       Tabla de señales CAN, capturas del README y el script de Google Sheets
```

## Documentación

- [Señales CAN](docs/CAN_SIGNALS.es.md): todas las tramas CAN que usa el launcher, su estado de
  validación y cómo contribuir señales de otros coches.
- [Registro de trayectos con Google Sheets](docs/google-sheets/README.es.md): subida opcional de
  los trayectos a una hoja propia, con avisos por Telegram.

## Seguridad y limitaciones

> [!CAUTION]
> Usar el launcher mientras se conduce es responsabilidad de quien conduce. La ayuda visual es
> solo informativa.

- La ayuda visual no es un ADAS certificado y no actúa sobre el vehículo.
- Las integraciones con el firmware QF son específicas de las radios TS10 y pueden variar entre
  versiones de firmware.

## Apoya el proyecto

Astra H Launcher es gratuito y lo desarrollo en mi tiempo libre. Si te resulta útil y quieres
ayudar a que siga creciendo, puedes invitarme a un café en Ko-fi:

[![Apóyame en Ko-fi](https://ko-fi.com/img/githubbutton_sm.svg)](https://ko-fi.com/koretion)

## Licencia

Este proyecto se publica con la [Licencia Pública General de GNU v3.0](LICENSE). Puedes usarlo,
estudiarlo, modificarlo y redistribuirlo; si distribuyes una versión modificada, debes publicar su
código fuente con la misma licencia.

El modelo de detección de objetos incluido, `yolov8n_320_int8.tflite`, procede de Ultralytics
YOLOv8 y tiene licencia AGPL-3.0, compatible con la GPL-3.0.

Opel y Astra son marcas de sus respectivos titulares. Este proyecto es independiente y no está
afiliado ni respaldado por ellos.
