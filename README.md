# CinemaRaw Cam (Edge 50 Fusion LATAM — Snapdragon 6 Gen 1)

Cámara de video profesional dedicada para Android con perfiles Log en tiempo real por GPU (OpenGL ES 3.0), monitoreo de cine y grabación HEVC 10-bit (con respaldo automático a 8-bit).

## Características incluidas
- **Perfiles de Color en GPU:** S-Log3 (S-Gamut3.Cine), Moto Log (LYTIA Max Latitude), Apple Log 2 (Apple Wide Gamut), ARRI LogC3, Canon Log 2 y Rec.709.
- **Asistencia de Monitoreo (solo visor, sin incrustar):** LUT `709` limpia y `G-AST` (Gamma Display Assist estilo Sony).
- **Formatos y Bitrate:** `4K`, `FHD`, `OG` (Open Gate 4:3) + selector `10b / 8b` y `50M / 80M / 100M / 150M`.
- **Controles Manuales:** Lente óptico (`1x` / `0.5x`), apertura real, ISO, obturador + bloqueo `180°`, balance de blancos en Kelvin + bloqueo, enfoque `AF/MF` con slider vertical, bloqueo `AE/AF` y `OIS/EIS`.
- **Herramientas de Monitoreo:** False Color (`FC`), Zebras (`70% / 95%`), Focus Peaking (`PEAK`), Guías referenciales (`3x3`, `2.35:1`, `2.39:1` sin recorte), Nivel de horizonte `0°` (`LVL`) e Histograma translúcido estilo Fujifilm.
- **Audio Pro:** VU Meter estéreo horizontal con *peak hold*, escáner de fuentes (`INT`, `USB-C`, `BT`), `MUTE` rápido y `GAIN` (`-12 dB` a `+12 dB`).
- **Nomenclatura automática:** `DCIM/CinemaRawCam/YYYY-MM-DD/MXXXX_AAMMDD_PP.MP4` (e incluye `_OG_` en Open Gate).
- **Galería integrada:** Miniaturas cuadradas `1:1`, reproductor de video, vista rápida `709`, botón de compartir nativo y borrado seguro en 2 toques.

## Cómo compilar el APK en GitHub Actions
1. Crea un repositorio en GitHub y sube todos estos archivos (asegúrate de incluir `.github/workflows/build.yml`).
2. Ve a la pestaña **Actions** de tu repositorio.
3. Espera a que termine el flujo **Build CinemaRaw Cam APK** (o ejecútalo manualmente con *Run workflow*).
4. Descarga el artifact **CinemaRaw Cam** y obtendrás `CinemaRaw Cam.apk` listo para instalar en tu Motorola Edge 50 Fusion.
