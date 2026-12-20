#!/usr/bin/env python3
"""
Generates VozAgent's initial Seed Adaptive Memory (`app/src/main/assets/models/vozagent_seed_memory.json`)
so the app ships with day-1 Few-Shot RAG intelligence (100% offline, < 100 KB, zero Colab wait).
"""

import json
import os


def plan(summary: str, actions: list, confidence: float = 0.92) -> str:
    return json.dumps(
        {
            "summary": summary,
            "confidence": confidence,
            "actions": actions,
        },
        ensure_ascii=False,
        separators=(",", ":"),
    )


def ex(
    idx: int,
    pkg: str,
    app_name: str,
    nodes: list,
    utterance: str,
    summary: str,
    actions: list,
    confidence: float = 0.92,
) -> dict:
    return {
        "id": f"seed_{idx:03d}",
        "timestampMs": 1734700000000 + idx,
        "packageName": pkg,
        "appDisplayName": app_name,
        "visibleNodes": nodes,
        "userUtterance": utterance,
        "expectedSummary": summary,
        "expectedPlanJson": plan(summary, actions, confidence),
        "source": "SEED_INITIAL",
    }


def build_seed_examples():
    examples = []
    i = 1

    # --- WhatsApp: abrir chat, ignorar estados, confirmar envío, cadenas ---
    wa_examples = [
        ("abre whatsapp", "Abrir WhatsApp", [{"type": "open_app", "target": "WhatsApp"}]),
        ("metete a guasap", "Abrir WhatsApp", [{"type": "open_app", "target": "WhatsApp"}]),
        ("busca el chat amor", "Buscar chat Amor", [{"type": "search_in_app", "target": "amor"}]),
        ("entra al chat de alan hijo", "Buscar chat Alan Hijo", [{"type": "search_in_app", "target": "alan hijo"}]),
        ("busca el chat de mama", "Buscar chat Mamá", [{"type": "search_in_app", "target": "mama"}]),
        ("abre la conversacion con carlos", "Buscar chat Carlos", [{"type": "search_in_app", "target": "carlos"}]),
        ("abre whatsapp y busca el chat amor", "Abrir WhatsApp y buscar Amor", [
            {"type": "open_app", "target": "WhatsApp"},
            {"type": "wait", "seconds": 2},
            {"type": "search_in_app", "target": "amor"},
        ]),
        ("entra a wasap y busca a alan hijo", "Abrir WhatsApp y buscar Alan Hijo", [
            {"type": "open_app", "target": "WhatsApp"},
            {"type": "wait", "seconds": 2},
            {"type": "search_in_app", "target": "alan hijo"},
        ]),
        ("escribe hola como estas", "Escribir mensaje", [{"type": "type", "text": "hola como estas", "submit": False}]),
        ("dicta ya voy en camino", "Escribir mensaje", [{"type": "type", "text": "ya voy en camino", "submit": False}]),
        ("envialo", "Enviar mensaje", [{"type": "click", "target": "enviar", "longClick": False}]),
        ("si mandalo", "Enviar mensaje", [{"type": "click", "target": "enviar", "longClick": False}]),
        ("toca la pestana chats", "Tocar pestaña Chats", [{"type": "click", "target": "Chats", "longClick": False}]),
        ("toca llamadas", "Tocar pestaña Llamadas", [{"type": "click", "target": "Llamadas", "longClick": False}]),
        ("baja para ver mas chats", "Deslizar abajo", [{"type": "scroll", "direction": "DOWN"}]),
        ("sube al principio", "Deslizar arriba", [{"type": "scroll", "direction": "UP"}]),
        ("lee los chats en pantalla", "Leer pantalla", [{"type": "read_screen"}]),
        ("vuelve a la lista de chats", "Volver atrás", [{"type": "global_nav", "nav": "BACK"}]),
    ]
    for utt, summ, acts in wa_examples:
        examples.append(ex(i, "com.whatsapp", "WhatsApp", ["Chats", "Novedades", "Llamadas", "Buscar", "Amor", "Alan Hijo"], utt, summ, acts))
        i += 1

    # --- YouTube: buscar video, reproducir, pausar, scroll ---
    yt_examples = [
        ("abre youtube", "Abrir YouTube", [{"type": "open_app", "target": "YouTube"}]),
        ("abre youtube y busca recetas de pasta", "Abrir YouTube y buscar recetas", [
            {"type": "open_app", "target": "YouTube"},
            {"type": "wait", "seconds": 2},
            {"type": "search_in_app", "target": "recetas de pasta"},
        ]),
        ("pon musica relajante", "Buscar música relajante", [{"type": "search_in_app", "target": "musica relajante"}]),
        ("busca noticias de hoy", "Buscar noticias de hoy", [{"type": "search_in_app", "target": "noticias de hoy"}]),
        ("toca omitir anuncio", "Omitir anuncio", [{"type": "click", "target": "Omitir anuncio", "longClick": False}]),
        ("pausa el video", "Pausar video", [{"type": "click", "target": "Pausar", "longClick": False}]),
        ("dale reproducir", "Reproducir video", [{"type": "click", "target": "Reproducir", "longClick": False}]),
        ("baja para ver comentarios", "Deslizar abajo", [{"type": "scroll", "direction": "DOWN"}]),
        ("suscribete al canal", "Tocar Suscribirse", [{"type": "click", "target": "Suscribirse", "longClick": False}]),
    ]
    for utt, summ, acts in yt_examples:
        examples.append(ex(i, "com.google.android.youtube", "YouTube", ["Buscar", "Inicio", "Shorts", "Suscripciones", "Reproducir"], utt, summ, acts))
        i += 1

    # --- Instagram / Messenger / Telegram ---
    social_examples = [
        ("org.telegram.messenger", "Telegram", ["Buscar", "Chats", "Contactos"], "abre telegram y busca a carlos", "Abrir Telegram y buscar Carlos", [
            {"type": "open_app", "target": "Telegram"},
            {"type": "wait", "seconds": 2},
            {"type": "search_in_app", "target": "carlos"},
        ]),
        ("com.instagram.android", "Instagram", ["Inicio", "Buscar", "Reels", "Mensajes"], "entra a mensajes", "Tocar Mensajes", [{"type": "click", "target": "Mensajes", "longClick": False}]),
        ("com.instagram.android", "Instagram", ["Inicio", "Buscar", "Reels", "Mensajes"], "baja el feed", "Deslizar abajo", [{"type": "scroll", "direction": "DOWN"}]),
        ("com.facebook.orca", "Messenger", ["Chats", "Buscar", "Personas"], "busca el chat de laura", "Buscar chat Laura", [{"type": "search_in_app", "target": "laura"}]),
        ("com.spotify.music", "Spotify", ["Inicio", "Buscar", "Tu biblioteca"], "abre spotify y busca shakira", "Abrir Spotify y buscar Shakira", [
            {"type": "open_app", "target": "Spotify"},
            {"type": "wait", "seconds": 2},
            {"type": "search_in_app", "target": "shakira"},
        ]),
        ("com.spotify.music", "Spotify", ["Reproducir", "Pausar", "Siguiente"], "siguiente cancion", "Tocar Siguiente", [{"type": "click", "target": "Siguiente", "longClick": False}]),
    ]
    for pkg, app_name, nodes, utt, summ, acts in social_examples:
        examples.append(ex(i, pkg, app_name, nodes, utt, summ, acts))
        i += 1

    # --- Ajustes / Sistema / Utilidades ---
    sys_examples = [
        ("abre ajustes", "Abrir Ajustes", [{"type": "open_app", "target": "Ajustes"}]),
        ("abre configuracion de wifi", "Abrir ajustes Wi-Fi", [{"type": "open_app", "target": "wifi"}]),
        ("sube el volumen", "Subir volumen", [{"type": "volume", "direction": "UP"}]),
        ("baja el volumen", "Bajar volumen", [{"type": "volume", "direction": "DOWN"}]),
        ("silencia el celular", "Silenciar volumen", [{"type": "volume", "direction": "MUTE"}]),
        ("prende la linterna", "Encender linterna", [{"type": "flashlight", "enabled": True}]),
        ("apaga la linterna", "Apagar linterna", [{"type": "flashlight", "enabled": False}]),
        ("pon una alarma a las seis de la manana", "Alarma 06:00", [{"type": "alarm", "hour": 6, "minute": 0}]),
        ("pon un temporizador de diez minutos", "Temporizador 10 min", [{"type": "timer", "seconds": 600}]),
        ("toma una captura de pantalla", "Captura de pantalla", [{"type": "global_nav", "nav": "SCREENSHOT"}]),
        ("baja las notificaciones", "Abrir notificaciones", [{"type": "global_nav", "nav": "NOTIFICATIONS"}]),
        ("ve al inicio", "Ir al inicio", [{"type": "global_nav", "nav": "HOME"}]),
        ("devuelvete", "Volver atrás", [{"type": "global_nav", "nav": "BACK"}]),
        ("ese no es devuelvete", "Volver atrás", [{"type": "global_nav", "nav": "BACK"}]),
        ("busca en google el clima en bogota", "Buscar en Google", [{"type": "web_search", "target": "el clima en bogota"}]),
        ("llama a mama", "Llamar a Mamá", [{"type": "dial", "target": "mama"}]),
    ]
    for utt, summ, acts in sys_examples:
        examples.append(ex(i, "com.android.settings", "Ajustes", ["Wi-Fi", "Bluetooth", "Pantalla", "Sonido"], utt, summ, acts))
        i += 1

    # --- Casos críticos de Screen Grounding (preguntar en vez de actuar a ciegas) ---
    critical_examples = [
        (
            "com.vozagent.app",
            "VozAgent",
            ["Historial reciente", "Escucha activa", "Comandos"],
            "envialo",
            "Verificar antes de enviar",
            [{
                "type": "ask_user",
                "question": "Sigo dentro de VozAgent y no hay ningún mensaje ni botón de enviar aquí. ¿Quieres que abra WhatsApp primero?",
                "options": ["Abre WhatsApp", "Leer pantalla", "Cancelar"],
            }],
        ),
        (
            "com.google.android.youtube",
            "YouTube",
            ["Reproducir", "Suscribirse", "Comentarios"],
            "enviale hola",
            "Confirmar intención en YouTube",
            [{
                "type": "ask_user",
                "question": "Estás viendo YouTube, no una app de mensajería. ¿Quieres abrir WhatsApp para enviar «hola» o buscar «hola» aquí en YouTube?",
                "options": ["Abre WhatsApp", "Busca hola aquí", "Cancelar"],
            }],
        ),
        (
            "com.android.settings",
            "Ajustes",
            ["Red e internet", "Batería", "Accesibilidad"],
            "que puedo hacer aqui",
            "Ofrecer opciones reales de pantalla",
            [{
                "type": "ask_user",
                "question": "En Ajustes veo Red e internet, Batería y Accesibilidad. ¿Cuál quieres abrir?",
                "options": ["Red e internet", "Batería", "Accesibilidad"],
            }],
        ),
    ]
    for pkg, app_name, nodes, utt, summ, acts in critical_examples:
        examples.append(ex(i, pkg, app_name, nodes, utt, summ, acts, confidence=0.95))
        i += 1

    return examples


def main():
    output = "app/src/main/assets/models/vozagent_seed_memory.json"
    os.makedirs(os.path.dirname(output), exist_ok=True)
    examples = build_seed_examples()
    with open(output, "w", encoding="utf-8") as f:
        json.dump(examples, f, ensure_ascii=False, separators=(",", ":"))
    size_kb = os.path.getsize(output) / 1024.0
    print(f"Exported {len(examples)} seed RAG examples -> {output} ({size_kb:.1f} KB)")


if __name__ == "__main__":
    main()
