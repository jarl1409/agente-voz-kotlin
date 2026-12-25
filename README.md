# Asistente de voz en español

Android 8+ (minSdk 26, compile/target 34). El asistente lee la pantalla bajo demanda y permite manejar aplicaciones por voz. La configuración inicial requiere ayuda de una persona que pueda leer.

## Configurar Qwen en el teléfono

1. En un servidor compatible con OpenAI **en el mismo teléfono**, carga Qwen2.5-3B-Instruct GGUF Q4_K_M. Si necesitas reducir la memoria, prueba Qwen2.5-1.5B-Instruct. El modelo y el servidor se instalan aparte.
2. Por ejemplo, si ya tienes `llama-server` y el GGUF, ejecuta en la terminal del teléfono:

   ```sh
   llama-server -m /ruta/modelo.gguf -a qwen2.5-3b-instruct -c 2048 --host 127.0.0.1 --port 8080
   ```

3. Descarga el reconocimiento y una voz de síntesis en español en los ajustes de Android. Activa **Solo local**. Requiere reconocimiento en el dispositivo (Android 12+ y servicio compatible) y voz instalada sin red. Prefiere español colombiano y prueba otras variantes cuando el reconocedor informa que falta el idioma.
4. Elige **Servidor local**, `http://127.0.0.1:8080/v1`, clave vacía si el servidor lo permite. Pulsa **Consultar modelos** y elige el alias, o escríbelo. Temperatura `0`, máximo `64` tokens y tiempo límite `60` segundos. El contexto se configura en el servidor.
5. **Probar conexión y JSON** comprueba una orden de volver atrás sin ejecutarla. Si falla, puedes activar el micrófono para usar los comandos locales.
6. Activa **Asistente de Voz** en Accesibilidad. Concede micrófono y superposición. En Android 13+ puede hacer falta permitir ajustes restringidos en la ficha de la aplicación. Pulsa **Guardar y activar micrófono flotante** al volver de los ajustes y después de cambiar el perfil. El botón se puede arrastrar. La prueba de voz detiene el asistente para evitar ecos.

## Uso y límites

- Toca el micrófono y di «Abre WhatsApp», «Entra a WhatsApp», «Abre la cámara», «Devuélvete», «Sal de aquí», «Léeme la pantalla», «Repite lo que dijiste» o «Ayuda». Tras hablar, el asistente escucha otra vez. Tocar durante una operación la interrumpe. Si deja de escuchar, vuelve a tocar.
- Para buscar desde cualquier aplicación, pulsa **Permitir contactos para WhatsApp y llamadas** y concede el permiso opcional. El asistente consulta localmente los nombres del teléfono o las filas de chat que WhatsApp sincroniza con Android. No manda la agenda al modelo. Si WhatsApp no sincroniza un contacto, el chat puede no aparecer. No se infieren parentescos. Con María Rodríguez y María López, responde «López», «la segunda», «María López» o «ninguna» en 30 segundos. Si hay más de tres opciones, te pide el apellido. Para llamadas agrupa filas con el mismo nombre y número. Cuando hay números distintos con el mismo nombre, lee sus últimas tres cifras para que elijas. Si coinciden también las terminaciones, se detiene.
- Para volver puedes decir «retrocede», «ve a la pantalla anterior» o «regresa a donde estaba». Si se desconecta el reconocedor local de Android (código 11), el asistente intenta reconectarlo una vez. El modo local sigue sin permitir reconocimiento por red.
- «Abre el chat de María en WhatsApp», «quiero hablar con Ana por WhatsApp» o «abre un chat de WhatsApp» y después el nombre. Requiere WhatsApp estándar. No envía mensajes. «Llama a Ana» pide confirmación y abre el marcador con el número: la llamada se inicia manualmente.
- «Llévame a mi perfil de Instagram» abre la aplicación oficial y busca la pestaña de perfil durante cinco segundos. Requiere sesión iniciada y una barra de navegación accesible. Puede fallar en versiones con otros identificadores o ante un diálogo.
- «Busca farmacias en Google Maps», «¿cómo llego al hospital?» o «busca recetas en YouTube». Tras confirmar, la consulta pasa a la aplicación indicada, que puede usar internet incluso si el asistente está en modo local. No se inicia navegación automática.
- «Qué tengo hoy», «muéstrame mis alarmas», «abre los ajustes de wifi», «abre Bluetooth», «muéstrame el volumen» o «abre el brillo». Se abre la pantalla correspondiente sin modificar valores, leer eventos privados ni crear alarmas. Di «léeme la pantalla» para escuchar su contenido visible.
- «Pulsa Enviar» activa un botón existente. Confirma con «sí» o «confirmo» en 20 segundos; «cancela» descarta la operación. Se pide confirmación para todos los clics genéricos, incluidos enviar, eliminar, llamar, compartir o comprar. No redacta mensajes ni marca números. La selección de chat usa un control visible identificado por el nombre. Android no garantiza que una etiqueta describa fielmente el efecto del control.
- Kotlin bloquea por términos de riesgo operaciones financieras, credenciales, códigos y cambios críticos. Omite campos editables y protege pantallas con campos de contraseña. Estas heurísticas pueden bloquear pantallas legítimas o desconocer controles personalizados. No usar para banca ni autenticación. Revisa los permisos y prueba en aplicaciones de confianza, con acompañamiento.

