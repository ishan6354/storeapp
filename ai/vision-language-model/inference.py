import time
import threading

from contextlib import contextmanager
import gc
import os
import json
import hashlib
import shutil

from pathlib import Path

import numpy as np
import torch
from PIL import Image
import fire

from tqdm import tqdm

from input_processing import PaliGemmaProcessor
from modeling_gemma import PaliGemmaForConditionalGeneration
from utils import load_hf_model


# ============================================================
# DEVICE MANAGEMENT
# ============================================================

# The model uses CPU inference with disk-backed FP16 weights.
DEVICE = torch.device("cpu")


def move_inputs_to_device(
    model_inputs: dict,
    device: torch.device
):
    """
    Move tensor inputs to the model's execution device.
    """

    return {
        key: value.to(device) if isinstance(value, torch.Tensor) else value
        for key, value in model_inputs.items()
    }


# ============================================================
# PROGRESS REPORTING
# ============================================================

@contextmanager
def progress_heartbeat(
    operation_name: str,
    interval_seconds: int = 20
):
    """
    Report elapsed time during long-running operations.

    A separate thread prints heartbeat messages while the main
    thread performs model computation.
    """

    stop_event = threading.Event()

    start_time = time.perf_counter()

    def report_progress():

        while not stop_event.wait(interval_seconds):

            elapsed = time.perf_counter() - start_time

            tqdm.write(
                f"[WORKING] {operation_name} | "
                f"Elapsed: {elapsed:.1f}s"
            )

    reporter = threading.Thread(
        target=report_progress,
        daemon=True
    )

    reporter.start()

    try:

        yield

    except Exception:

        stop_event.set()
        reporter.join()

        elapsed = time.perf_counter() - start_time

        tqdm.write(
            f"[FAILED] {operation_name} | "
            f"Elapsed: {elapsed:.2f}s"
        )

        raise

    else:

        stop_event.set()
        reporter.join()

        elapsed = time.perf_counter() - start_time

        tqdm.write(
            f"[COMPLETED] {operation_name} | "
            f"Duration: {elapsed:.2f}s"
        )


# ============================================================
# LAYER-LEVEL PROGRESS CALLBACK
# ============================================================

def create_layer_progress_callback(progress_bar):
    """
    Update a tqdm progress bar after each transformer layer finishes.
    """

    def update_progress(
        completed_layers,
        total_layers
    ):

        progress_bar.update(1)

        progress_bar.set_postfix(
            layer=f"{completed_layers}/{total_layers}"
        )

    return update_progress


# ============================================================
# IMAGE AND PROMPT PROCESSING
# ============================================================

def get_model_inputs(
    processor: PaliGemmaProcessor,
    prompt: str,
    image: Image.Image,
    device: torch.device
):
    """
    Prepare an image and text prompt for PaliGemma.
    """

    rgb_image = image.convert("RGB")

    try:

        model_inputs = processor(
            text=[prompt],
            images=[rgb_image]
        )

    finally:

        rgb_image.close()

    return move_inputs_to_device(
        model_inputs,
        device
    )


# ============================================================
# TOP-P SAMPLING
# ============================================================

def _sample_top_p(
    probs: torch.Tensor,
    p: float
):
    """
    Select the next token using nucleus sampling.
    """

    probs_sort, probs_idx = torch.sort(
        probs,
        dim=-1,
        descending=True
    )

    probs_sum = torch.cumsum(
        probs_sort,
        dim=-1
    )

    mask = probs_sum - probs_sort > p

    probs_sort[mask] = 0.0

    remaining_probability = probs_sort.sum(
        dim=-1,
        keepdim=True
    )

    if torch.any(remaining_probability <= 0):

        raise RuntimeError(
            "Top-p sampling produced invalid probabilities."
        )

    probs_sort.div_(
        remaining_probability
    )

    next_token = torch.multinomial(
        probs_sort,
        num_samples=1
    )

    next_token = torch.gather(
        probs_idx,
        -1,
        next_token
    )

    return next_token


# ============================================================
# CORE GENERATION LOGIC
# ============================================================

