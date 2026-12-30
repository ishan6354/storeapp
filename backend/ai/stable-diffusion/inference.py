from pathlib import Path
import argparse

import torch
from PIL import Image
from transformers import CLIPTokenizer

import model_loader
import pipeline


def main():
    parser = argparse.ArgumentParser(
        description="Generate an image from a text prompt using Stable Diffusion."
    )

    parser.add_argument("--prompt", type=str, required=True)
    parser.add_argument("--uncond_prompt", type=str, default="")
    parser.add_argument("--do_cfg", action="store_true")
    parser.add_argument("--cfg_scale", type=float, default=7.5)

    parser.add_argument("--sampler", choices=["ddpm"], default="ddpm")
    parser.add_argument("--steps", type=int, default=50)
    parser.add_argument("--seed", type=int, default=42)

    parser.add_argument(
        "--device",
        choices=["auto", "cpu", "cuda"],
        default="auto",
    )

    parser.add_argument("--model_file", type=str, required=True)
    parser.add_argument("--vocab", type=str, required=True)
    parser.add_argument("--merges", type=str, required=True)

    parser.add_argument(
        "--output_file",
        type=str,
        default="./data/generated-preview.png",
    )

    args = parser.parse_args()

    # Select the requested execution device.
    if args.device == "auto":
        device = "cuda" if torch.cuda.is_available() else "cpu"
    else:
        device = args.device

    if device == "cuda" and not torch.cuda.is_available():
        raise RuntimeError(
            "CUDA was requested, but PyTorch cannot access a CUDA device."
        )

    # FP16 reduces GPU memory usage. Use FP32 on CPU.
    dtype = torch.float16 if device == "cuda" else torch.float32

    # Validate required model and tokenizer files before loading them.
    required_files = {
        "Model checkpoint": args.model_file,
        "Vocabulary": args.vocab,
        "Merges": args.merges,
    }

    for description, file_path in required_files.items():
        if not Path(file_path).is_file():
            raise FileNotFoundError(
                f"{description} file was not found: {file_path}"
            )

    if args.steps < 1 or args.steps > 1000:
        raise ValueError("Steps must be between 1 and 1000.")

    print(f"Device: {device}")
    print(f"Model dtype: {dtype}")
    print("Loading tokenizer...")

    tokenizer = CLIPTokenizer(
        vocab=args.vocab,
        merges=args.merges,
    )

    print("Loading Stable Diffusion models...")

    models = model_loader.preload_models_from_standard_weights(
        args.model_file,
        dtype=dtype,
    )

    print("Generating image...")

    output_image = pipeline.generate(
        prompt=args.prompt,
        uncond_prompt=args.uncond_prompt,
        do_cfg=args.do_cfg,
        cfg_scale=args.cfg_scale,
        sampler_name=args.sampler,
        n_inference_steps=args.steps,
        seed=args.seed,
        models=models,
        device=device,
        idle_device="cpu",
        tokenizer=tokenizer,
        show_progress=True,
    )

    output_path = Path(args.output_file)
    output_path.parent.mkdir(parents=True, exist_ok=True)

    Image.fromarray(output_image).save(output_path)

    print(f"Generation completed: {output_path.resolve()}")


if __name__ == "__main__":
    main()