## Proveedores y privacidad

Se conserva OpenCode Go (`https://opencode.ai/inference/go/openai/v1`, `deepseek-v4-pro`, clave y sesión existentes). También hay perfiles para Ollama (`11434/v1`), LM Studio (`1234/v1`), servidor local y personalizado. Se usa `GET /models` y `POST /chat/completions`. HTTP solo en loopback; para servidores externos usa HTTPS. No hay redirecciones ni conmutación automática de proveedor.

**Solo local** restringe las solicitudes del asistente al teléfono y exige motores de voz locales. No controla la red de otras apps ni del servidor que instales. Fuera de este modo, el proveedor configurado recibe las órdenes no resueltas. Para usar el reconocedor del sistema en Android 8–11 o cuando falte voz local, autoriza **Permitir voz del sistema con red**. Las explicaciones («Explícame la pantalla») también envían hasta 900 caracteres visibles, que podrían contener datos personales. La lectura literal no consulta al modelo. Las claves se guardan en preferencias privadas sin cifrado adicional; se desactiva la copia de seguridad. No se registran órdenes ni pantallas.

## Arquitectura

- `FloatingMicService` coordina turnos, cancelación y ciclo de vida. `SpeechManager` separa reconocimiento y síntesis, descartando callbacks antiguos.
- `AgentOrchestrator` mantiene `ConversationState`. `LocalCommandProcessor` resuelve comandos frecuentes antes de `LlmProvider`. `LlmClient` comparte OkHttp, serializa peticiones, intenta JSON Schema y reintenta sin él ante HTTP 400/422/501. No envía historial. Las explicaciones disponen de al menos 192 tokens.
- `IntentParser` acepta JSON estricto: `open_app`, `open_chat`, `click` con `target`; `back`, `home`, `read_screen`, `unknown`; `clarify` con `message`. Ejemplo: `{"intent":"open_chat","target":"María"}`. Se descarta el antiguo contrato `say/action` para evitar órdenes contradictorias. Las aclaraciones y explicaciones solo producen voz.
- `ActionValidator`, `ContactResolver` y `SafetyManager` contrastan la orden, las opciones y el riesgo. `VoiceAgentService` vuelve a comprobar ventana, contenido, posición y nodo antes de actuar. El recorrido se limita a 220 nodos (450 en Instagram); una lectura incompleta impide pulsaciones. Los destinos específicos se deciden en Kotlin mediante órdenes de voz y se excluyen del contrato del modelo. No hay inferencia por evento ni JNI.

## Compilar y verificar

En [GitHub Actions → Build APK](https://github.com/jarl1409/agente-voz-kotlin/actions/workflows/build.yml), abre la ejecución del commit deseado y descarga **app-debug** desde el resumen. Inicia sesión en GitHub y extrae `app-debug.apk` del ZIP. Cada push a `main` ejecuta las pruebas y genera el APK si pasan. También puedes usar **Run workflow**.

JDK 17, Gradle 8.7, Android SDK 34 y Build Tools 34.0.0. Configura `ANDROID_HOME` o `local.properties`. El repositorio no incluye wrapper.

```sh
gradle testDebugUnitTest assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`. Informe: `app/build/reports/tests/testDebugUnitTest/index.html`. Las pruebas JVM usan un teléfono simulado y un servidor HTTP de loopback.

**Actualizar diagnóstico** muestra comandos y consultas del proceso, última latencia del modelo, tokens si están disponibles y velocidad solo cuando el servidor informa `timings.predicted_per_second`. El tiempo de procesamiento excluye voz y espera de transición. Para validar en el S23, prueba en modo avión, mide comandos fríos y calientes, comprueba que no sube el contador de consultas para órdenes locales, cambia la pantalla antes de confirmar y verifica cancelación, eco, batería y memoria. Los objetivos de 100 ms y 10–30 tokens requieren medición real.

**Ver y copiar diagnóstico** muestra los últimos 50 incidentes, más recientes primero. Errores y bloqueos cuentan esa misma ventana, que se conserva en preferencias privadas al reiniciar. Un bloqueo puede ser una acción repetida o una aplicación ya abierta. El informe incluye versión, nivel de Android, fecha, hora, tipo de incidente y, cuando corresponda, intención y código numérico. No incluye audio, frases, nombres de contactos, pantallas, URL, claves ni respuestas del servidor. Pulsa **Copiar informe** y pégalo manualmente para compartirlo. **Borrar** elimina el historial local; no elimina las copias del portapapeles ni los mensajes enviados.