def generate_answer(
    model: PaliGemmaForConditionalGeneration,
    processor: PaliGemmaProcessor,
    prompt: str,
    image: Image.Image,
    max_tokens_to_generate: int = 100,
    temperature: float = 0.8,
    top_p: float = 0.9,
    do_sample: bool = False,
):
    """
    Generate text using:

        1. Image preprocessing.
        2. One-time SigLIP image encoding.
        3. Gemma prefix prefill.
        4. Per-layer KV caching.
        5. Incremental token decoding.
        6. Layer-level progress bars.

    Returns:
        Generated answer and total generation duration.
    """

    # --------------------------------------------------------
    # INPUT VALIDATION
    # --------------------------------------------------------

    if not prompt or not prompt.strip():

        raise ValueError(
            "Prompt cannot be empty."
        )

    if max_tokens_to_generate < 1:

        raise ValueError(
            "Maximum generated tokens must be positive."
        )

    if do_sample and temperature <= 0:

        raise ValueError(
            "Temperature must be positive."
        )

    if not 0 < top_p <= 1:

        raise ValueError(
            "Top-p must be between 0 and 1."
        )

    device = next(model.parameters()).device

    # --------------------------------------------------------
    # STAGE 1: IMAGE PREPROCESSING
    # --------------------------------------------------------

    print(
        "\n========== IMAGE PREPROCESSING ==========",
        flush=True
    )

    with progress_heartbeat("Image preprocessing"):

        model_inputs = get_model_inputs(
            processor=processor,
            prompt=prompt,
            image=image,
            device=device
        )

    input_ids = model_inputs["input_ids"]

    attention_mask = model_inputs["attention_mask"]

    pixel_values = model_inputs["pixel_values"]

    # Preserve the original multimodal prefix length.
    prefix_length = input_ids.shape[1]

    print(
        "Input IDs shape:",
        tuple(input_ids.shape),
        flush=True
    )

    print(
        "Pixel values shape:",
        tuple(pixel_values.shape),
        flush=True
    )

    print(
        "Prefix length:",
        prefix_length,
        flush=True
    )

    # --------------------------------------------------------
    # STAGE 2: SIGLIP IMAGE ENCODING
    # --------------------------------------------------------

    # Restore the vision-stage GPU configuration.
    # This also prepares the GPU correctly for repeated API requests.
    prepare_vision_stage(model)

    print(
        "\n========== SIGLIP IMAGE ENCODING ==========",
        flush=True
    )

    total_vision_layers = len(
        model.vision_tower.vision_model.encoder.layers
    )

    with tqdm(
        total=total_vision_layers,
        desc="SigLIP vision layers",
        unit="layer",
        dynamic_ncols=True
    ) as vision_progress:

        vision_callback = create_layer_progress_callback(
            vision_progress
        )

        with progress_heartbeat("SigLIP image encoding"):

            # Encode the image exactly once.
            image_features = model.encode_image(
                pixel_values,
                progress_callback=vision_callback
            )

    print(
        "Cached image feature shape:",
        tuple(image_features.shape),
        flush=True
    )


    # --------------------------------------------------------
    # RELEASE VISION GPU MEMORY
    # --------------------------------------------------------

    # Move SigLIP to CPU and allocate its freed VRAM
    # to additional Gemma transformer layers.

    active_gpu_layers = prepare_language_stage(
        model,
        max_gpu_layers=11,
        reserve_gib=0.75
    )

    print(
        f"\nGemma layers assigned to CUDA: {active_gpu_layers}",
        flush=True
    )

    # Pixel values are no longer required.
    del pixel_values
    del model_inputs

    # --------------------------------------------------------
    # STAGE 3: GEMMA INITIAL PREFILL
    # --------------------------------------------------------

    print(
        "\n========== GEMMA PREFIX PREFILL ==========",
        flush=True
    )

    generation_start = time.perf_counter()

    generated_tokens = []

    stop_token = processor.tokenizer.eos_token_id

    total_gemma_layers = len(
        model.language_model.model.layers
    )

    with tqdm(
        total=max_tokens_to_generate,
        desc="PaliGemma generation",
        unit="token",
        dynamic_ncols=True
    ) as token_progress:

        # ----------------------------------------------------
        # INITIAL PREFILL
        # ----------------------------------------------------

        with tqdm(
            total=total_gemma_layers,
            desc="Gemma prefill layers",
            unit="layer",
            dynamic_ncols=True,
            leave=False
        ) as gemma_progress:

            gemma_callback = create_layer_progress_callback(
                gemma_progress
            )

            with progress_heartbeat("Gemma initial prefill"):

                outputs = model(
                    input_ids=input_ids,
                    pixel_values=None,
                    attention_mask=attention_mask,
                    prefix_length=prefix_length,
                    image_features=image_features,
                    past_key_values=None,
                    use_cache=True,
                    progress_callback=gemma_callback
                )

        # Retrieve the initial KV cache.
        past_key_values = outputs["past_key_values"]

        if past_key_values is None:

            raise RuntimeError(
                "Gemma failed to create the KV cache."
            )

        if len(past_key_values) != total_gemma_layers:

            raise RuntimeError(
                "KV cache layer count does not match Gemma architecture."
            )

        print(
            "\nKV cache initialized successfully.",
            flush=True
        )

        print(
            "Cache layers:",
            len(past_key_values),
            flush=True
        )

        print(
            "Initial cache length:",
            past_key_values[0][0].shape[2],
            flush=True
        )

        # The last prefix position predicts the first new token.
        next_token_logits = outputs["logits"][:, -1, :]

        del outputs

        # ----------------------------------------------------
        # INCREMENTAL TOKEN GENERATION
        # ----------------------------------------------------

        for token_index in range(max_tokens_to_generate):

            # -----------------------------------------------
            # SELECT NEXT TOKEN
            # -----------------------------------------------

            if do_sample:

                next_token_probs = torch.softmax(
                    next_token_logits / temperature,
                    dim=-1
                )

                next_token = _sample_top_p(
                    next_token_probs,
                    top_p
                )

            else:

                next_token = torch.argmax(
                    next_token_logits,
                    dim=-1,
                    keepdim=True
                )

            generated_tokens.append(
                next_token.squeeze(0)
            )

            token_progress.update(1)

            elapsed = (
                time.perf_counter() - generation_start
            )

            tokens_per_second = (
                (token_index + 1) / elapsed
                if elapsed > 0
                else 0
            )

            token_progress.set_postfix(
                elapsed=f"{elapsed:.1f}s",
                tokens_per_sec=f"{tokens_per_second:.4f}"
            )

            # -----------------------------------------------
            # CHECK END-OF-SEQUENCE
            # -----------------------------------------------

            if next_token.item() == stop_token:

                token_progress.set_description(
                    "EOS reached"
                )

                break

            # No further forward pass is needed after the
            # requested final token.
            if token_index + 1 >= max_tokens_to_generate:

                break

            # -----------------------------------------------
            # PREPARE THE NEXT TOKEN
            # -----------------------------------------------

            # Previously processed tokens are already cached.
            input_ids = next_token

            # Extend the attention mask for the new token.
            attention_mask = torch.cat(
                [
                    attention_mask,
                    torch.ones(
                        (attention_mask.shape[0], 1),
                        device=attention_mask.device,
                        dtype=attention_mask.dtype
                    )
                ],
                dim=-1
            )

            # -----------------------------------------------
            # INCREMENTAL GEMMA PASS
            # -----------------------------------------------

            with tqdm(
                total=total_gemma_layers,
                desc=f"Gemma token {token_index + 2} layers",
                unit="layer",
                dynamic_ncols=True,
                leave=False
            ) as gemma_progress:

                gemma_callback = create_layer_progress_callback(
                    gemma_progress
                )

                with progress_heartbeat(
                    f"Gemma incremental decoding "
                    f"({token_index + 2}/{max_tokens_to_generate})"
                ):

                    outputs = model(
                        input_ids=input_ids,
                        pixel_values=None,
                        attention_mask=attention_mask,
                        prefix_length=prefix_length,
                        image_features=None,
                        past_key_values=past_key_values,
                        use_cache=True,
                        progress_callback=gemma_callback
                    )

            past_key_values = outputs["past_key_values"]

            if past_key_values is None:

                raise RuntimeError(
                    "Gemma failed to update the KV cache."
                )

            next_token_logits = outputs["logits"][:, -1, :]

            del outputs

    # --------------------------------------------------------
    # STAGE 4: DECODE GENERATED TEXT
    # --------------------------------------------------------

    print(
        "\n========== DECODING GENERATED TEXT ==========",
        flush=True
    )

    with progress_heartbeat("Generated text decoding"):

        if generated_tokens:

            generated_token_ids = torch.cat(
                generated_tokens,
                dim=-1
            )

            answer = processor.tokenizer.decode(
                generated_token_ids,
                skip_special_tokens=True
            )

        else:

            answer = ""

    total_elapsed = (
        time.perf_counter() - generation_start
    )

    # --------------------------------------------------------
    # STAGE 5: REPORT RESULTS
    # --------------------------------------------------------

    print(
        "\n========== INFERENCE RESULTS ==========",
        flush=True
    )

    print("Prompt:", prompt)

    print("Generated answer:", answer)

    print(
        f"Generation time: {total_elapsed:.2f}s"
    )

    print(
        "Generated tokens:",
        len(generated_tokens)
    )

    if total_elapsed > 0:

        print(
            "Average generation speed:",
            f"{len(generated_tokens) / total_elapsed:.4f} tokens/sec"
        )

    return answer, total_elapsed


