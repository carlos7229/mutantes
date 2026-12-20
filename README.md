# VozAgent — Asistente de Control por Voz 100% Local para Android (Sin Root)

**VozAgent** es una aplicación nativa de Android desarrollada en **Kotlin + Jetpack Compose (Material 3)** que permite controlar el dispositivo mediante voz en español de forma **totalmente local**, privada y **sin necesidad de acceso root**.

## Arquitectura

VozAgent sigue **Clean Architecture + UDF (Unidirectional Data Flow)** con componentes completamente desacoplados por interfaces:

```text
app/src/main/java/com/vozagent/app/
├── domain/
│   ├── model/         # Estados, acciones tipadas (@Serializable), snapshot de UI y configuración
│   ├── engine/        # Contrato SpeechRecognitionEngine (desacoplado del motor STT)
│   ├── nlu/           # Normalizador español, WakeWordDetector, RuleBasedSpanishInterpreter,
│   │                  # LocalLlmInterpreter (LlmInferenceProvider) y HybridCommandInterpreter
│   ├── executor/      # Contratos AccessibilityGateway, DeviceActionExecutor, TtsGateway y UiNodeMatcher
│   └── orchestrator/  # AgentOrchestrator (máquina de estados de escucha, ventana activa e historial)
├── data/
│   ├── speech/        # VoskSpeechEngine (100% offline 16 kHz) y VoskModelManager (descarga o ZIP local)
│   ├── executor/      # AndroidDeviceActionExecutor (Intents, PackageManager, Audio, Linterna) y TTS local
│   └── preferences/   # AgentSettingsRepository (Jetpack DataStore)
├── service/
│   ├── VozListeningService.kt      # ForegroundService (type="microphone") Android 14/15
│   ├── VozAccessibilityService.kt  # Control sin root: navegación global, árbol UI, toques, dictado y scroll
│   └── FloatingAssistantOverlay.kt # Burbuja flotante opcional sobre otras apps
├── di/
│   └── AppContainer.kt             # Contenedor DI explícito (intercambio en 1 línea de STT o LLM local)
└── ui/
    ├── components/    # VoiceOrb animado
    ├── screens/       # DashboardScreen, CommandsScreen, SettingsScreen
    ├── theme/         # Tema Material 3 (oscuro/claro)
    └── VozAgentViewModel.kt
```

## Características Principales

- **Reconocimiento de voz 100% offline (Vosk)**: utiliza `com.alphacephei:vosk-android` sin depender de Google Speech Services ni de servidores externos. Permite descargar el modelo español `vosk-model-small-es-0.42` (~39 MB) o importarlo desde un archivo `.zip` local (100% offline vía SAF, con validación anti *Zip-Slip*).
- **Palabra clave local (*Wake Word*) configurable**: por defecto `"oye agente"`, con coincidencia difusa tolerante a variaciones fonéticas y soporte para comandos directos en una sola frase (*"oye agente abre WhatsApp"*).
- **Motor NLU Híbrido**:
  1. **Fast-path determinístico (<5 ms)** en español (`RuleBasedSpanishInterpreter`): navegación global, interacción UI, dictado, scroll, apertura difusa de apps, volumen, alarmas, temporizadores, linterna, búsquedas y marcador.
  2. **Respaldo extensible para LLM on-device** (`LocalLlmInterpreter` + `LlmInferenceProvider`): envía un snapshot compacto del árbol de accesibilidad y parsea planes multipaso en JSON estricto. Listo para conectar **MediaPipe LLM Inference (Gemma)** o **llama.cpp (Qwen/Llama)**.
- **Control del sistema sin root**:
  - `VozAccessibilityService`: navegación global (`atrás`, `inicio`, `recientes`, `notificaciones`, `ajustes rápidos`, `captura de pantalla`, `bloquear`), toque / pulsación larga inteligente por texto (`UiNodeMatcher` + respaldo con `dispatchGesture`), escritura/dictado en campos enfocados, gestos de scroll y lectura de pantalla.
  - `AndroidDeviceActionExecutor`: apertura aproximada de apps instaladas vía `<queries>`, control de volumen, linterna con `CameraManager`, alarmas/temporizadores vía `AlarmClock` e intents estándar.

## Cómo compilar y probar

Requisitos: **JDK 17+**, **Android SDK (API 35)** y **Android Studio Ladybug+** (o Gradle CLI).

```bash
# Ejecutar suite de pruebas unitarias
./gradlew testDebugUnitTest

# Compilar APK de depuración
./gradlew assembleDebug
```

El APK generado estará en `app/build/outputs/apk/debug/app-debug.apk`.

## Configuración inicial en el dispositivo

1. Instala el APK en un dispositivo Android 8.0+ (API 26+).
2. En **Ajustes** dentro de VozAgent, descarga el modelo español Vosk (~39 MB) o importa un `.zip` de Vosk guardado localmente.
3. En **Agente**, concede:
   - **Permiso de micrófono** (y notificaciones en Android 13+).
   - **Servicio de Accesibilidad** (`Ajustes → Accesibilidad → VozAgent`).
   - *(Opcional)* **Superposición sobre otras apps** para la burbuja flotante.
4. Pulsa **Iniciar escucha local** y di: *"oye agente abre ajustes"* o prueba directamente desde la consola de texto.

## Cómo enchufar un LLM On-Device (MediaPipe / llama.cpp)

Implementa [`LlmInferenceProvider`](app/src/main/java/com/vozagent/app/domain/nlu/LocalLlmInterpreter.kt) y reemplaza `StubLocalLlmProvider()` en [`AppContainer.kt`](app/src/main/java/com/vozagent/app/di/AppContainer.kt):

```kotlin
val llmProvider: LlmInferenceProvider = MediaPipeGemmaProvider(appContext, modelPath)
```
