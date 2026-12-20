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

- **100% Air-Gapped Offline (sin `INTERNET`)**: el APK Release incluye embebido el modelo español abierto `vosk-model-small-es-0.42` y lo extrae automáticamente al primer inicio (también permite importar otro `.zip` de Vosk localmente vía SAF con validación anti *Zip-Slip*).
- **Palabra clave local (*Wake Word*) configurable en vivo**: por defecto `"oye agente"`, editable desde **Ajustes** con actualización inmediata y soporte para comandos directos en una sola frase (*"oye agente abre WhatsApp"*).
- **Motor NLU Híbrido**:
  1. **Fast-path determinístico (<5 ms)** en español (`RuleBasedSpanishInterpreter`).
  2. **Respaldo extensible para LLM on-device** (`LocalLlmInterpreter` + `LlmInferenceProvider`), listo para conectar **MediaPipe LLM Inference (Gemma)** o **llama.cpp (Qwen/Llama)**.
- **Escudo Financiero y Privacidad (`SensitiveAppGuard`)**: bloquea automáticamente la lectura de pantalla, toques, dictado y capturas en bancos y billeteras (Bancolombia, Nequi, Daviplata, Davivienda, Nu, Lulo, BBVA, Mercado Pago, Google Wallet, autenticadores 2FA y gestores de contraseñas), excluye globalmente cualquier campo `isPassword`, permite salir con *"atrás"* o *"inicio"*, e incluye selector de apps protegidas y **Modo Estricto** (solo apps autorizadas).
- **Control sin root con permisos mínimos**:
  - `VozAccessibilityService`: navegación global (`atrás`, `inicio`, `recientes`, `notificaciones`, `ajustes rápidos`, `captura de pantalla`, `bloquear`), toque / pulsación larga inteligente por texto (`UiNodeMatcher` + respaldo con `dispatchGesture`), dictado en campos enfocados, scroll y lectura de pantalla.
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

En [`releases/VozAgent-v1.2.0-offline-release.apk`](releases/VozAgent-v1.2.0-offline-release.apk) encontrarás el APK Release firmado (`arm64-v8a` + `armeabi-v7a`, con el modelo español Vosk integrado, Escudo Financiero activo por defecto y sin permisos `INTERNET` ni `SYSTEM_ALERT_WINDOW`).

> **Nota para Android 13–15+:** Al instalar APKs fuera de Play Store que utilizan `AccessibilityService`, Android puede pedir activar **Ajustes → Aplicaciones → VozAgent → menú `⋮` → Permitir ajustes restringidos** (o instalar vía `adb install` para evitar restricciones de sideloading).