# ============================================================
# REUSABLE PALIGEMMA INFERENCE SERVICE
# ============================================================
def configure_hybrid_gpu_offload(
    model,
    max_gpu_layers: int = 8,
    reserve_gib: float = 1.25,
):
    """
    Configure hybrid CPU/GPU execution.

    Priority:
        1. SigLIP vision tower.
        2. Gemma decoder layers.

    The multimodal projector, embeddings, final normalization
    and LM output head remain on CPU.

    All placement decisions use actual parameter and buffer
    memory requirements.
    """

    if not torch.cuda.is_available():

        print(
            "[GPU OFFLOAD] CUDA unavailable. "
            "Using CPU execution.",
            flush=True
        )

        return 0

    device = torch.device("cuda:0")

    gib = 1024 ** 3

    # --------------------------------------------------------
    # CALCULATE MODULE MEMORY
    # --------------------------------------------------------

    def get_module_memory(module):

        parameter_bytes = sum(
            parameter.numel() * parameter.element_size()
            for parameter in module.parameters()
        )

        buffer_bytes = sum(
            buffer.numel() * buffer.element_size()
            for buffer in module.buffers()
        )

        return parameter_bytes + buffer_bytes

    # --------------------------------------------------------
    # INSPECT COMPONENTS
    # --------------------------------------------------------

    vision_tower = model.vision_tower

    gemma_layers = (
        model.language_model.model.layers
    )

    free_bytes, total_bytes = torch.cuda.mem_get_info(
        device
    )

    reserve_bytes = int(
        reserve_gib * gib
    )

    # Use a coordinated budget for both vision and language.
    budget_bytes = min(
        int(free_bytes * 0.70),
        max(0, free_bytes - reserve_bytes)
    )

    vision_bytes = get_module_memory(
        vision_tower
    )

    print(
        "\n========== HYBRID GPU CONFIGURATION ==========",
        flush=True
    )

    print(
        f"GPU: {torch.cuda.get_device_name(device)}",
        flush=True
    )

    print(
        f"Available VRAM: {free_bytes / gib:.2f} GiB",
        flush=True
    )

    print(
        f"Reserved VRAM: {reserve_gib:.2f} GiB",
        flush=True
    )

    print(
        f"Total GPU weight budget: "
        f"{budget_bytes / gib:.2f} GiB",
        flush=True
    )

    print(
        f"Vision tower memory: "
        f"{vision_bytes / gib:.3f} GiB",
        flush=True
    )

    # --------------------------------------------------------
    # BUILD GPU PLACEMENT PLAN
    # --------------------------------------------------------

    modules_to_move = []

    planned_bytes = 0

    vision_selected = False

    # Prioritize the complete vision encoder.
    if vision_bytes <= budget_bytes:

        modules_to_move.append(
            ("SigLIP vision tower", vision_tower)
        )

        planned_bytes += vision_bytes

        vision_selected = True

    else:

        print(
            "[GPU OFFLOAD] Vision tower does not fit "
            "inside the available memory budget.",
            flush=True
        )

    # Use the remaining budget for Gemma layers.
    selected_layers = []

    remaining_budget = (
        budget_bytes - planned_bytes
    )

    for layer_index, layer in enumerate(gemma_layers):

        if layer_index >= max_gpu_layers:
            break

        layer_bytes = get_module_memory(layer)

        if layer_bytes > remaining_budget:
            break

        selected_layers.append(
            (layer_index, layer, layer_bytes)
        )

        planned_bytes += layer_bytes

        remaining_budget -= layer_bytes

        modules_to_move.append(
            (
                f"Gemma layer {layer_index + 1}",
                layer
            )
        )

    print(
        f"Vision tower selected: {vision_selected}",
        flush=True
    )

    print(
        f"Gemma GPU layers selected: "
        f"{len(selected_layers)}/{len(gemma_layers)}",
        flush=True
    )

    print(
        f"Planned GPU weight memory: "
        f"{planned_bytes / gib:.2f} GiB",
        flush=True
    )

    # --------------------------------------------------------
    # TRANSFER MODULES TO GPU
    # --------------------------------------------------------

    attempted_modules = []

    try:

        for module_name, module in modules_to_move:

            module_bytes = get_module_memory(module)

            print(
                f"\nMoving {module_name} to CUDA "
                f"({module_bytes / (1024 ** 2):.1f} MiB)",
                flush=True
            )

            attempted_modules.append(
                (module_name, module)
            )

            module.to(device)

            # Wait for actual CUDA transfer completion.
            torch.cuda.synchronize(device)

            print(
                f"[COMPLETED] {module_name}",
                flush=True
            )

    except torch.cuda.OutOfMemoryError:

        print(
            "\n[GPU OFFLOAD] CUDA out of memory.",
            flush=True
        )

        print(
            "Restoring all attempted modules to CPU.",
            flush=True
        )

        for module_name, module in reversed(
            attempted_modules
        ):

            module.to("cpu")

        torch.cuda.empty_cache()

        return 0

    except Exception:

        for module_name, module in reversed(
            attempted_modules
        ):

            module.to("cpu")

        torch.cuda.empty_cache()

        raise

    # --------------------------------------------------------
    # REPORT FINAL PLACEMENT
    # --------------------------------------------------------

    torch.cuda.empty_cache()

    torch.cuda.synchronize(device)

    allocated_bytes = torch.cuda.memory_allocated(
        device
    )

    free_after, _ = torch.cuda.mem_get_info(
        device
    )

    print(
        "\n========== HYBRID GPU CONFIGURATION COMPLETE ==========",
        flush=True
    )

    print(
        f"SigLIP device: "
        f"{next(vision_tower.parameters()).device}",
        flush=True
    )

    print(
        f"Gemma GPU layers: "
        f"{len(selected_layers)}/{len(gemma_layers)}",
        flush=True
    )

    print(
        f"CUDA allocated memory: "
        f"{allocated_bytes / gib:.2f} GiB",
        flush=True
    )

    print(
        f"Remaining free VRAM: "
        f"{free_after / gib:.2f} GiB",
        flush=True
    )

    # Remember the initial GPU placement.
    # These layers remain on CUDA during both execution stages.
    model._hybrid_base_gemma_gpu_layers = len(selected_layers)

    model._hybrid_active_gemma_gpu_layers = len(selected_layers)

    return len(selected_layers)

def restore_cpu_mlp_fp16_weights(model):
    """
    Restore the original FP16 MLP parameters.

    This is necessary before changing Gemma layer placement
    between image encoding and language generation.

    The original parameters reference the existing FP16
    checkpoint memory mapping.
    """

    originals = getattr(
        model,
        "_hybrid_cpu_mlp_fp16_originals",
        {}
    )

    if not originals:
        return

    print(
        "\n========== RESTORING ORIGINAL CPU MLP WEIGHTS ==========",
        flush=True
    )

    layers = model.language_model.model.layers

    for (layer_index, projection_name), original_parameter in (
        originals.items()
    ):

        projection = getattr(
            layers[layer_index].mlp,
            projection_name
        )

        projection.weight = original_parameter

        print(
            f"[RESTORED] Layer {layer_index + 1} "
            f"{projection_name} | FP16",
            flush=True
        )

    # Remove temporary mappings from the active model.
    originals.clear()

    model._hybrid_cpu_mlp_fp16_originals = {}

    model._hybrid_cpu_mlp_mapping_arrays = []

    model._hybrid_cpu_mlp_mapping_tensors = []

    gc.collect()

    print(
        "Original FP16 MLP parameters restored.",
        flush=True
    )

def restore_cpu_attention_fp16_weights(model):
    """
    Restore the original FP16 attention projection parameters.

    This is necessary before changing Gemma layer placement
    between image encoding and language generation.

    The original parameters reference the existing FP16
    checkpoint memory mapping.
    """

    originals = getattr(
        model,
        "_hybrid_cpu_attention_fp16_originals",
        {}
    )

    if not originals:
        return

    print(
        "\n========== RESTORING ORIGINAL CPU ATTENTION WEIGHTS ==========",
        flush=True
    )

    layers = model.language_model.model.layers

    for (layer_index, projection_name), original_parameter in (
        originals.items()
    ):

        projection = getattr(
            layers[layer_index].self_attn,
            projection_name
        )

        projection.weight = original_parameter

        print(
            f"[RESTORED] Layer {layer_index + 1} "
            f"{projection_name} | FP16",
            flush=True
        )

    # Remove temporary mappings from the active model.
    originals.clear()

    model._hybrid_cpu_attention_fp16_originals = {}

    model._hybrid_cpu_attention_mapping_arrays = []

    model._hybrid_cpu_attention_mapping_tensors = []

    gc.collect()

    print(
        "Original FP16 attention parameters restored.",
        flush=True
    )
