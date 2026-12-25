import gc
import json
import math
import os
import shutil

from pathlib import Path
from typing import Tuple

import torch

from safetensors import safe_open
from transformers import AutoTokenizer

from modeling_gemma import (
    PaliGemmaForConditionalGeneration,
    PaliGemmaConfig,
)


# Each checkpoint tensor will be converted in smaller chunks.
# This prevents loading a complete large FP32 tensor into RAM.
CHUNK_SIZE_MB = 32

# The model uses FP16 weights stored in a memory-mapped file.
MODEL_DTYPE = torch.float16

CACHE_FORMAT_VERSION = 1


def _get_checkpoint_layout(model_path: Path):
    """
    Read checkpoint metadata and calculate the position of every
    tensor inside one contiguous memory-mapped FP16 file.

    No model weights are loaded into RAM during this operation.
    """

    index_path = model_path / "model.safetensors.index.json"

    with open(index_path, "r", encoding="utf-8") as file:
        index = json.load(file)

    weight_map = index["weight_map"]

    records = []
    total_elements = 0

    shard_names = sorted(set(weight_map.values()))

    for shard_name in shard_names:

        shard_path = model_path / shard_name

        if not shard_path.exists():
            raise FileNotFoundError(
                f"Checkpoint shard not found: {shard_path}"
            )

        with safe_open(
            str(shard_path),
            framework="pt",
            device="cpu",
        ) as checkpoint:

            for key in checkpoint.keys():

                if key not in weight_map:
                    raise RuntimeError(
                        f"Unexpected checkpoint tensor: {key}"
                    )

                if weight_map[key] != shard_name:
                    raise RuntimeError(
                        f"Incorrect shard mapping for {key}"
                    )

                # Read tensor dimensions without loading tensor contents.
                tensor_slice = checkpoint.get_slice(key)

                shape = tuple(tensor_slice.get_shape())

                num_elements = math.prod(shape)

                records.append({
                    "name": key,
                    "shard": shard_name,
                    "shape": shape,
                    "num_elements": num_elements,
                    "offset": total_elements,
                })

                total_elements += num_elements

    if len(records) != len(weight_map):
        raise RuntimeError(
            "Checkpoint index and shard contents do not match."
        )

    return records, total_elements


def _get_cache_metadata(model_path: Path, records, total_elements):
    """
    Create a manifest that identifies the source checkpoint
    and the expected FP16 cache.
    """

    shard_metadata = {}

    for record in records:

        shard_name = record["shard"]

        if shard_name in shard_metadata:
            continue

        shard_path = model_path / shard_name
        stat = shard_path.stat()

        shard_metadata[shard_name] = {
            "size": stat.st_size,
            "modified": stat.st_mtime_ns,
        }

    index_path = model_path / "model.safetensors.index.json"

    return {
        "format_version": CACHE_FORMAT_VERSION,
        "dtype": "float16",
        "total_elements": total_elements,
        "tensor_count": len(records),
        "index_modified": index_path.stat().st_mtime_ns,
        "shards": shard_metadata,
    }


def _copy_tensor_in_chunks(
    source_slice,
    destination,
    shape,
):
    """
    Convert one Safetensors tensor from FP32 to FP16 incrementally.

    The destination is backed by a memory-mapped file.
    """

    if len(shape) == 0:

        source_tensor = source_slice[:]

        destination.copy_(
            source_tensor.to(dtype=MODEL_DTYPE)
        )

        del source_tensor
        return

    # Calculate how many rows fit into one processing chunk.
    max_elements = CHUNK_SIZE_MB * 1024 * 1024 // 4

    row_elements = math.prod(shape[1:]) if len(shape) > 1 else 1

    rows_per_chunk = max(
        1,
        max_elements // row_elements,
    )

    for start in range(0, shape[0], rows_per_chunk):

        end = min(
            start + rows_per_chunk,
            shape[0],
        )

        # Read only the required section of the checkpoint tensor.
        source_tensor = source_slice[start:end]

        # Convert FP32 weights to FP16.
        converted_tensor = source_tensor.to(
            dtype=MODEL_DTYPE
        )

        # Write directly into the memory-mapped destination.
        destination[start:end].copy_(converted_tensor)

        # Release temporary tensors before processing the next chunk.
        del source_tensor
        del converted_tensor


