import torch
import numpy as np

from tqdm import tqdm
from ddpm import DDPMSampler


# Stable Diffusion 1.5 generates 512x512 images.
WIDTH = 512
HEIGHT = 512

LATENTS_WIDTH = WIDTH // 8
LATENTS_HEIGHT = HEIGHT // 8

MAX_INFERENCE_STEPS = 1000


def generate(
    prompt,
    uncond_prompt="",
    do_cfg=True,
    cfg_scale=7.5,
    sampler_name="ddpm",
    n_inference_steps=50,
    models=None,
    seed=None,
    device="cpu",
    idle_device="cpu",
    tokenizer=None,
    show_progress=False,
):
    """
    Generates an image exclusively from a text prompt.

    Pipeline:

        Text prompt
            |
            v
        CLIP text encoder
            |
            v
        Random latent noise
            |
            v
        Diffusion U-Net
            |
            v
        DDPM reverse sampling
            |
            v
        VAE decoder
            |
            v
        Generated RGB image

    No existing image is accepted or modified.

    Models are moved individually between the execution device
    and idle device to reduce peak GPU memory usage.
    """

    if not isinstance(prompt, str) or not prompt.strip():
        raise ValueError("A non-empty text prompt is required.")

    if models is None:
        raise ValueError("Model components are required.")

    if tokenizer is None:
        raise ValueError("A CLIP tokenizer is required.")

    if n_inference_steps < 1 or n_inference_steps > MAX_INFERENCE_STEPS:
        raise ValueError(
            f"Inference steps must be between 1 and {MAX_INFERENCE_STEPS}."
        )

    if cfg_scale < 0:
        raise ValueError("CFG scale cannot be negative.")

    if sampler_name.lower() != "ddpm":
        raise ValueError(f"Unknown sampler: {sampler_name}")

    device = torch.device(device)

    if device.type == "cuda" and not torch.cuda.is_available():
        raise RuntimeError("CUDA was requested but is unavailable.")

    required_models = ("clip", "diffusion", "decoder")

    for name in required_models:
        if name not in models:
            raise ValueError(f"Missing model component: {name}")

    def offload_model(model):
        if idle_device is not None:
            model.to(idle_device)

            # Release unused CUDA allocations before loading
            # the next large model component.
            if device.type == "cuda":
                torch.cuda.empty_cache()

    with torch.inference_mode():

        # --------------------------------------------------
        # STEP 1: CREATE A REPRODUCIBLE RANDOM GENERATOR
        # --------------------------------------------------

        generator = torch.Generator(device=device)

        if seed is None:
            generator.seed()
        else:
            generator.manual_seed(seed)

        # --------------------------------------------------
        # STEP 2: ENCODE THE TEXT PROMPT USING CLIP
        # --------------------------------------------------

        clip = models["clip"]

        try:
            clip.to(device)
            clip.eval()

            if do_cfg:

                conditional_tokens = tokenizer(
                    [prompt],
                    padding="max_length",
                    max_length=77,
                    truncation=True,
                ).input_ids

                unconditional_tokens = tokenizer(
                    [uncond_prompt or ""],
                    padding="max_length",
                    max_length=77,
                    truncation=True,
                ).input_ids

                conditional_tokens = torch.tensor(
                    conditional_tokens,
                    dtype=torch.long,
                    device=device,
                )

                unconditional_tokens = torch.tensor(
                    unconditional_tokens,
                    dtype=torch.long,
                    device=device,
                )

                conditional_context = clip(conditional_tokens)

                unconditional_context = clip(unconditional_tokens)

                # Keep contexts separate so CFG does not double
                # the U-Net batch size and activation memory.

            else:

                tokens = tokenizer(
                    [prompt],
                    padding="max_length",
                    max_length=77,
                    truncation=True,
                ).input_ids

                tokens = torch.tensor(
                    tokens,
                    dtype=torch.long,
                    device=device,
                )

                context = clip(tokens)

        finally:
            offload_model(clip)

        # --------------------------------------------------
        # STEP 3: INITIALIZE THE DDPM SAMPLER
        # --------------------------------------------------

        sampler = DDPMSampler(generator)

        sampler.set_inference_timesteps(n_inference_steps)

        # --------------------------------------------------
        # STEP 4: INITIALIZE PURE RANDOM LATENT NOISE
        # --------------------------------------------------

        diffusion = models["diffusion"]

        model_dtype = next(diffusion.parameters()).dtype

        latents_shape = (
            1,
            4,
            LATENTS_HEIGHT,
            LATENTS_WIDTH,
        )

        latents = torch.randn(
            latents_shape,
            generator=generator,
            device=device,
            dtype=model_dtype,
        )

        if do_cfg:
            conditional_context = conditional_context.to(dtype=model_dtype)
            unconditional_context = unconditional_context.to(dtype=model_dtype)
        else:
            context = context.to(dtype=model_dtype)

        # --------------------------------------------------
        # STEP 5: RUN THE REVERSE DIFFUSION PROCESS
        # --------------------------------------------------

        try:
            diffusion.to(device)
            diffusion.eval()

            timesteps = sampler.timesteps

            if show_progress:
                timesteps = tqdm(
                    timesteps,
                    desc="Generating image",
                    unit="step",
                )

            for timestep in timesteps:

                # Generate the timestep embedding.
                time_embedding = get_time_embedding(
                    timestep,
                    device,
                    model_dtype,
                )

                # Classifier-free guidance without doubling the batch.
                if do_cfg:

                    # Predict noise conditioned on the requested prompt.
                    output_cond = diffusion(
                        latents,
                        conditional_context,
                        time_embedding,
                    )

                    # Predict noise conditioned on the empty prompt.
                    output_uncond = diffusion(
                        latents,
                        unconditional_context,
                        time_embedding,
                    )

                    # Combine both predictions using classifier-free guidance.
                    model_output = (
                        cfg_scale * (output_cond - output_uncond)
                        + output_uncond
                    )

                else:

                    # Without CFG, only one U-Net prediction is necessary.
                    model_output = diffusion(
                        latents,
                        context,
                        time_embedding,
                    )

                # Perform one reverse diffusion step.
                latents = sampler.step(
                    timestep,
                    latents,
                    model_output,
                )

        finally:
            offload_model(diffusion)

        # --------------------------------------------------
        # STEP 6: DECODE LATENTS INTO AN RGB IMAGE
        # --------------------------------------------------

        decoder = models["decoder"]

        try:
            decoder.to(device)
            decoder.eval()

            images = decoder(latents)

        finally:
            offload_model(decoder)

        # --------------------------------------------------
        # STEP 7: CONVERT THE IMAGE TO UINT8 RGB
        # --------------------------------------------------

        images = rescale(
            images,
            old_range=(-1, 1),
            new_range=(0, 255),
            clamp=True,
        )

        images = images.permute(0, 2, 3, 1)

        images = images.to(
            device="cpu",
            dtype=torch.uint8,
        ).numpy()

        return images[0]


def rescale(x, old_range, new_range, clamp=False):

    old_min, old_max = old_range
    new_min, new_max = new_range

    x = x - old_min

    x = x * (
        (new_max - new_min) / (old_max - old_min)
    )

    x = x + new_min

    if clamp:
        x = x.clamp(new_min, new_max)

    return x


def get_time_embedding(timestep, device, dtype):

    # Create frequencies for the sinusoidal timestep embedding.
    freqs = torch.pow(
        10000,
        -torch.arange(
            start=0,
            end=160,
            dtype=torch.float32,
            device=device,
        ) / 160,
    )

    timestep = torch.as_tensor(
        timestep,
        dtype=torch.float32,
        device=device,
    ).reshape(1)

    x = timestep[:, None] * freqs[None]

    embedding = torch.cat(
        [
            torch.cos(x),
            torch.sin(x),
        ],
        dim=-1,
    )

    return embedding.to(dtype=dtype)