def prepare_cpu_attention_fp32_mmap(model):
    """
    Convert CPU-resident Gemma attention projection weights
    into persistent FP32 memory-mapped files.

    The original FP16 checkpoint remains unchanged.

    Each CPU attention layer receives a separate mapping
    containing:

        q_proj.weight
        k_proj.weight
        v_proj.weight
        o_proj.weight

    Conversion is streamed in small chunks to avoid allocating
    the complete FP32 attention weights in ordinary physical RAM.
    """

    print(
        "\n========== MEMORY-MAPPED CPU ATTENTION FP32 ==========",
        flush=True
    )

    # --------------------------------------------------------
    # 1. GET CHECKPOINT LOCATION
    # --------------------------------------------------------

    checkpoint_directory = getattr(
        model,
        "_hybrid_checkpoint_dir",
        None
    )

    if checkpoint_directory is None:

        raise RuntimeError(
            "Model checkpoint directory is not configured."
        )

    model_dir = Path(checkpoint_directory)

    if not model_dir.is_dir():

        raise FileNotFoundError(
            f"Checkpoint directory not found: {model_dir}"
        )

    cache_directory = model_dir.parent

    # --------------------------------------------------------
    # 2. BUILD A CHECKPOINT SIGNATURE
    # --------------------------------------------------------

    signature_hash = hashlib.sha256()

    for filename in (
        "config.json",
        "model.safetensors.index.json"
    ):

        metadata_file = model_dir / filename

        if metadata_file.exists():

            signature_hash.update(
                metadata_file.read_bytes()
            )

    for shard_path in sorted(
        model_dir.glob("*.safetensors")
    ):

        stat = shard_path.stat()

        signature_hash.update(
            (
                f"{shard_path.name}:"
                f"{stat.st_size}:"
                f"{stat.st_mtime_ns}"
            ).encode("utf-8")
        )

    checkpoint_signature = (
        signature_hash.hexdigest()[:16]
    )

    # --------------------------------------------------------
    # 3. INITIALIZE MAPPING REFERENCES
    # --------------------------------------------------------

    if not hasattr(
        model,
        "_hybrid_cpu_attention_fp16_originals"
    ):

        model._hybrid_cpu_attention_fp16_originals = {}

    if not hasattr(
        model,
        "_hybrid_cpu_attention_mapping_arrays"
    ):

        model._hybrid_cpu_attention_mapping_arrays = []

    if not hasattr(
        model,
        "_hybrid_cpu_attention_mapping_tensors"
    ):

        model._hybrid_cpu_attention_mapping_tensors = []

    layers = model.language_model.model.layers

    active_gpu_layers = getattr(
        model,
        "_hybrid_active_gemma_gpu_layers",
        0
    )

    converted_count = 0

    reused_count = 0

    skipped_count = 0

    # Keep at least 768 MiB available for Windows.
    ram_reserve_bytes = int(
        0.75 * 1024**3
    )

    chunk_elements = 1024 * 1024

    projection_names = (
        "q_proj",
        "k_proj",
        "v_proj",
        "o_proj"
    )

    # --------------------------------------------------------
    # 4. PROCESS CPU-RESIDENT GEMMA LAYERS
    # --------------------------------------------------------

    for layer_index in range(
        active_gpu_layers,
        len(layers)
    ):

        layer = layers[layer_index]

        attention = layer.self_attn

        layer_parameter = next(
            layer.parameters()
        )

        if layer_parameter.device.type != "cpu":
            continue

        # Build the layout for this layer's projections.
        entries = []

        total_elements = 0

        for projection_name in projection_names:

            projection = getattr(
                attention,
                projection_name
            )

            parameter = projection.weight

            if parameter.device.type != "cpu":

                raise RuntimeError(
                    f"Layer {layer_index + 1} "
                    f"{projection_name} is not on CPU."
                )

            if parameter.dtype == torch.float32:
                continue

            if parameter.dtype != torch.float16:

                raise RuntimeError(
                    f"Unsupported attention dtype: {parameter.dtype}"
                )

            num_elements = parameter.numel()

            entries.append({
                "name": projection_name,
                "shape": list(parameter.shape),
                "offset": total_elements,
                "num_elements": num_elements
            })

            total_elements += num_elements

        if not entries:
            continue

        # ----------------------------------------------------
        # 5. DETERMINE FILE LOCATIONS
        # ----------------------------------------------------

        cache_path = (
            cache_directory /
            (
                f"{model_dir.name}."
                f"{checkpoint_signature}."
                f"cpu-attention-layer-{layer_index + 1}.mmap"
            )
        )

        manifest_path = Path(
            str(cache_path) + ".json"
        )

        expected_bytes = (
            total_elements * 4
        )

        expected_manifest = {
            "checkpoint_signature": checkpoint_signature,
            "layer_index": layer_index,
            "dtype": "float32",
            "source_dtype": "float16",
            "total_elements": total_elements,
            "entries": entries
        }

        # ----------------------------------------------------
        # 6. CHECK EXISTING CACHE
        # ----------------------------------------------------

        cache_valid = False

        if (
            cache_path.exists()
            and manifest_path.exists()
        ):

            try:

                with open(
                    manifest_path,
                    "r",
                    encoding="utf-8"
                ) as file:

                    existing_manifest = json.load(file)

                cache_valid = (
                    existing_manifest == expected_manifest
                    and cache_path.stat().st_size == expected_bytes
                )

            except (
                OSError,
                ValueError,
                json.JSONDecodeError
            ):

                cache_valid = False

        # ----------------------------------------------------
        # 7. CREATE CACHE IF NECESSARY
        # ----------------------------------------------------

        if not cache_valid:

            available_ram = get_available_system_memory_bytes()

            if available_ram is None:

                print(
                    "[SKIPPED] Cannot determine available RAM.",
                    flush=True
                )

                skipped_count += 1

                break

            if available_ram < ram_reserve_bytes:

                print(
                    f"[SKIPPED] Layer {layer_index + 1}: "
                    "insufficient RAM for safe conversion.",
                    flush=True
                )

                skipped_count += 1

                break

            disk_free = shutil.disk_usage(
                cache_directory
            ).free

            if disk_free < (
                expected_bytes + 128 * 1024**2
            ):

                print(
                    f"[SKIPPED] Layer {layer_index + 1}: "
                    "insufficient disk space.",
                    flush=True
                )

                skipped_count += 1

                break

            print(
                f"\nCreating FP32 attention mapping for "
                f"Gemma layer {layer_index + 1}.",
                flush=True
            )

            print(
                f"Required disk space: "
                f"{expected_bytes / 1024**2:.1f} MiB",
                flush=True
            )

            mapped_array = np.memmap(
                cache_path,
                dtype=np.float32,
                mode="w+",
                shape=(total_elements,)
            )

            mapped_tensor = torch.from_numpy(
                mapped_array
            )

            try:

                for entry in entries:

                    projection_name = entry["name"]

                    projection = getattr(
                        attention,
                        projection_name
                    )

                    original_parameter = projection.weight

                    source = (
                        original_parameter.detach().reshape(-1)
                    )

                    destination_start = entry["offset"]

                    print(
                        f"Converting {projection_name}.weight...",
                        flush=True
                    )

                    for start in range(
                        0,
                        entry["num_elements"],
                        chunk_elements
                    ):

                        end = min(
                            start + chunk_elements,
                            entry["num_elements"]
                        )

                        destination_slice = mapped_tensor[
                            destination_start + start:
                            destination_start + end
                        ]

                        converted_slice = source[
                            start:end
                        ].to(torch.float32)

                        destination_slice.copy_(
                            converted_slice
                        )

                        del converted_slice
                        del destination_slice

                    del source

                    gc.collect()

                    print(
                        f"[COMPLETED] {projection_name}.weight",
                        flush=True
                    )

                mapped_array.flush()

                # Save metadata only after successful conversion.
                temporary_manifest = Path(
                    str(manifest_path) + ".tmp"
                )

                with open(
                    temporary_manifest,
                    "w",
                    encoding="utf-8"
                ) as file:

                    json.dump(
                        expected_manifest,
                        file,
                        indent=2
                    )

                os.replace(
                    temporary_manifest,
                    manifest_path
                )

                print(
                    f"[COMPLETED] FP32 attention mapping "
                    f"created for Gemma layer {layer_index + 1}.",
                    flush=True
                )

                converted_count += 1

            except Exception:

                del mapped_tensor

                mapped_array.flush()

                del mapped_array

                gc.collect()

                raise

        else:

            print(
                f"[REUSED] Gemma layer {layer_index + 1} "
                "FP32 attention mapping.",
                flush=True
            )

            mapped_array = np.memmap(
                cache_path,
                dtype=np.float32,
                mode="r+",
                shape=(total_elements,)
            )

            mapped_tensor = torch.from_numpy(
                mapped_array
            )

            reused_count += 1

        # ----------------------------------------------------
        # 8. ASSIGN MAPPED WEIGHTS
        # ----------------------------------------------------

        for entry in entries:

            projection_name = entry["name"]

            projection = getattr(
                attention,
                projection_name
            )

            # Preserve the original FP16 parameter.
            original_key = (
                layer_index,
                projection_name
            )

            model._hybrid_cpu_attention_fp16_originals[
                original_key
            ] = projection.weight

            start = entry["offset"]

            end = (
                start +
                entry["num_elements"]
            )

            mapped_parameter = mapped_tensor[
                start:end
            ].view(
                entry["shape"]
            )

            projection.weight = torch.nn.Parameter(
                mapped_parameter,
                requires_grad=False
            )

        # Keep mapping references alive.
        model._hybrid_cpu_attention_mapping_arrays.append(
            mapped_array
        )

        model._hybrid_cpu_attention_mapping_tensors.append(
            mapped_tensor
        )

        print(
            f"[ASSIGNED] Gemma layer {layer_index + 1} "
            "Attention | CPU FP32 memory-mapped",
            flush=True
        )

    # --------------------------------------------------------
    # 9. REPORT FINAL RESULT
    # --------------------------------------------------------

    total_mapped = (
        converted_count + reused_count
    )

    model._hybrid_cpu_attention_fp32_layer_indices = [
        layer_index
        for layer_index in range(
            active_gpu_layers,
            len(layers)
        )
        if all(
            getattr(
                layers[layer_index].self_attn,
                projection_name
            ).weight.dtype == torch.float32
            for projection_name in projection_names
        )
    ]

    print(
        "\n========== ATTENTION MEMORY-MAPPING SUMMARY ==========",
        flush=True
    )

    print(
        f"New mappings created: {converted_count}",
        flush=True
    )

    print(
        f"Existing mappings reused: {reused_count}",
        flush=True
    )

    print(
        f"Total FP32 attention mappings: {total_mapped}",
        flush=True
    )

    print(
        f"Skipped layers: {skipped_count}",
        flush=True
    )

    print(
        "FP32 attention layers:",
        model._hybrid_cpu_attention_fp32_layer_indices,
        flush=True
    )

    available_ram = get_available_system_memory_bytes()

    if available_ram is not None:

        print(
            f"Available RAM: "
            f"{available_ram / 1024**3:.2f} GiB",
            flush=True
        )

    return total_mapped



