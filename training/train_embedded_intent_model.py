#!/usr/bin/env python3
"""
VozAgent Offline Embedded Intent Classifier Trainer (100% pure Python, zero external deps).

Trains a lightweight Multinomial Logistic Regression (Softmax) model over:
  - Word unigrams + bigrams
  - Character 3-grams + 4-grams (robust to Spanish STT phonetic errors & typos)
with L2 regularization and TF-IDF weighting.

Optionally merges the user's own exported Adaptive Memory JSONL dataset
(`--user-jsonl vozagent_dataset.jsonl`) so the model learns the user's personal phrasing!

Output: `app/src/main/assets/models/vozagent_intent_model.json` (< 300 KB, bundled inside the APK).
"""

import argparse
import json
import math
import os
import random
import re
import unicodedata
from collections import Counter, defaultdict

INTENTS = [
    "OPEN_APP",
    "OPEN_AND_SEARCH",
    "SEARCH_IN_APP",
    "CLICK_ELEMENT",
    "TYPE_TEXT",
    "SEND_MESSAGE",
    "SCROLL_DOWN",
    "SCROLL_UP",
    "NAV_BACK",
    "NAV_HOME",
    "READ_SCREEN",
    "WEB_SEARCH",
    "CALL_CONTACT",
    "END_SESSION",
    "ASK_CLARIFICATION",
]