def _prepare_fp16_mmap(
    model_path: Path,
    records,
    total_elements,
):
    """
    Create or reuse the memory-mapped FP16 checkpoint.

    The resulting file stores all model parameters contiguously.
    """

    cache_path = (
        model_path.parent /
        f"{model_path.name}.fp16.mmap"
    )

    manifest_path = Path(str(cache_path) + ".json")

    expected_bytes = total_elements * torch.tensor(
        [],
        dtype=MODEL_DTYPE,
    ).element_size()

    expected_manifest = _get_cache_metadata(
        model_path,
        records,
        total_elements,
    )

    # Reuse an existing cache only when its metadata matches.
    if cache_path.exists() and manifest_path.exists():

        try:

            with open(manifest_path, "r", encoding="utf-8") as file:
                existing_manifest = json.load(file)

            cache_valid = (
                existing_manifest == expected_manifest
                and cache_path.stat().st_size == expected_bytes
            )

            if cache_valid:

                print("Reusing existing FP16 memory-mapped weights.")

                return torch.from_file(
                    str(cache_path),
                    shared=True,
                    size=total_elements,
                    dtype=MODEL_DTYPE,
                )

        except (OSError, ValueError, json.JSONDecodeError):
            pass

    # Check disk space before creating the converted checkpoint.
    free_bytes = shutil.disk_usage(
        model_path.parent
    ).free

    required_bytes = expected_bytes + 512 * 1024 * 1024

    if free_bytes < required_bytes:
        raise RuntimeError(
            "Insufficient disk space for the FP16 checkpoint cache. "
            f"Required approximately {required_bytes / 1024**3:.2f} GiB; "
            f"available {free_bytes / 1024**3:.2f} GiB."
        )

    print("\nCreating FP16 memory-mapped checkpoint.")
    print(f"Destination: {cache_path}")
    print(f"Expected size: {expected_bytes / 1024**3:.2f} GiB")

    # Create the destination file at its final expected size.
    with open(cache_path, "wb") as file:
        file.truncate(expected_bytes)

    # Map the file into the process address space.
    mapped_weights = torch.from_file(
        str(cache_path),
        shared=True,
        size=total_elements,
        dtype=MODEL_DTYPE,
    )

    # Group checkpoint records by shard.
    records_by_shard = {}

    for record in records:

        records_by_shard.setdefault(
            record["shard"], []
        ).append(record)

    try:

        # Process one checkpoint shard at a time.
        for shard_name, shard_records in records_by_shard.items():

            shard_path = model_path / shard_name

            print(f"\nProcessing: {shard_name}")

            with safe_open(
                str(shard_path),
                framework="pt",
                device="cpu",
            ) as checkpoint:

                for record in shard_records:

                    key = record["name"]
                    shape = record["shape"]

                    start = record["offset"]
                    end = start + record["num_elements"]

                    destination = mapped_weights[
                        start:end
                    ].view(shape)

                    source_slice = checkpoint.get_slice(key)

                    _copy_tensor_in_chunks(
                        source_slice,
                        destination,
                        shape,
                    )

                    del destination

                    print(
                        f"  Converted: {key}",
                        flush=True,
                    )

            gc.collect()

        # Save the manifest only after successful conversion.
        temporary_manifest = Path(
            str(manifest_path) + ".tmp"
        )

        with open(
            temporary_manifest,
            "w",
            encoding="utf-8",
        ) as file:

            json.dump(
                expected_manifest,
                file,
                indent=2,
            )

        os.replace(
            temporary_manifest,
            manifest_path,
        )

        print("\nFP16 memory-mapped checkpoint created.")

        return mapped_weights

    except Exception:

        del mapped_weights
        gc.collect()

        if cache_path.exists():
            cache_path.unlink()

        if manifest_path.exists():
            manifest_path.unlink()

        raise


def _restore_non_persistent_buffers(model):
    """
    Meta-device initialization also creates non-persistent buffers
    on the meta device.

    Recreate those buffers on the CPU because they are not stored
    inside the Safetensors checkpoint.
    """

    for module in model.modules():

        # Restore Gemma rotary inverse frequencies.
        if (
            hasattr(module, "inv_freq")
            and hasattr(module, "dim")
            and hasattr(module, "base")
        ):

            inv_freq = 1.0 / (
                module.base ** (
                    torch.arange(
                        0,
                        module.dim,
                        2,
                        dtype=torch.float32,
                    ) / module.dim
                )
            )

            module.inv_freq = inv_freq

        # Restore SigLIP vision positional indices.
        if (
            hasattr(module, "position_ids")
            and hasattr(module, "num_positions")
        ):

            module.position_ids = torch.arange(
                module.num_positions,
                dtype=torch.long,
            ).expand((1, -1))