def prepare_cpu_mlp_fp32_mmap(model):
    """
    Convert CPU-resident Gemma MLP weights into persistent
    FP32 memory-mapped files.

    The original FP16 checkpoint remains unchanged.

    Each CPU MLP receives a separate mapping containing:
        gate_proj.weight
        up_proj.weight
        down_proj.weight

    Conversion is streamed in small chunks to avoid allocating
    the complete FP32 MLP in ordinary physical RAM.
    """

    print(
        "\n========== MEMORY-MAPPED CPU MLP FP32 ==========",
        flush=True
    )

    # --------------------------------------------------------
    # 1. GET CHECKPOINT LOCATION
    # --------------------------------------------------------

    checkpoint_directory = getattr(
        model,
        "_hybrid_checkpoint_dir",
        None
    )

    if checkpoint_directory is None:

        raise RuntimeError(
            "Model checkpoint directory is not configured."
        )

    model_dir = Path(checkpoint_directory)

    if not model_dir.is_dir():

        raise FileNotFoundError(
            f"Checkpoint directory not found: {model_dir}"
        )

    cache_directory = model_dir.parent

    # --------------------------------------------------------
    # 2. BUILD A CHECKPOINT SIGNATURE
    # --------------------------------------------------------

    signature_hash = hashlib.sha256()

    for filename in (
        "config.json",
        "model.safetensors.index.json"
    ):

        metadata_file = model_dir / filename

        if metadata_file.exists():

            signature_hash.update(
                metadata_file.read_bytes()
            )

    for shard_path in sorted(
        model_dir.glob("*.safetensors")
    ):

        stat = shard_path.stat()

        signature_hash.update(
            (
                f"{shard_path.name}:"
                f"{stat.st_size}:"
                f"{stat.st_mtime_ns}"
            ).encode("utf-8")
        )

    checkpoint_signature = (
        signature_hash.hexdigest()[:16]
    )

    # --------------------------------------------------------
    # 3. INITIALIZE MAPPING REFERENCES
    # --------------------------------------------------------

    if not hasattr(
        model,
        "_hybrid_cpu_mlp_fp16_originals"
    ):

        model._hybrid_cpu_mlp_fp16_originals = {}

    if not hasattr(
        model,
        "_hybrid_cpu_mlp_mapping_arrays"
    ):

        model._hybrid_cpu_mlp_mapping_arrays = []

    if not hasattr(
        model,
        "_hybrid_cpu_mlp_mapping_tensors"
    ):

        model._hybrid_cpu_mlp_mapping_tensors = []

    layers = model.language_model.model.layers

    active_gpu_layers = getattr(
        model,
        "_hybrid_active_gemma_gpu_layers",
        0
    )

    converted_count = 0

    reused_count = 0

    skipped_count = 0

    # A memory-mapped conversion only needs small temporary
    # chunks. Keep 768 MiB available for Windows.
    ram_reserve_bytes = int(
        0.75 * 1024**3
    )

    chunk_elements = 1024 * 1024

    projection_names = (
        "gate_proj",
        "up_proj",
        "down_proj"
    )

    # --------------------------------------------------------
    # 4. PROCESS CPU-RESIDENT GEMMA LAYERS
    # --------------------------------------------------------

    for layer_index in range(
        active_gpu_layers,
        len(layers)
    ):

        layer = layers[layer_index]

        mlp = layer.mlp

        layer_parameter = next(
            layer.parameters()
        )

        if layer_parameter.device.type != "cpu":

            continue

        # Build the layout for this layer's three projections.
        entries = []

        total_elements = 0

        for projection_name in projection_names:

            projection = getattr(
                mlp,
                projection_name
            )

            parameter = projection.weight

            if parameter.device.type != "cpu":

                raise RuntimeError(
                    f"Layer {layer_index + 1} "
                    f"{projection_name} is not on CPU."
                )

            if parameter.dtype == torch.float32:

                continue

            if parameter.dtype != torch.float16:

                raise RuntimeError(
                    f"Unsupported MLP dtype: {parameter.dtype}"
                )

            shape = tuple(parameter.shape)

            num_elements = parameter.numel()

            entries.append({
                "name": projection_name,
                "shape": list(shape),
                "offset": total_elements,
                "num_elements": num_elements
            })

            total_elements += num_elements

        if not entries:
            continue

        # ----------------------------------------------------
        # 5. DETERMINE FILE LOCATIONS
        # ----------------------------------------------------

        cache_path = (
            cache_directory /
            (
                f"{model_dir.name}."
                f"{checkpoint_signature}."
                f"cpu-mlp-layer-{layer_index + 1}.mmap"
            )
        )

        manifest_path = Path(
            str(cache_path) + ".json"
        )

        expected_bytes = (
            total_elements * 4
        )

        expected_manifest = {
            "checkpoint_signature": checkpoint_signature,
            "layer_index": layer_index,
            "dtype": "float32",
            "source_dtype": "float16",
            "total_elements": total_elements,
            "entries": entries
        }

        # ----------------------------------------------------
        # 6. CHECK EXISTING CACHE
        # ----------------------------------------------------

        cache_valid = False

        if (
            cache_path.exists()
            and manifest_path.exists()
        ):

            try:

                with open(
                    manifest_path,
                    "r",
                    encoding="utf-8"
                ) as file:

                    existing_manifest = json.load(file)

                cache_valid = (
                    existing_manifest == expected_manifest
                    and cache_path.stat().st_size == expected_bytes
                )

            except (
                OSError,
                ValueError,
                json.JSONDecodeError
            ):

                cache_valid = False

        # ----------------------------------------------------
        # 7. CREATE CACHE IF NECESSARY
        # ----------------------------------------------------

        if not cache_valid:

            available_ram = get_available_system_memory_bytes()

            if available_ram is None:

                print(
                    "[SKIPPED] Cannot determine available RAM.",
                    flush=True
                )

                skipped_count += 1

                break

            if available_ram < ram_reserve_bytes:

                print(
                    f"[SKIPPED] Layer {layer_index + 1}: "
                    "insufficient RAM for safe conversion.",
                    flush=True
                )

                skipped_count += 1

                break

            disk_free = shutil.disk_usage(
                cache_directory
            ).free

            if disk_free < (
                expected_bytes + 128 * 1024**2
            ):

                print(
                    f"[SKIPPED] Layer {layer_index + 1}: "
                    "insufficient disk space.",
                    flush=True
                )

                skipped_count += 1

                break

            print(
                f"\nCreating FP32 mapping for Gemma layer "
                f"{layer_index + 1}.",
                flush=True
            )

            print(
                f"Required disk space: "
                f"{expected_bytes / 1024**2:.1f} MiB",
                flush=True
            )

            # Create a writable disk-backed FP32 array.
            mapped_array = np.memmap(
                cache_path,
                dtype=np.float32,
                mode="w+",
                shape=(total_elements,)
            )

            mapped_tensor = torch.from_numpy(
                mapped_array
            )

            try:

                # Convert each projection independently.
                for entry in entries:

                    projection_name = entry["name"]

                    projection = getattr(
                        mlp,
                        projection_name
                    )

                    original_parameter = (
                        projection.weight
                    )

                    source = (
                        original_parameter.detach().reshape(-1)
                    )

                    destination_start = entry["offset"]

                    destination_end = (
                        destination_start +
                        entry["num_elements"]
                    )

                    print(
                        f"Converting {projection_name}.weight...",
                        flush=True
                    )

                    # Stream the conversion in small chunks.
                    for start in range(
                        0,
                        entry["num_elements"],
                        chunk_elements
                    ):

                        end = min(
                            start + chunk_elements,
                            entry["num_elements"]
                        )

                        destination_slice = mapped_tensor[
                            destination_start + start:
                            destination_start + end
                        ]

                        converted_slice = source[
                            start:end
                        ].to(torch.float32)

                        destination_slice.copy_(
                            converted_slice
                        )

                        del converted_slice
                        del destination_slice

                    del source

                    gc.collect()

                    print(
                        f"[COMPLETED] {projection_name}.weight",
                        flush=True
                    )

                # Flush converted data to disk.
                mapped_array.flush()

                # Save metadata only after successful conversion.
                temporary_manifest = Path(
                    str(manifest_path) + ".tmp"
                )

                with open(
                    temporary_manifest,
                    "w",
                    encoding="utf-8"
                ) as file:

                    json.dump(
                        expected_manifest,
                        file,
                        indent=2
                    )

                os.replace(
                    temporary_manifest,
                    manifest_path
                )

                print(
                    f"[COMPLETED] FP32 mapping created for "
                    f"Gemma layer {layer_index + 1}.",
                    flush=True
                )

                converted_count += 1

            except Exception:

                del mapped_tensor

                mapped_array.flush()

                del mapped_array

                gc.collect()

                # An incomplete file has no valid manifest,
                # so it will be rebuilt on the next execution.
                raise

        else:

            print(
                f"[REUSED] Gemma layer {layer_index + 1} "
                "FP32 mapping.",
                flush=True
            )

            mapped_array = np.memmap(
                cache_path,
                dtype=np.float32,
                mode="r+",
                shape=(total_elements,)
            )

            mapped_tensor = torch.from_numpy(
                mapped_array
            )

            reused_count += 1

        # ----------------------------------------------------
        # 8. ASSIGN MAPPED WEIGHTS
        # ----------------------------------------------------

        for entry in entries:

            projection_name = entry["name"]

            projection = getattr(
                mlp,
                projection_name
            )

            # Preserve the original FP16 parameter.
            original_key = (
                layer_index,
                projection_name
            )

            model._hybrid_cpu_mlp_fp16_originals[
                original_key
            ] = projection.weight

            start = entry["offset"]

            end = (
                start +
                entry["num_elements"]
            )

            mapped_parameter = mapped_tensor[
                start:end
            ].view(
                entry["shape"]
            )

            projection.weight = torch.nn.Parameter(
                mapped_parameter,
                requires_grad=False
            )

        # Keep references to the mapping alive.
        model._hybrid_cpu_mlp_mapping_arrays.append(
            mapped_array
        )

        model._hybrid_cpu_mlp_mapping_tensors.append(
            mapped_tensor
        )

        print(
            f"[ASSIGNED] Gemma layer {layer_index + 1} "
            "MLP | CPU FP32 memory-mapped",
            flush=True
        )

    # --------------------------------------------------------
    # 9. REPORT FINAL RESULT
    # --------------------------------------------------------

    total_mapped = (
        converted_count + reused_count
    )

    model._hybrid_cpu_mlp_fp32_layer_indices = [
        layer_index
        for layer_index in range(
            active_gpu_layers,
            len(layers)
        )
        if all(
            getattr(
                layers[layer_index].mlp,
                projection_name
            ).weight.dtype == torch.float32
            for projection_name in projection_names
        )
    ]

    print(
        "\n========== MLP MEMORY-MAPPING SUMMARY ==========",
        flush=True
    )

    print(
        f"New mappings created: {converted_count}",
        flush=True
    )

    print(
        f"Existing mappings reused: {reused_count}",
        flush=True
    )

    print(
        f"Total FP32 MLP mappings: {total_mapped}",
        flush=True
    )

    print(
        f"Skipped layers: {skipped_count}",
        flush=True
    )

    print(
        "FP32 MLP layers:",
        model._hybrid_cpu_mlp_fp32_layer_indices,
        flush=True
    )

    available_ram = get_available_system_memory_bytes()

    if available_ram is not None:

        print(
            f"Available RAM: "
            f"{available_ram / 1024**3:.2f} GiB",
            flush=True
        )

    return total_mapped

