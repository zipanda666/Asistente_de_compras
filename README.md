# Asistente de Compras por Voz

Aplicación Android que ayuda a personas con discapacidad visual a hacer sus compras en un supermercado. Usa la cámara del teléfono para **reconocer productos**, **leer en voz alta el precio de las etiquetas** y **guardar la lista de compras**, todo controlado por voz y sin conexión a internet.

Proyecto de tesis — Ingeniería de Software, Universidad Tecnológica del Perú (UTP).

## Qué hace

- **Reconoce productos** con la cámara (YOLOv8n convertido a TensorFlow Lite) y avisa su posición y cercanía: "banana al centro, cerca".
- **Lee el precio de la etiqueta** (OCR con ML Kit):
  - El precio es el número de mayor tamaño de la etiqueta.
- **Toma como nombre** el objeto reconocido o, si no hay, el texto más grande de la etiqueta, aunque no sea del todo legible.
- **Confirma por voz** antes de guardar: lee el nombre y el precio y espera un "sí" o un "no".
- **Guarda en SQLite** (`compras.db`): `id` autoincremental, nombre y precio.
- **Funciona sin conexión.** El modelo de detección y el de OCR van dentro de la app.

## Comandos de voz

| Diga | Acción |
|---|---|
| "Qué hay" | Describe los productos que ve la cámara |
| "Busca *producto*" | Avisa cuando encuentra ese producto |
| "Leer precio" | Lee la etiqueta, pide confirmación y guarda |
| "Lista" / "Total" | Lee los productos guardados y el total |
| "Automático" | Activa o desactiva los avisos continuos |
| "Repetir" / "Detener" / "Ayuda" | Repite el último aviso / calla / explica los comandos |
| "Cambiar" (al confirmar) | Dicta otro nombre para el producto |

Los botones de la pantalla hacen lo mismo.

## Cómo funciona

```
Cámara (CameraX)
   ├─ Análisis en vivo ─► YOLOv8n (TFLite) ─► productos y etiquetas de precio
   └─ Foto de alta resolución ─► recorte ─► ML Kit OCR ─► precio + nombre
                                                           │
                                  Voz (TTS / reconocimiento) ◄─► confirmación
                                                           │
                                                      SQLite (compras.db)
```

Archivos principales (`app/src/main/java/pe/utp/asistente/`):

- `MainActivity.kt`: cámara, voz y flujo de confirmación.
- `Detector.kt`: detección de objetos con TensorFlow Lite.
- `Ocr.kt`: lectura del precio y del nombre.
- `BaseDatos.kt`: SQLite.
- `Catalogo.kt` y `assets/catalogo.json`: nombres y precios de referencia por kilo (valores de ejemplo).

## Compilar

**Con GitHub Actions (sin instalar nada):** cada push a `main` compila el APK. Entre a la pestaña *Actions*, abra la última ejecución y descargue el artefacto `asistente-apk`.

**En local:** necesita JDK 25 y Android SDK (compileSdk 37). Luego:

```bash
./gradlew assembleDebug
```

El APK queda en `app/build/outputs/apk/debug/app-debug.apk`. Android 8.0 o superior (minSdk 26).

## Uso

1. Instale el APK y conceda los permisos de cámara y micrófono.
2. Apunte la cámara a un producto o a una etiqueta de precio.
3. Diga "leer precio" y mantenga quieto el teléfono un segundo.
4. Escuche el nombre y el precio y responda "sí" para guardarlos.

En pantalla hay un panel de diagnóstico con el recorte analizado y el texto que lee el OCR, útil para afinar la lectura.

## Limitaciones actuales

- El modelo detecta cinco clases del dataset COCO (banana, manzana, naranja, brócoli y zanahoria). Falta entrenarlo con productos y etiquetas del supermercado.
- Los precios del catálogo son de ejemplo.
- El reconocimiento de voz usa el servicio del teléfono y puede requerir internet.
- La lectura del precio se probó con etiquetas amarillas de un supermercado; otros formatos pueden requerir ajustes.

## Tecnologías

Kotlin · CameraX · TensorFlow Lite · ML Kit Text Recognition · Android TTS / SpeechRecognizer · SQLite · GitHub Actions.