# Curated Spanish dataset (including Colombian/Latin American phrasing & common STT errors)
BASE_DATASET = [
    # OPEN_APP
    ("abre whatsapp", "OPEN_APP"),
    ("abrir whatsapp", "OPEN_APP"),
    ("abre el whatsapp", "OPEN_APP"),
    ("abre wasap", "OPEN_APP"),
    ("abre guasap", "OPEN_APP"),
    ("metete a whatsapp", "OPEN_APP"),
    ("entra a whatsapp", "OPEN_APP"),
    ("quiero abrir whatsapp", "OPEN_APP"),
    ("abre youtube", "OPEN_APP"),
    ("pon youtube", "OPEN_APP"),
    ("entra a instagram", "OPEN_APP"),
    ("abre telegram", "OPEN_APP"),
    ("abre la camara", "OPEN_APP"),
    ("abre ajustes", "OPEN_APP"),
    ("abre configuracion", "OPEN_APP"),
    ("abre google maps", "OPEN_APP"),
    ("abre spotify", "OPEN_APP"),
    ("abre gmail", "OPEN_APP"),
    ("abre el correo", "OPEN_APP"),
    ("abre contactos", "OPEN_APP"),
    ("abre calendario", "OPEN_APP"),
    ("abre calculadora", "OPEN_APP"),
    ("abre tik tok", "OPEN_APP"),
    ("abre facebook", "OPEN_APP"),
    ("abre messenger", "OPEN_APP"),
    ("lanzar chrome", "OPEN_APP"),
    ("inicia notas", "OPEN_APP"),
    ("puedes abrir spotify", "OPEN_APP"),
    ("necesito entrar a telegram", "OPEN_APP"),
    ("ve a la aplicacion de musica", "OPEN_APP"),

    # SEARCH_IN_APP
    ("busca el chat amor", "SEARCH_IN_APP"),
    ("buscar el chat de amor", "SEARCH_IN_APP"),
    ("busca el chat alan hijo", "SEARCH_IN_APP"),
    ("buscar chat de mama", "SEARCH_IN_APP"),
    ("entra al chat de alan", "SEARCH_IN_APP"),
    ("metete al chat de amor", "SEARCH_IN_APP"),
    ("abre el chat de carlos", "SEARCH_IN_APP"),
    ("abre la conversacion con maria", "SEARCH_IN_APP"),
    ("quiero entrar al chat de papa", "SEARCH_IN_APP"),
    ("busca a juan en los chats", "SEARCH_IN_APP"),
    ("encuentra el chat del trabajo", "SEARCH_IN_APP"),
    ("busca a mi esposa", "SEARCH_IN_APP"),
    ("busca el contacto pedro", "SEARCH_IN_APP"),
    ("busca el grupo familia", "SEARCH_IN_APP"),
    ("entra a la conversacion de oficina", "SEARCH_IN_APP"),
    ("busca el video de recetas", "SEARCH_IN_APP"),
    ("buscar musica relajante aqui", "SEARCH_IN_APP"),
    ("busca el correo de factura", "SEARCH_IN_APP"),
    ("buscar en esta app alan", "SEARCH_IN_APP"),
    ("filtrar por carlos", "SEARCH_IN_APP"),
    ("ubica el chat de laura", "SEARCH_IN_APP"),
    ("localiza a andres", "SEARCH_IN_APP"),
    ("quiero ver el chat de amor", "SEARCH_IN_APP"),
    ("busca el canal de noticias", "SEARCH_IN_APP"),
    ("busca la cancion de shakira", "SEARCH_IN_APP"),
    ("busca el perfil de camilo", "SEARCH_IN_APP"),
    ("encuentra a sofia", "SEARCH_IN_APP"),
    ("abre el chat que dice amor", "SEARCH_IN_APP"),

    # CLICK_ELEMENT
    ("toca el boton aceptar", "CLICK_ELEMENT"),
    ("pulsa continuar", "CLICK_ELEMENT"),
    ("presiona siguiente", "CLICK_ELEMENT"),
    ("dale clic a guardar", "CLICK_ELEMENT"),
    ("picale a chats", "CLICK_ELEMENT"),
    ("picale donde dice configuracion", "CLICK_ELEMENT"),
    ("selecciona el primero", "CLICK_ELEMENT"),
    ("escoge la opcion dos", "CLICK_ELEMENT"),
    ("oprime permitir", "CLICK_ELEMENT"),
    ("toca donde dice perfil", "CLICK_ELEMENT"),
    ("haz clic en descargar", "CLICK_ELEMENT"),
    ("dale en reproducir", "CLICK_ELEMENT"),
    ("toca pausar", "CLICK_ELEMENT"),
    ("metete donde dice promociones", "CLICK_ELEMENT"),
    ("entra en notificaciones", "CLICK_ELEMENT"),
    ("abre esa opcion de seguridad", "CLICK_ELEMENT"),
    ("toca la pestana chats", "CLICK_ELEMENT"),
    ("pulsa el icono de camara", "CLICK_ELEMENT"),
    ("dale a confirmar", "CLICK_ELEMENT"),
    ("presiona el boton verde", "CLICK_ELEMENT"),
    ("toca archivar", "CLICK_ELEMENT"),
    ("selecciona compartir", "CLICK_ELEMENT"),
    ("toca responder", "CLICK_ELEMENT"),
    ("dale a omitir anuncio", "CLICK_ELEMENT"),
    ("picale al boton de buscar", "CLICK_ELEMENT"),

    # TYPE_TEXT
    ("escribe hola como estas", "TYPE_TEXT"),
    ("escribir ya voy llegando", "TYPE_TEXT"),
    ("dicta nos vemos a las cinco", "TYPE_TEXT"),
    ("dictar te quiero mucho", "TYPE_TEXT"),
    ("pon en el mensaje estoy en camino", "TYPE_TEXT"),
    ("redacta buenos dias familia", "TYPE_TEXT"),
    ("anota comprar leche y pan", "TYPE_TEXT"),
    ("escribele que llego en diez minutos", "TYPE_TEXT"),
    ("escribe gracias por avisar", "TYPE_TEXT"),
    ("ponle hola amor", "TYPE_TEXT"),
    ("digita mi direccion es calle diez", "TYPE_TEXT"),
    ("quiero escribir un mensaje que diga hola", "TYPE_TEXT"),
    ("coloca el texto ya sali de casa", "TYPE_TEXT"),
    ("escribe ok perfecto", "TYPE_TEXT"),
    ("dictame el texto nos vemos manana", "TYPE_TEXT"),
    ("escribe te llamo luego", "TYPE_TEXT"),
    ("pon estoy ocupado ahora", "TYPE_TEXT"),
    ("redacta un correo diciendo gracias", "TYPE_TEXT"),
    ("escribele feliz cumpleanos", "TYPE_TEXT"),
    ("anota reunion a las tres", "TYPE_TEXT"),

    # SEND_MESSAGE
    ("envialo", "SEND_MESSAGE"),
    ("enviar", "SEND_MESSAGE"),
    ("manda el mensaje", "SEND_MESSAGE"),
    ("mandalo ya", "SEND_MESSAGE"),
    ("dale enviar", "SEND_MESSAGE"),
    ("enviar mensaje", "SEND_MESSAGE"),
    ("envia eso", "SEND_MESSAGE"),
    ("si envialo", "SEND_MESSAGE"),
    ("listo mandalo", "SEND_MESSAGE"),
    ("despacha el mensaje", "SEND_MESSAGE"),
    ("enviale ese mensaje", "SEND_MESSAGE"),
    ("toca enviar ahora", "SEND_MESSAGE"),
    ("manda eso de una vez", "SEND_MESSAGE"),
    ("confirmo enviar", "SEND_MESSAGE"),
    ("dale al boton de enviar", "SEND_MESSAGE"),
    ("envia la respuesta", "SEND_MESSAGE"),
    ("mandar ahora", "SEND_MESSAGE"),
    ("puedes enviarlo", "SEND_MESSAGE"),

    # SCROLL_DOWN
    ("baja", "SCROLL_DOWN"),
    ("baja un poco", "SCROLL_DOWN"),
    ("baja un poquito", "SCROLL_DOWN"),
    ("desliza hacia abajo", "SCROLL_DOWN"),
    ("desplaza hacia abajo", "SCROLL_DOWN"),
    ("sigue bajando", "SCROLL_DOWN"),
    ("muestra mas abajo", "SCROLL_DOWN"),
    ("haz scroll abajo", "SCROLL_DOWN"),
    ("ve mas abajo", "SCROLL_DOWN"),
    ("baja la pantalla", "SCROLL_DOWN"),
    ("desliza abajo", "SCROLL_DOWN"),
    ("quiero ver lo de abajo", "SCROLL_DOWN"),
    ("baja otro poco", "SCROLL_DOWN"),
    ("avanza hacia abajo", "SCROLL_DOWN"),

    # SCROLL_UP
    ("sube", "SCROLL_UP"),
    ("sube un poco", "SCROLL_UP"),
    ("sube un poquito", "SCROLL_UP"),
    ("desliza hacia arriba", "SCROLL_UP"),
    ("desplaza hacia arriba", "SCROLL_UP"),
    ("sigue subiendo", "SCROLL_UP"),
    ("muestra mas arriba", "SCROLL_UP"),
    ("haz scroll arriba", "SCROLL_UP"),
    ("ve mas arriba", "SCROLL_UP"),
    ("sube la pantalla", "SCROLL_UP"),
    ("desliza arriba", "SCROLL_UP"),
    ("devuelvete hacia arriba", "SCROLL_UP"),
    ("sube al principio", "SCROLL_UP"),
    ("sube otro poco", "SCROLL_UP"),

    # NAV_BACK
    ("atras", "NAV_BACK"),
    ("volver", "NAV_BACK"),
    ("vuelve atras", "NAV_BACK"),
    ("regresa", "NAV_BACK"),
    ("regresar a la pantalla anterior", "NAV_BACK"),
    ("devuelvete", "NAV_BACK"),
    ("ese no es devuelvete", "NAV_BACK"),
    ("sal de aqui", "NAV_BACK"),
    ("cierra esta vista", "NAV_BACK"),
    ("retrocede", "NAV_BACK"),
    ("ir atras", "NAV_BACK"),
    ("volver atras", "NAV_BACK"),
    ("echate para atras", "NAV_BACK"),
    ("no quiero esto regresa", "NAV_BACK"),

    # NAV_HOME
    ("inicio", "NAV_HOME"),
    ("ve al inicio", "NAV_HOME"),
    ("ir a la pantalla principal", "NAV_HOME"),
    ("pantalla de inicio", "NAV_HOME"),
    ("ve al escritorio", "NAV_HOME"),
    ("minimiza esto", "NAV_HOME"),
    ("sal al menu principal", "NAV_HOME"),
    ("llévame al inicio", "NAV_HOME"),
    ("home", "NAV_HOME"),
    ("volver al inicio", "NAV_HOME"),
    ("cierra y ve al inicio", "NAV_HOME"),

    # READ_SCREEN
    ("lee la pantalla", "READ_SCREEN"),
    ("leer pantalla", "READ_SCREEN"),
    ("que hay en pantalla", "READ_SCREEN"),
    ("que ves en la pantalla", "READ_SCREEN"),
    ("que dice ahi", "READ_SCREEN"),
    ("describeme la pantalla", "READ_SCREEN"),
    ("que opciones hay", "READ_SCREEN"),
    ("dime que sale en pantalla", "READ_SCREEN"),
    ("que botones ves", "READ_SCREEN"),
    ("en que pantalla estoy", "READ_SCREEN"),
    ("cuentame que hay abierto", "READ_SCREEN"),
    ("leeme lo que aparece", "READ_SCREEN"),
    ("que aparece ahi", "READ_SCREEN"),

    # WEB_SEARCH
    ("busca en google el clima hoy", "WEB_SEARCH"),
    ("buscar en internet recetas de pasta", "WEB_SEARCH"),
    ("busca en la web precio del dolar", "WEB_SEARCH"),
    ("googlea farmacias cercanas", "WEB_SEARCH"),
    ("investiga en internet como hacer arepas", "WEB_SEARCH"),
    ("busca noticias de colombia en google", "WEB_SEARCH"),
    ("quiero buscar en google resultados de futbol", "WEB_SEARCH"),
    ("busca en internet quien gano el partido", "WEB_SEARCH"),
    ("busca en la web horario de bancos", "WEB_SEARCH"),
    ("buscar en google restaurantes cerca", "WEB_SEARCH"),
    ("consulta en internet clima en bogota", "WEB_SEARCH"),
    ("busca en chrome vuelos baratos", "WEB_SEARCH"),

    # CALL_CONTACT
    ("llama a mama", "CALL_CONTACT"),
    ("llamar a papa", "CALL_CONTACT"),
    ("haz una llamada a carlos", "CALL_CONTACT"),
    ("marca al trescientos doce", "CALL_CONTACT"),
    ("marcar a mi esposa", "CALL_CONTACT"),
    ("llamale a pedro", "CALL_CONTACT"),
    ("quiero llamar a alan", "CALL_CONTACT"),
    ("marca el numero de emergencia", "CALL_CONTACT"),
    ("pon una llamada con laura", "CALL_CONTACT"),
    ("comunicame con andres", "CALL_CONTACT"),
    ("llama a la oficina", "CALL_CONTACT"),

    # END_SESSION
    ("listo gracias", "END_SESSION"),
    ("eso es todo", "END_SESSION"),
    ("terminamos", "END_SESSION"),
    ("nada mas gracias", "END_SESSION"),
    ("hasta luego agente", "END_SESSION"),
    ("adios", "END_SESSION"),
    ("deja de escuchar", "END_SESSION"),
    ("ya termine", "END_SESSION"),
    ("gracias por todo listo", "END_SESSION"),
    ("pausa la escucha", "END_SESSION"),
    ("duerme agente", "END_SESSION"),
    ("no necesito nada mas", "END_SESSION"),

    # ASK_CLARIFICATION (vague / conversational / needs critical screen check)
    ("que hago ahora", "ASK_CLARIFICATION"),
    ("no se que hacer aqui", "ASK_CLARIFICATION"),
    ("ayudame con esta pantalla", "ASK_CLARIFICATION"),
    ("esto no era lo que queria", "ASK_CLARIFICATION"),
    ("espera un momento", "ASK_CLARIFICATION"),
    ("creo que te equivocaste", "ASK_CLARIFICATION"),
    ("eso no es lo que te pedi", "ASK_CLARIFICATION"),
    ("que podemos hacer aqui", "ASK_CLARIFICATION"),
    ("revisa bien la pantalla", "ASK_CLARIFICATION"),
    ("fijate bien antes de tocar", "ASK_CLARIFICATION"),
    ("no hagas nada todavia", "ASK_CLARIFICATION"),
    ("dame opciones", "ASK_CLARIFICATION"),
    ("espera no toques nada", "ASK_CLARIFICATION"),
    ("esto no coincide", "ASK_CLARIFICATION"),
    ("no era eso ayudame", "ASK_CLARIFICATION"),

    # Extra natural Colombian/Latin variations for higher generalization
    ("abre la app de whatsapp", "OPEN_APP"),
    ("abre la app de youtube", "OPEN_APP"),
    ("abre la aplicacion de ajustes", "OPEN_APP"),
    ("abre spotify por favor", "OPEN_APP"),
    ("abre instagram por favor", "OPEN_APP"),
    ("entra a youtube", "OPEN_APP"),
    ("entra a configuracion", "OPEN_APP"),
    ("busca el chat amorcito", "SEARCH_IN_APP"),
    ("busca el chat de mama", "SEARCH_IN_APP"),
    ("busca el chat de papa", "SEARCH_IN_APP"),
    ("busca el chat de alan", "SEARCH_IN_APP"),
    ("entra al chat de juan", "SEARCH_IN_APP"),
    ("entra al chat de maria", "SEARCH_IN_APP"),
    ("abre el chat amor", "SEARCH_IN_APP"),
    ("abre el chat alan hijo", "SEARCH_IN_APP"),
    ("toca el boton de chats", "CLICK_ELEMENT"),
    ("toca el boton continuar", "CLICK_ELEMENT"),
    ("toca la opcion guardar", "CLICK_ELEMENT"),
    ("pulsa el boton aceptar", "CLICK_ELEMENT"),
    ("picale al primero", "CLICK_ELEMENT"),
    ("picale al segundo", "CLICK_ELEMENT"),
    ("dale clic al boton siguiente", "CLICK_ELEMENT"),
    ("escribe hola amor como estas", "TYPE_TEXT"),
    ("escribe ya llego en cinco", "TYPE_TEXT"),
    ("dicta hola buenos dias", "TYPE_TEXT"),
    ("dicta estoy ocupado te llamo despues", "TYPE_TEXT"),
    ("envia el mensaje ahora", "SEND_MESSAGE"),
    ("mandalo por favor", "SEND_MESSAGE"),
    ("dale a enviar mensaje", "SEND_MESSAGE"),
    ("si envia el mensaje", "SEND_MESSAGE"),
    ("baja mas la pantalla", "SCROLL_DOWN"),
    ("desliza hacia abajo por favor", "SCROLL_DOWN"),
    ("sube mas la pantalla", "SCROLL_UP"),
    ("desliza hacia arriba por favor", "SCROLL_UP"),
    ("vuelve atras por favor", "NAV_BACK"),
    ("devuelvete a la pantalla anterior", "NAV_BACK"),
    ("ve a la pantalla de inicio", "NAV_HOME"),
    ("regresa al inicio del celular", "NAV_HOME"),
    ("lee lo que hay en pantalla", "READ_SCREEN"),
    ("dime que ves en pantalla", "READ_SCREEN"),
    ("busca en google recetas faciles", "WEB_SEARCH"),
    ("busca en internet noticias de hoy", "WEB_SEARCH"),
    ("llama a mi mama", "CALL_CONTACT"),
    ("llama a mi esposa", "CALL_CONTACT"),
    ("listo muchas gracias", "END_SESSION"),
    ("eso es todo gracias", "END_SESSION"),

    # OPEN_AND_SEARCH (chained open app + search/chat)
    ("abre whatsapp y busca el chat amor", "OPEN_AND_SEARCH"),
    ("abre whatsapp y busca a alan hijo", "OPEN_AND_SEARCH"),
    ("abre guasap y busca a mama", "OPEN_AND_SEARCH"),
    ("metete a wasap y ubica a amor", "OPEN_AND_SEARCH"),
    ("entra a whatsapp y busca el chat de carlos", "OPEN_AND_SEARCH"),
    ("abre youtube y busca recetas de pasta", "OPEN_AND_SEARCH"),
    ("metete a youtube y pon musica relajante", "OPEN_AND_SEARCH"),
    ("entra a youtube y busca noticias de colombia", "OPEN_AND_SEARCH"),
    ("abre spotify y busca shakira", "OPEN_AND_SEARCH"),
    ("abre telegram y busca a juan", "OPEN_AND_SEARCH"),
    ("abre instagram y busca a maria", "OPEN_AND_SEARCH"),
    ("entra a messenger y busca a laura", "OPEN_AND_SEARCH"),
    ("abre contactos y busca a pedro", "OPEN_AND_SEARCH"),
    ("abre gmail y busca factura", "OPEN_AND_SEARCH"),
    ("abre ajustes y busca bluetooth", "OPEN_AND_SEARCH"),
    ("ve a whatsapp y abre el chat de papa", "OPEN_AND_SEARCH"),
    ("pon youtube y busca videos de cocina", "OPEN_AND_SEARCH"),
    ("abre whatsapp busca el chat amor", "OPEN_AND_SEARCH"),
    ("abre youtube busca musica", "OPEN_AND_SEARCH"),
]


