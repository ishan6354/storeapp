import argparse
import model_loader
import pipeline
from PIL import Image
from transformers import CLIPTokenizer

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--prompt", type=str, required=True)
    parser.add_argument("--uncond_prompt", type=str, default="") 
    parser.add_argument("--do_cfg", action="store_true")          
    parser.add_argument("--cfg_scale", type=int, default=8)
    parser.add_argument("--strength", type=float, default=0.6)
    parser.add_argument("--sampler", type=str, default="ddpm")
    parser.add_argument("--steps", type=int, default=50)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--model_file", type=str, required=True)
    parser.add_argument("--vocab", type=str, required=True)
    parser.add_argument("--merges", type=str, required=True)
    args = parser.parse_args()

    DEVICE = "cpu"
    tokenizer = CLIPTokenizer(args.vocab, args.merges)
    models = model_loader.preload_models_from_standard_weights(args.model_file, DEVICE)
    input_image = Image.open("./cat.jpg")
    output_image = pipeline.generate(
        prompt=args.prompt,
        uncond_prompt=args.uncond_prompt,
        input_image=input_image,
        strength=args.strength,
        do_cfg=args.do_cfg,
        cfg_scale=args.cfg_scale,
        sampler_name=args.sampler,
        n_inference_steps=args.steps,
        seed=args.seed,
        models=models,
        device=DEVICE,
        idle_device="cpu",
        tokenizer=tokenizer,
    )

    image = Image.fromarray(output_image)
    image.show()

if __name__ == "__main__":
    main()