def load_hf_model(
    model_path: str,
) -> Tuple[PaliGemmaForConditionalGeneration, AutoTokenizer]:
    """
    Load the custom PaliGemma implementation using disk-backed FP16
    checkpoint weights.

    The model architecture is initialized on the meta device.
    Checkpoint weights are converted incrementally and assigned
    without creating another complete FP32 copy in RAM.
    """

    model_dir = Path(model_path)

    if not model_dir.is_dir():
        raise FileNotFoundError(
            f"Model directory not found: {model_dir}"
        )

    print("\n========== LOADING TOKENIZER ==========")

    tokenizer = AutoTokenizer.from_pretrained(
        str(model_dir),
        padding_side="right",
        local_files_only=True,
    )

    # Load the model configuration.
    with open(
        model_dir / "config.json",
        "r",
        encoding="utf-8",
    ) as file:

        model_config_data = json.load(file)

    config = PaliGemmaConfig(**model_config_data)

    print("\n========== INSPECTING CHECKPOINT ==========")

    records, total_elements = _get_checkpoint_layout(
        model_dir
    )

    print("Checkpoint tensors:", len(records))
    print(
        "FP16 weight size:",
        f"{total_elements * 2 / 1024**3:.2f} GiB",
    )

    print("\n========== INITIALIZING META MODEL ==========")

    # Construct the entire architecture without allocating its weights.
    with torch.device("meta"):

        model = PaliGemmaForConditionalGeneration(config)

        # Establish the shared embedding/output weight relationship.
        model.tie_weights()

    print("Meta model initialized.")

    print("\n========== PREPARING FP16 WEIGHTS ==========")

    mapped_weights = _prepare_fp16_mmap(
        model_dir,
        records,
        total_elements,
    )

    print("\n========== CREATING PARAMETER MAPPING ==========")

    # Each model parameter references a view into the same memory-mapped
    # storage. These views do not create full copies of the weights.
    mapped_state_dict = {}

    for record in records:

        start = record["offset"]
        end = start + record["num_elements"]

        mapped_state_dict[record["name"]] = (
            mapped_weights[start:end].view(
                record["shape"]
            )
        )

    print("Mapped tensors:", len(mapped_state_dict))

    print("\n========== ASSIGNING MODEL WEIGHTS ==========")

    # assign=True replaces meta parameters with the supplied tensors.
    incompatible_keys = model.load_state_dict(
        mapped_state_dict,
        strict=False,
        assign=True,
    )

    missing_keys = set(incompatible_keys.missing_keys)
    unexpected_keys = set(incompatible_keys.unexpected_keys)

    # The output head is intentionally absent because it shares
    # its weight with the input embedding table.
    expected_missing = {
        "language_model.lm_head.weight"
    }

    if missing_keys != expected_missing:
        raise RuntimeError(
            f"Unexpected missing model parameters: {missing_keys}"
        )

    if unexpected_keys:
        raise RuntimeError(
            f"Unexpected checkpoint parameters: {unexpected_keys}"
        )

    # Restore the tied embedding and output projection relationship.
    model.tie_weights()

    if (
        model.language_model.lm_head.weight
        is not model.language_model.model.embed_tokens.weight
    ):
        raise RuntimeError(
            "Language-model embedding weights are not tied correctly."
        )

    # Restore CPU positional buffers that were initially on meta.
    _restore_non_persistent_buffers(model)

    model.eval()

    # Remove temporary Python references. Model parameters retain
    # references to the memory-mapped storage.
    del mapped_state_dict
    del mapped_weights

    gc.collect()

    print("\n========== MODEL LOADING COMPLETE ==========")
    print("Model dtype: FP16")
    print("Model device: CPU")
    print("Loaded checkpoint tensors:", len(records))
    print("Missing tied-weight alias: Expected")
    print("Unexpected tensors: 0")
    print("Weight tying: Verified")

    return model, tokenizer