def normalize_es(text: str) -> str:
    text = text.lower().strip()
    nfd = unicodedata.normalize("NFD", text)
    # Keep ñ, strip other accents
    out = []
    for ch in nfd:
        if unicodedata.category(ch) == "Mn":
            continue
        out.append(ch)
    cleaned = "".join(out)
    cleaned = re.sub(r"[^a-z0-9\s]", " ", cleaned)
    cleaned = re.sub(r"\s+", " ", cleaned).strip()
    return cleaned


def extract_features(raw_text: str) -> Counter:
    norm = normalize_es(raw_text)
    feats = Counter()
    if not norm:
        return feats

    words = norm.split()
    for w in words:
        feats[f"w:{w}"] += 1.0
    for i in range(len(words) - 1):
        feats[f"bg:{words[i]}_{words[i+1]}"] += 1.2

    padded = f"^{norm}$"
    for n in (3, 4):
        if len(padded) >= n:
            for i in range(len(padded) - n + 1):
                gram = padded[i : i + n]
                if gram.strip():
                    feats[f"c{n}:{gram}"] += 0.35

    return feats


def map_user_jsonl_action_to_intent(plan_json_str: str):
    try:
        obj = json.loads(plan_json_str)
        actions = obj.get("actions", [])
        if not actions:
            return None
        first_type = actions[0].get("type", "")
        mapping = {
            "open_app": "OPEN_APP",
            "search_in_app": "SEARCH_IN_APP",
            "click": "CLICK_ELEMENT",
            "type_text": "TYPE_TEXT",
            "scroll": "SCROLL_DOWN" if actions[0].get("direction") == "down" else "SCROLL_UP",
            "global_nav": "NAV_HOME" if actions[0].get("action") == "home" else "NAV_BACK",
            "read_screen": "READ_SCREEN",
            "web_search": "WEB_SEARCH",
            "dial": "CALL_CONTACT",
            "ask_user": "ASK_CLARIFICATION",
        }
        return mapping.get(first_type)
    except Exception:
        return None