def prepare_vision_stage(model):
    """
    Prepare CUDA for SigLIP image encoding.

    Any additional Gemma layers temporarily moved to CUDA
    during the previous request are returned to CPU.

    The original Gemma GPU layers remain on CUDA.
    """

    # Restore the original FP16 weights before changing
    # the placement of Gemma layers for the next image.
    # Restore temporary FP32 attention mappings.
    restore_cpu_attention_fp16_weights(model)

    # Restore temporary FP32 MLP mappings.
    restore_cpu_mlp_fp16_weights(model)

    if not torch.cuda.is_available():
        return

    device = torch.device("cuda:0")

    layers = model.language_model.model.layers

    vision_tower = model.vision_tower

    base_layer_count = getattr(
        model,
        "_hybrid_base_gemma_gpu_layers",
        0
    )

    print(
        "\n========== PREPARING VISION STAGE ==========",
        flush=True
    )

    # --------------------------------------------------------
    # 1. RETURN TEMPORARY GEMMA LAYERS TO CPU
    # --------------------------------------------------------

    for layer_index in range(
        len(layers) - 1,
        base_layer_count - 1,
        -1
    ):

        layer = layers[layer_index]

        layer_parameter = next(
            layer.parameters()
        )

        if layer_parameter.device.type == "cuda":

            print(
                f"Returning Gemma layer "
                f"{layer_index + 1} to CPU.",
                flush=True
            )

            layer.to("cpu")

    torch.cuda.synchronize(device)

    # Release unused CUDA allocator memory.
    torch.cuda.empty_cache()

    # --------------------------------------------------------
    # 2. MOVE VISION TOWER TO CUDA
    # --------------------------------------------------------

    vision_parameter = next(
        vision_tower.parameters()
    )

    if vision_parameter.device.type != "cuda":

        try:

            print(
                "Moving SigLIP vision tower to CUDA.",
                flush=True
            )

            vision_tower.to(device)

            torch.cuda.synchronize(device)

        except torch.cuda.OutOfMemoryError:

            print(
                "[WARNING] Insufficient VRAM for SigLIP. "
                "Falling back to CPU.",
                flush=True
            )

            vision_tower.to("cpu")

            torch.cuda.empty_cache()

            model._hybrid_active_gemma_gpu_layers = (
                base_layer_count
            )

            return

    model._hybrid_active_gemma_gpu_layers = (
        base_layer_count
    )

    free_bytes, total_bytes = torch.cuda.mem_get_info(
        device
    )

    print(
        f"SigLIP device: {next(vision_tower.parameters()).device}",
        flush=True
    )

    print(
        f"Remaining VRAM: {free_bytes / (1024 ** 3):.2f} GiB",
        flush=True
    )

    print(
        "Vision stage ready.",
        flush=True
    )


