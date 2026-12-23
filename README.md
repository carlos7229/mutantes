# VozAgent — Asistente de Control por Voz 100% Offline para Android (Sin Root)

**VozAgent** es una aplicación nativa de Android desarrollada en **Kotlin + Jetpack Compose (Material 3)** que permite controlar el dispositivo mediante voz en español de forma **estrictamente offline (sin permiso `INTERNET`)**, sin permiso de superposición (`SYSTEM_ALERT_WINDOW`) y **sin necesidad de acceso root**.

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
│   └── orchestrator/  # AgentOrchestrator (máquina de estados, sincronización live de wake word e historial)
├── data/
│   ├── speech/        # VoskSpeechEngine (100% offline 16 kHz) y VoskModelManager (modelo embebido + ZIP SAF)
│   ├── executor/      # AndroidDeviceActionExecutor (Intents, PackageManager, Audio, Linterna) y TTS local
│   └── preferences/   # AgentSettingsRepository (Jetpack DataStore)
├── service/
│   ├── VozListeningService.kt        # ForegroundService (type="microphone") Android 14/15
│   ├── VozQuickSettingsTileService.kt # Botón nativo en Ajustes Rápidos (sin permiso de overlay)
│   └── VozAccessibilityService.kt    # Control sin root: navegación global, árbol UI, toques, dictado y scroll
├── di/
│   └── AppContainer.kt               # Contenedor DI explícito (intercambio en 1 línea de STT o LLM local)
└── ui/
    ├── components/    # VoiceOrb animado
    ├── screens/       # DashboardScreen, CommandsScreen, SettingsScreen
    ├── theme/         # Tema Material 3 (oscuro/claro)
    └── VozAgentViewModel.kt
```

## Características Principales

- **Motor de Voz Híbrido de Alta Precisión (100% Offline, sin `INTERNET`)**: combina **Vosk** (modelo español embebido + N-best + corrector fonético LATAM) para escucha continua del *wake word* sin pitidos con **Android On-Device Neural STT** (`es-CO` / `es-419` en Android 12+) para dictado y comandos largos de alta fidelidad (seleccionable en Ajustes).
- **Conversación Guiada Interactiva (`GuidedDialogParser` + `AgentOrchestrator`)**:
  - **Desambiguación:** si hay 2 o más chats coincidentes (ej. *"Amor ❤️"* y *"Amor trabajo"*), VozAgent se detiene, lee las opciones y espera que elijas (*"el primero"*, *"el segundo"* o el nombre) antes de continuar el resto del flujo.
  - **Confirmación y edición antes de enviar:** escribe el mensaje en pantalla y te pregunta si deseas enviarlo, cambiar el texto (*"cambia por ..."*) o cancelar.
  - **Recuperación conversacional:** si no encuentra un chat/elemento, te sugiere opciones visibles y te pregunta si deseas intentar otro nombre, leer la pantalla o cancelar.
  - **Cero eco propio (`speakAndAwait`):** pausa temporalmente el micrófono mientras VozAgent te hace una pregunta por voz y lo reactiva apenas termina de hablar.
- **Encadenamiento de Múltiples Peticiones (2 modalidades)**:
  - **En una sola frase:** *"Oye agente, abre WhatsApp, cuando esto pase busca el chat amor, después dicta hola cómo estás y dale enviar"* (con búsqueda inteligente `SearchInApp` y esperas adaptativas por cambio de pantalla).
  - **Conversación continua (sesión activa):** tras activarlo una vez, sigue escuchando el siguiente paso sin repetir la palabra clave hasta decir *"listo"* o *"gracias"*.
- **Motor NLU Híbrido**:
  1. **Fast-path determinístico (<5 ms)** en español (`RuleBasedSpanishInterpreter`).
  2. **Respaldo extensible para LLM on-device** (`LocalLlmInterpreter` + `LlmInferenceProvider`), listo para conectar **MediaPipe LLM Inference (Gemma)** o **llama.cpp (Qwen/Llama)**.
- **Escudo Financiero y Privacidad (`SensitiveAppGuard`)**: bloquea automáticamente la lectura de pantalla, toques, dictado y capturas en bancos y billeteras (Bancolombia, Nequi, Daviplata, Davivienda, Nu, Lulo, BBVA, Mercado Pago, Google Wallet, autenticadores 2FA y gestores de contraseñas), excluye globalmente cualquier campo `isPassword`, permite salir con *"atrás"* o *"inicio"*, e incluye selector de apps protegidas y **Modo Estricto** (solo apps autorizadas).
- **Control sin root con permisos mínimos**:
  - `VozAccessibilityService`: navegación global, búsqueda dentro de apps (`searchInActiveApp`), toque / pulsación larga con alias bilingües (`UiNodeMatcher` + `dispatchGesture`), dictado en campos enfocados, scroll y lectura de pantalla.
  - `VozQuickSettingsTileService`: acceso rápido nativo desde la barra de Ajustes Rápidos de Android sin usar `SYSTEM_ALERT_WINDOW`.

## Cómo compilar y probar

Requisitos: **JDK 17+**, **Android SDK (API 35)** y **Android Studio Ladybug+** (o Gradle CLI).

```bash
# Ejecutar suite de pruebas unitarias
./gradlew testDebugUnitTest

# Compilar APK Release firmado (opcionalmente pasando variables de keystore)
VOZAGENT_KEYSTORE_PATH=/ruta/keystore.jks \
VOZAGENT_KEYSTORE_PASSWORD=... \
VOZAGENT_KEY_ALIAS=... \
VOZAGENT_KEY_PASSWORD=... \
./gradlew assembleRelease
```

## APK precompilado

En [`releases/VozAgent-v2.4.0-offline-release.apk`](releases/VozAgent-v2.4.0-offline-release.apk) encontrarás el APK Release firmado (`arm64-v8a` + `armeabi-v7a`, **Fase 1: Percepción Multi-Ventana que ignora SystemUI/teclado + Motor de Razonamiento y Preguntas sobre Pantalla 100% offline** para responder chats nuevos/sin leer, últimos mensajes y contenido real sin ruido de Meta AI, **Fase 0: AudioRecord directo con medidor RMS + auto-recuperación ColorOS + Watchdog + Caja Negra Diagnóstica `.txt`**, Memoria Adaptativa Seed RAG + ML offline persistente, enseñanza manual, toque táctil real `dispatchGesture`, soporte MediaPipe GenAI `.task` + LoRA, Escudo Financiero y **cero permisos `INTERNET` ni `SYSTEM_ALERT_WINDOW`**).

> **Nota para Android 13–15+:** Al instalar APKs fuera de Play Store que utilizan `AccessibilityService`, Android puede pedir activar **Ajustes → Aplicaciones → VozAgent → menú `⋮` → Permitir ajustes restringidos** (o instalar vía `adb install` para evitar restricciones de sideloading).