def load_user_jsonl(path: str):
    extra = []
    if not path or not os.path.exists(path):
        return extra
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                row = json.loads(line)
                utterance = row.get("utterance", "").strip()
                plan_json = row.get("expected_plan_json", "")
                intent = map_user_jsonl_action_to_intent(plan_json)
                if utterance and intent in INTENTS:
                    # Repeat user examples 2x so personal phrasing has higher weight
                    extra.append((utterance, intent))
                    extra.append((utterance, intent))
            except Exception:
                continue
    return extra


def train_softmax_model(samples, epochs=120, lr=0.45, l2=1e-4, max_vocab=1400):
    num_classes = len(INTENTS)
    intent_to_idx = {name: idx for idx, name in enumerate(INTENTS)}

    # Build document frequency & vocabulary
    doc_freq = Counter()
    extracted = []
    for text, label in samples:
        feats = extract_features(text)
        extracted.append((feats, intent_to_idx[label]))
        for k in feats.keys():
            doc_freq[k] += 1

    # Keep word/bigram features and most informative char n-grams up to max_vocab
    n_docs = len(samples)
    vocab_items = sorted(
        doc_freq.items(),
        key=lambda kv: (
            0 if kv[0].startswith(("w:", "bg:")) else 1,
            -kv[1],
            kv[0],
        ),
    )[:max_vocab]

    vocab = {feat: idx for idx, (feat, _) in enumerate(vocab_items)}
    idf = [math.log((n_docs + 1.0) / (doc_freq[feat] + 1.0)) + 1.0 for feat, _ in vocab_items]

    # Convert samples to L2-normalized sparse TF-IDF vectors
    vectors = []
    for feats, y in extracted:
        vec = {}
        sq_norm = 0.0
        for k, tf in feats.items():
            idx = vocab.get(k)
            if idx is not None:
                val = tf * idf[idx]
                vec[idx] = val
                sq_norm += val * val
        if sq_norm > 0.0:
            inv_norm = 1.0 / math.sqrt(sq_norm)
            for idx in vec:
                vec[idx] *= inv_norm
        vectors.append((vec, y))

    # Weights: [num_classes][vocab_size], bias: [num_classes]
    v_size = len(vocab)
    weights = [[0.0] * v_size for _ in range(num_classes)]
    bias = [0.0] * num_classes

    rng = random.Random(42)
    indices = list(range(len(vectors)))

    for epoch in range(epochs):
        rng.shuffle(indices)
        step_lr = lr / (1.0 + 0.015 * epoch)
        for i in indices:
            vec, y_true = vectors[i]
            logits = [bias[c] for c in range(num_classes)]
            for f_idx, f_val in vec.items():
                for c in range(num_classes):
                    logits[c] += weights[c][f_idx] * f_val

            max_logit = max(logits)
            exps = [math.exp(l - max_logit) for l in logits]
            sum_exp = sum(exps)
            probs = [e / sum_exp for e in exps]

            for c in range(num_classes):
                grad = probs[c] - (1.0 if c == y_true else 0.0)
                bias[c] -= step_lr * grad
                w_c = weights[c]
                for f_idx, f_val in vec.items():
                    w_c[f_idx] -= step_lr * (grad * f_val + l2 * w_c[f_idx])

    return vocab_items, idf, weights, bias


