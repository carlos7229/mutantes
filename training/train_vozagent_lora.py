#!/usr/bin/env python3
"""
VozAgent — Script GRATUITO de Fine-Tuning LoRA (Google Colab T4 / PC local)
===========================================================================
Entrena un adaptador LoRA personalizado sobre Gemma 2 2B / Gemma 3 1B usando
el dataset `.jsonl` exportado directamente desde VozAgent (Ajustes -> Exportar dataset).

100% gratuito y compatible con MediaPipe LLM Inference (`setLoraPath`) en Android.

Uso en Google Colab (GPU T4 gratis):
  1. Sube tu archivo `vozagent-training-dataset.jsonl` exportado desde el celular.
  2. Instala dependencias:
     !pip install -q torch transformers peft trl datasets accelerate bitsandbytes
  3. Ejecuta:
     !python train_vozagent_lora.py --dataset vozagent-training-dataset.jsonl --output ./vozagent_lora_out
  4. Convierte el adaptador LoRA a formato MediaPipe (`.bin` / `.tflite`) con:
     `ai-edge-torch` o `mediapipe.tasks.python.genai.converter` y cárgalo en
     VozAgent -> Ajustes -> Cerebro IA Local -> Cargar adaptador LoRA (.bin).
"""

import argparse
import json
from pathlib import Path


def load_vozagent_jsonl(dataset_path: Path):
    rows = []
    with dataset_path.open("r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            item = json.loads(line)
            messages = item.get("messages", [])
            if len(messages) >= 3:
                sys_msg = messages[0]["content"]
                user_msg = messages[1]["content"]
                asst_msg = messages[2]["content"]
                text = (
                    f"<start_of_turn>user\n{sys_msg}\n\n{user_msg}<end_of_turn>\n"
                    f"<start_of_turn>model\n{asst_msg}<end_of_turn>"
                )
                rows.append({"text": text})
    return rows


def main():
    parser = argparse.ArgumentParser(description="Fine-tune a free Gemma LoRA adapter for VozAgent.")
    parser.add_argument("--dataset", required=True, help="Path to exported vozagent-training-dataset.jsonl")
    parser.add_argument("--base-model", default="google/gemma-3-1b-it", help="HuggingFace open-weights base model")
    parser.add_argument("--output", default="./vozagent_lora_adapter", help="Output directory for LoRA weights")
    parser.add_argument("--epochs", type=int, default=3, help="Number of training epochs")
    parser.add_argument("--lora-rank", type=int, default=8, choices=[4, 8, 16], help="MediaPipe-compatible LoRA rank")
    parser.add_argument("--lr", type=float, default=2e-4, help="Learning rate")
    args = parser.parse_args()

    dataset_path = Path(args.dataset)
    if not dataset_path.exists():
        raise FileNotFoundError(f"Dataset not found: {dataset_path}")

    rows = load_vozagent_jsonl(dataset_path)
    if len(rows) < 5:
        print(f"[Aviso] Solo hay {len(rows)} ejemplos. Recomendado >= 30 ejemplos para mejor generalización.")

    from datasets import Dataset
    from peft import LoraConfig
    from transformers import AutoModelForCausalLM, AutoTokenizer
    from trl import SFTConfig, SFTTrainer
    import torch

    print(f"Cargando modelo base gratuito: {args.base_model} ({len(rows)} ejemplos de VozAgent)...")
    tokenizer = AutoTokenizer.from_pretrained(args.base_model)
    if tokenizer.pad_token is None:
        tokenizer.pad_token = tokenizer.eos_token

    model = AutoModelForCausalLM.from_pretrained(
        args.base_model,
        torch_dtype=torch.bfloat16 if torch.cuda.is_available() else torch.float32,
        device_map="auto",
    )

    lora_config = LoraConfig(
        r=args.lora_rank,
        lora_alpha=args.lora_rank * 2,
        lora_dropout=0.05,
        bias="none",
        task_type="CAUSAL_LM",
        target_modules=["q_proj", "k_proj", "v_proj", "o_proj"],
    )

    train_dataset = Dataset.from_list(rows)
    sft_config = SFTConfig(
        output_dir=args.output,
        num_train_epochs=args.epochs,
        per_device_train_batch_size=2,
        gradient_accumulation_steps=4,
        learning_rate=args.lr,
        logging_steps=5,
        save_strategy="epoch",
        dataset_text_field="text",
        max_seq_length=1024,
        bf16=torch.cuda.is_available(),
    )

    trainer = SFTTrainer(
        model=model,
        train_dataset=train_dataset,
        peft_config=lora_config,
        processing_class=tokenizer,
        args=sft_config,
    )

    trainer.train()
    trainer.save_model(args.output)
    print(f"\n[OK] Adaptador LoRA guardado en: {args.output}")
    print("Siguiente paso: convierte el adaptador a MediaPipe LoRA (.bin) e impórtalo en VozAgent -> Ajustes.")


if __name__ == "__main__":
    main()