def get_available_system_memory_bytes():
    """
    Return currently available physical RAM.

    Windows uses GlobalMemoryStatusEx.
    psutil provides a fallback on other systems.
    """

    try:
        import ctypes

        class MEMORYSTATUSEX(ctypes.Structure):
            _fields_ = [
                ("dwLength", ctypes.c_ulong),
                ("dwMemoryLoad", ctypes.c_ulong),
                ("ullTotalPhys", ctypes.c_ulonglong),
                ("ullAvailPhys", ctypes.c_ulonglong),
                ("ullTotalPageFile", ctypes.c_ulonglong),
                ("ullAvailPageFile", ctypes.c_ulonglong),
                ("ullTotalVirtual", ctypes.c_ulonglong),
                ("ullAvailVirtual", ctypes.c_ulonglong),
                ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
            ]

        memory_status = MEMORYSTATUSEX()

        memory_status.dwLength = ctypes.sizeof(
            MEMORYSTATUSEX
        )

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

        success = kernel32.GlobalMemoryStatusEx(
            ctypes.byref(memory_status)
        )

        if success:
            return int(memory_status.ullAvailPhys)

    except Exception:
        pass

    try:
        import psutil

        return int(
            psutil.virtual_memory().available
        )

    except ImportError:
        return None


def prepare_language_stage(
    model,
    max_gpu_layers: int = 9,
    reserve_gib: float = 1.25
):
    """
    Release the vision encoder's CUDA memory and use the
    available VRAM for additional Gemma transformer layers.

    The original Gemma GPU layers are retained.
    """

    if not torch.cuda.is_available():
        return 0

    device = torch.device("cuda:0")

    gib = 1024 ** 3

    layers = model.language_model.model.layers

    vision_tower = model.vision_tower

    base_layer_count = getattr(
        model,
        "_hybrid_base_gemma_gpu_layers",
        0
    )

    print(
        "\n========== PREPARING GEMMA STAGE ==========",
        flush=True
    )

    # --------------------------------------------------------
    # 1. RELEASE SIGLIP GPU MEMORY
    # --------------------------------------------------------

    vision_parameter = next(
        vision_tower.parameters()
    )

    if vision_parameter.device.type == "cuda":

        print(
            "Moving SigLIP vision tower back to CPU.",
            flush=True
        )

        torch.cuda.synchronize(device)

        vision_tower.to("cpu")

        torch.cuda.synchronize(device)

    # Release unused CUDA memory.
    torch.cuda.empty_cache()

    # --------------------------------------------------------
    # 2. CALCULATE AVAILABLE GPU MEMORY
    # --------------------------------------------------------

    free_bytes, total_bytes = torch.cuda.mem_get_info(
        device
    )

    reserve_bytes = int(
        reserve_gib * gib
    )

    # Never consume the reserved VRAM.
    remaining_budget = max(
        0,
        free_bytes - reserve_bytes
    )

    print(
        f"Available VRAM: {free_bytes / gib:.2f} GiB",
        flush=True
    )

    print(
        f"Reserved VRAM: {reserve_gib:.2f} GiB",
        flush=True
    )

    print(
        f"Additional Gemma weight budget: "
        f"{remaining_budget / gib:.2f} GiB",
        flush=True
    )

    # --------------------------------------------------------
    # 3. MOVE ADDITIONAL GEMMA LAYERS TO CUDA
    # --------------------------------------------------------

    active_gpu_layers = base_layer_count

    for layer_index in range(
        base_layer_count,
        min(max_gpu_layers, len(layers))
    ):

        layer = layers[layer_index]

        layer_parameter = next(
            layer.parameters()
        )

        # Skip a layer already on CUDA.
        if layer_parameter.device.type == "cuda":

            active_gpu_layers = layer_index + 1

            continue

        # Calculate the actual parameter and buffer memory.
        layer_bytes = sum(
            parameter.numel() * parameter.element_size()
            for parameter in layer.parameters()
        )

        layer_bytes += sum(
            buffer.numel() * buffer.element_size()
            for buffer in layer.buffers()
        )

        if layer_bytes > remaining_budget:

            print(
                f"Insufficient VRAM for Gemma layer "
                f"{layer_index + 1}.",
                flush=True
            )

            break

        print(
            f"Moving Gemma layer {layer_index + 1} "
            f"to CUDA ({layer_bytes / (1024 ** 2):.1f} MiB).",
            flush=True
        )

        try:

            layer.to(device)

            torch.cuda.synchronize(device)

            remaining_budget -= layer_bytes

            active_gpu_layers = layer_index + 1

        except torch.cuda.OutOfMemoryError:

            print(
                "[WARNING] CUDA allocation failed. "
                "Keeping remaining layers on CPU.",
                flush=True
            )

            # Restore the current layer if its transfer
            # was only partially completed.
            layer.to("cpu")

            torch.cuda.empty_cache()

            break

    # --------------------------------------------------------
    # 4. PREPARE MEMORY-MAPPED CPU FP32 ATTENTION WEIGHTS
    # --------------------------------------------------------

    prepare_cpu_attention_fp32_mmap(model)

    # --------------------------------------------------------
    # 5. PREPARE MEMORY-MAPPED CPU FP32 MLP WEIGHTS
    # --------------------------------------------------------

    prepare_cpu_mlp_fp32_mmap(model)

    # --------------------------------------------------------
    # 4. REPORT FINAL PLACEMENT
    # --------------------------------------------------------

    model._hybrid_active_gemma_gpu_layers = (
        active_gpu_layers
    )

    torch.cuda.empty_cache()

    free_after, _ = torch.cuda.mem_get_info(
        device
    )

    allocated = torch.cuda.memory_allocated(
        device
    )

    print(
        "\n========== GEMMA STAGE READY ==========",
        flush=True
    )

    print(
        f"SigLIP device: "
        f"{next(vision_tower.parameters()).device}",
        flush=True
    )

    print(
        f"Gemma GPU layers: "
        f"{active_gpu_layers}/{len(layers)}",
        flush=True
    )

    print(
        f"CUDA allocated: {allocated / gib:.2f} GiB",
        flush=True
    )

    print(
        f"Remaining VRAM: {free_after / gib:.2f} GiB",
        flush=True
    )

    return active_gpu_layers