def predict(text, vocab, idf, weights, bias):
    feats = extract_features(text)
    vec = {}
    sq_norm = 0.0
    for k, tf in feats.items():
        idx = vocab.get(k)
        if idx is not None:
            val = tf * idf[idx]
            vec[idx] = val
            sq_norm += val * val
    if sq_norm > 0.0:
        inv_norm = 1.0 / math.sqrt(sq_norm)
        for idx in vec:
            vec[idx] *= inv_norm

    logits = [bias[c] for c in range(len(INTENTS))]
    for f_idx, f_val in vec.items():
        for c in range(len(INTENTS)):
            logits[c] += weights[c][f_idx] * f_val
    max_l = max(logits)
    exps = [math.exp(l - max_l) for l in logits]
    sum_e = sum(exps)
    probs = [e / sum_e for e in exps]
    best_c = max(range(len(INTENTS)), key=lambda c: probs[c])
    return INTENTS[best_c], probs[best_c]


def evaluate_kfold(samples, k=5):
    rng = random.Random(42)
    shuffled = list(samples)
    rng.shuffle(shuffled)
    fold_size = len(shuffled) // k
    correct = 0
    total = 0
    for fold in range(k):
        start = fold * fold_size
        end = start + fold_size if fold < k - 1 else len(shuffled)
        val = shuffled[start:end]
        train = shuffled[:start] + shuffled[end:]
        vocab_items, idf, weights, bias = train_softmax_model(train, epochs=90)
        vocab = {feat: idx for idx, (feat, _) in enumerate(vocab_items)}
        for text, y_true in val:
            y_pred, _ = predict(text, vocab, idf, weights, bias)
            if y_pred == y_true:
                correct += 1
            total += 1
    return correct / max(total, 1)


