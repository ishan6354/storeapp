import gc
import threading
from pathlib import Path

import torch
from transformers import CLIPTokenizer

import model_loader
import pipeline


class GenerationBusyError(RuntimeError):
    """Raised when another inference currently owns the generator."""

class StableDiffusionGenerator:
    """
    Persistent Stable Diffusion 1.5 text-to-image generator.

    Loads model weights once and reuses them for subsequent
    generation requests.

    GPU inference is serialized to prevent concurrent requests
    from competing for limited VRAM.
    """

    def __init__(
        self,
        checkpoint_path,
        vocab_path,
        merges_path,
        device="auto",
        dtype=None,
    ):
        self._lock = threading.Lock()
        self._models = None
        self._tokenizer = None
        self._closed = False

        # Resolve execution device.
        if device == "auto":
            device = (
                "cuda"
                if torch.cuda.is_available()
                else "cpu"
            )

        self.device = torch.device(device)

        if self.device.type not in ("cpu", "cuda"):
            raise ValueError(
                "Only CPU and CUDA execution are supported."
            )

        if self.device.type == "cuda":
            if not torch.cuda.is_available():
                raise RuntimeError(
                    "CUDA was requested but is unavailable."
                )

            if (
                self.device.index is not None
                and self.device.index >= torch.cuda.device_count()
            ):
                raise ValueError(
                    f"CUDA device does not exist: {self.device}"
                )

        # Select precision automatically.
        if dtype is None:
            dtype = (
                torch.float16
                if self.device.type == "cuda"
                else torch.float32
            )

        if dtype not in (torch.float16, torch.float32):
            raise ValueError(
                "Only FP16 and FP32 are supported."
            )

        self.dtype = dtype

        # Validate all required assets.
        checkpoint_path = Path(checkpoint_path).resolve()
        vocab_path = Path(vocab_path).resolve()
        merges_path = Path(merges_path).resolve()

        for description, path in (
            ("Model checkpoint", checkpoint_path),
            ("Tokenizer vocabulary", vocab_path),
            ("Tokenizer merges", merges_path),
        ):
            if not path.is_file():
                raise FileNotFoundError(
                    f"{description} not found: {path}"
                )

        print("Initializing Stable Diffusion generator...")
        print("Device:", self.device)
        print("Precision:", self.dtype)

        # Load tokenizer once.
        print("Loading CLIP tokenizer...")

        self._tokenizer = CLIPTokenizer(
            vocab=str(vocab_path),
            merges=str(merges_path),
        )

        # Load all model components once.
        print("Loading Stable Diffusion checkpoint...")

        self._models = model_loader.preload_models_from_standard_weights(
            str(checkpoint_path),
            dtype=self.dtype,
        )

        print("Stable Diffusion generator initialized.")

    def _ensure_open(self):
        if self._closed or self._models is None:
            raise RuntimeError(
                "Stable Diffusion generator is closed."
            )

    def generate(
        self,
        prompt,
        uncond_prompt="",
        do_cfg=True,
        cfg_scale=7.5,
        steps=50,
        seed=None,
        show_progress=False,
    ):
        """
        Generate an RGB image from a text prompt.

        Returns:
            numpy.ndarray with shape (512, 512, 3),
            dtype uint8.
        """

        if not isinstance(prompt, str) or not prompt.strip():
            raise ValueError(
                "A non-empty text prompt is required."
            )

        # Never queue another request behind an active GPU inference.
        if not self._lock.acquire(blocking=False):
            raise GenerationBusyError(
                "Stable Diffusion is already processing another generation."
            )

        try:
            self._ensure_open()

            result = pipeline.generate(
                prompt=prompt,
                uncond_prompt=uncond_prompt,
                do_cfg=do_cfg,
                cfg_scale=cfg_scale,
                sampler_name="ddpm",
                n_inference_steps=steps,
                seed=seed,
                models=self._models,
                device=str(self.device),
                idle_device="cpu",
                tokenizer=self._tokenizer,
                show_progress=show_progress,
            )

            return result

        finally:
            # Release the lock even when inference raises an exception.
            self._lock.release()

    def close(self):
        """
        Release model and tokenizer references.

        Any running generation request finishes before shutdown
        because both operations use the same lock.
        """

        with self._lock:

            if self._closed:
                return

            self._closed = True

            print("Closing Stable Diffusion generator...")

            self._models = None
            self._tokenizer = None

            gc.collect()

            if torch.cuda.is_available():
                torch.cuda.empty_cache()

            print("Stable Diffusion generator closed.")

    def __enter__(self):
        self._ensure_open()
        return self

    def __exit__(self, exc_type, exc_value, traceback):
        self.close()
        return False
