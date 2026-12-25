# Agente de Voz (Kotlin)

Asistente de voz para una persona mayor analfabeta: escucha, lee la pantalla y
controla el teléfono de forma segura mediante un cerebro LLM.

## Requisitos
- Android Studio (o Gradle + JDK 17 + Android SDK 34 instalados).
- minSdk 26, targetSdk/compileSdk 34. No usa dependencias externas raras:
  OkHttp, Gson y AndroidX clásico (View/XML).

## Compilar
1. Abre la carpeta `agente-voz-kotlin` en Android Studio y espera la sincronización
   de Gradle (o ejecuta `./gradlew assembleDebug` si tienes el wrapper/SDK).
2. Conecta un dispositivo/emulador con API 26+.
3. Instala la app (`Run` o `adb install app/build/outputs/apk/debug/app-debug.apk`).

## Configuración en el teléfono
1. En la app, escribe la **URL base** y la **API key** del LLM (no se hardcodean;
   se guardan en SharedPreferences).
2. Activa el **servicio de accesibilidad**: pulsa "Abrir Ajustes de Accesibilidad"
   y activa "Asistente de Voz".
3. Concede **permiso de micrófono** (botón de prueba).
4. **Android 13+**: si no puedes activar el botón flotante, ve a
   *Ajustes > Apps > Asistente de Voz > Permitir ajustes restringidos* y luego
   activa la superposición (SYSTEM_ALERT_WINDOW).
5. Pulsa "Activar botón flotante". Aparecerá el botón rojo de micrófono.

## Flujo de uso
1. La persona toca el botón flotante y habla.
2. El agente lee la pantalla (resumen deduplicado), consulta al LLM y responde por voz.
3. Si la acción es delicada (`needs_confirmation` o palabra de riesgo: pagar,
   transferir, borrar, enviar, comprar, contraseña, banco), pide confirmación oral
   ("sí"/"confirmar") antes de ejecutar.

## Probar con un endpoint local (mock)
Sin gastar API real, levanta un servidor HTTP local que responda el JSON esperado
en `/chat/completions`. Ejemplo con Python:

```python
import json
from http.server import BaseHTTPRequestHandler, HTTPServer

class H(BaseHTTPRequestHandler):
    def do_POST(self):
        body = {"choices":[{"message":{"content": json.dumps(
            {"say":"Voy a volver atrás","action":"back","target":"","needs_confirmation":False}
        )}}]}
        data = json.dumps(body).encode()
        self.send_response(200)
        self.send_header("Content-Type","application/json")
        self.send_header("Content-Length",str(len(data)))
        self.end_headers()
        self.wfile.write(data)
    def log_message(self,*a): pass

HTTPServer(("0.0.0.0", 8000), H).serve_forever()
```

En la app pon como URL base `http://<IP-de-tu-PC>:8000` y cualquier API key.

## Nota Android 13+ (servicio en primer plano)
`FloatingMicService` usa `foregroundServiceType="microphone"` porque el STT
necesita el micrófono. Algunos fabricantes restringen este tipo; en ese caso
cambia el tipo a `dataSync` en el AndroidManifest y revisa los permisos de
notificaciones (`POST_NOTIFICATIONS`).