def export_model(output_path, vocab_items, idf, weights, bias, cv_accuracy, n_samples):
    os.makedirs(os.path.dirname(output_path), exist_ok=True)
    # Sparse/rounded weight export to keep APK asset tiny (< 250 KB)
    sparse_weights = []
    for c in range(len(INTENTS)):
        row = {}
        for f_idx, w_val in enumerate(weights[c]):
            if abs(w_val) >= 0.035:
                row[str(f_idx)] = round(w_val, 4)
        sparse_weights.append(row)

    payload = {
        "modelVersion": "vozagent-intent-es-v1",
        "trainedSamples": n_samples,
        "cvAccuracy": round(cv_accuracy, 4),
        "intents": INTENTS,
        "vocab": [feat for feat, _ in vocab_items],
        "idf": [round(v, 4) for v in idf],
        "bias": [round(b, 4) for b in bias],
        "weights": sparse_weights,
    }
    with open(output_path, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False, separators=(",", ":"))
    size_kb = os.path.getsize(output_path) / 1024.0
    print(f"Exported model -> {output_path} ({size_kb:.1f} KB, vocab={len(vocab_items)}, 5-fold CV acc={cv_accuracy*100:.1f}%)")


def main():
    parser = argparse.ArgumentParser(description="Train VozAgent offline embedded intent classifier.")
    parser.add_argument("--user-jsonl", default="", help="Optional exported Adaptive Memory JSONL file.")
    parser.add_argument(
        "--output",
        default="app/src/main/assets/models/vozagent_intent_model.json",
        help="Destination asset path inside Android APK.",
    )
    args = parser.parse_args()

    samples = list(BASE_DATASET)
    extra = load_user_jsonl(args.user_jsonl)
    if extra:
        print(f"Merged {len(extra)} weighted personal examples from {args.user_jsonl}")
        samples.extend(extra)

    cv_acc = evaluate_kfold(samples, k=5)
    vocab_items, idf, weights, bias = train_softmax_model(samples, epochs=130)
    export_model(args.output, vocab_items, idf, weights, bias, cv_acc, len(samples))


if __name__ == "__main__":
    main()