class PaliGemmaInference:

    def __init__(self, model_path: str):
        """
        Load PaliGemma and configure hybrid CPU/GPU execution.
        """

        self._inference_lock = threading.Lock()

        print(
            "\n========== PALIGEMMA MODEL LOADING ==========",
            flush=True
        )

        # Load pretrained weights using the existing
        # memory-mapped checkpoint loader.
        with progress_heartbeat(
            "PaliGemma checkpoint loading"
        ):

            self.model, tokenizer = load_hf_model(
                model_path
            )
            # Keep the checkpoint location available for the
            # persistent CPU MLP memory-mapped cache.
            self.model._hybrid_checkpoint_dir = str(
                Path(model_path).resolve()
            )

        self.model.eval()

        # Verify that the base model remains on CPU.
        model_device = next(
            self.model.parameters()
        ).device

        if model_device != DEVICE:

            raise RuntimeError(
                f"Expected base model on {DEVICE}, "
                f"but found {model_device}."
            )

        # ----------------------------------------------------
        # CONFIGURE HYBRID GEMMA EXECUTION
        # ----------------------------------------------------

        self.gpu_layer_count = configure_hybrid_gpu_offload(
            self.model,
            max_gpu_layers=8,
            reserve_gib=1.25
        )
        print(
            "SigLIP execution device:",
            next(self.model.vision_tower.parameters()).device,
            flush=True
        )

        # ----------------------------------------------------
        # INITIALIZE IMAGE PROCESSOR
        # ----------------------------------------------------

        num_image_tokens = (
            self.model.config.vision_config.num_image_tokens
        )

        image_size = (
            self.model.config.vision_config.image_size
        )

        self.processor = PaliGemmaProcessor(
            tokenizer,
            num_image_tokens,
            image_size
        )

        self.device = DEVICE

        print(
            "\nPaliGemma model loaded successfully.",
            flush=True
        )

        print(
            f"Base model device: {self.device}",
            flush=True
        )

        print(
            f"Gemma GPU layers: {self.gpu_layer_count}/"
            f"{len(self.model.language_model.model.layers)}",
            flush=True
        )

        print(
            f"Image resolution: {image_size} x {image_size}",
            flush=True
        )

        print(
            f"Image tokens: {num_image_tokens}",
            flush=True
        )

    # --------------------------------------------------------
    # ANALYZE IN-MEMORY IMAGE
    # --------------------------------------------------------

    def analyze_image(
        self,
        image: Image.Image,
        prompt: str,
        max_tokens_to_generate: int = 100,
        temperature: float = 0.8,
        top_p: float = 0.9,
        do_sample: bool = False,
    ):
        """
        Analyze an in-memory image.

        This is the main method that FastAPI will call.
        """

        if not prompt or not prompt.strip():

            raise ValueError(
                "Prompt cannot be empty."
            )

        with self._inference_lock:

            print(
                "\n========== NEW INFERENCE REQUEST ==========",
                flush=True
            )

            with torch.inference_mode():

                answer, elapsed = generate_answer(
                    model=self.model,
                    processor=self.processor,
                    prompt=prompt,
                    image=image,
                    max_tokens_to_generate=max_tokens_to_generate,
                    temperature=temperature,
                    top_p=top_p,
                    do_sample=do_sample
                )

        return {
            "answer": answer,
            "generation_time_seconds": round(elapsed, 3)
        }

    # --------------------------------------------------------
    # ANALYZE IMAGE FILE
    # --------------------------------------------------------

    def analyze_image_file(
        self,
        image_file_path: str,
        prompt: str,
        max_tokens_to_generate: int = 100,
        temperature: float = 0.8,
        top_p: float = 0.9,
        do_sample: bool = False,
    ):
        """
        Analyze an image supplied through a filesystem path.
        """

        with Image.open(image_file_path) as image:

            return self.analyze_image(
                image=image,
                prompt=prompt,
                max_tokens_to_generate=max_tokens_to_generate,
                temperature=temperature,
                top_p=top_p,
                do_sample=do_sample
            )


# ============================================================
# ORIGINAL COMMAND-LINE INTERFACE
# ============================================================

def main(
    model_path: str = None,
    prompt: str = None,
    image_file_path: str = None,
    max_tokens_to_generate: int = 100,
    temperature: float = 0.8,
    top_p: float = 0.9,
    do_sample: bool = False,
):
    """
    Preserve the original Fire command-line interface.
    """

    if not model_path:

        raise ValueError(
            "A model_path must be provided."
        )

    if not image_file_path:

        raise ValueError(
            "An image_file_path must be provided."
        )

    if not prompt:

        raise ValueError(
            "A prompt must be provided."
        )

    inference_service = PaliGemmaInference(
        model_path
    )

    result = inference_service.analyze_image_file(
        image_file_path=image_file_path,
        prompt=prompt,
        max_tokens_to_generate=max_tokens_to_generate,
        temperature=temperature,
        top_p=top_p,
        do_sample=do_sample
    )

    print(
        "\n========== FINAL RESULT =========="
    )

    print("Prompt:", prompt)

    print("Answer:", result["answer"])

    print(
        f"Generation time: "
        f"{result['generation_time_seconds']:.3f} seconds"
    )

    return result["answer"]


# ============================================================
# APPLICATION ENTRY POINT
# ============================================================

if __name__ == "__main__":

    fire.Fire(main)