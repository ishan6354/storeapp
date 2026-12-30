import torch

from clip import CLIP
from decoder import VAE_Decoder
from diffusion import Diffusion

import model_converter


def preload_models_from_standard_weights(
    checkpoint_path: str,
    dtype: torch.dtype = torch.float16,
) -> dict:
    """
    Load Stable Diffusion models without allocating duplicate
    parameter storage.

    Models are constructed on the meta device. Checkpoint
    tensors are loaded individually and assigned directly
    to the corresponding model parameters.

    All components initially reside in system RAM.
    The inference pipeline moves them individually to GPU.
    """

    if not checkpoint_path:
        raise ValueError("A model checkpoint path is required.")

    if dtype not in (torch.float16, torch.float32):
        raise ValueError(
            "Model dtype must be float16 or float32."
        )

    # Construct architecture without allocating parameter storage.
    with torch.device("meta"):
        models = {
            "clip": CLIP(),
            "diffusion": Diffusion(),
            "decoder": VAE_Decoder(),
        }

    # Read checkpoint tensors individually and convert precision.
    state_dict = model_converter.load_from_standard_weights(
        checkpoint_path,
        "cpu",
        dtype=dtype,
    )

    required_components = (
        "clip",
        "diffusion",
        "decoder",
    )

    try:

        for name in required_components:

            if name not in state_dict:
                raise ValueError(
                    f"Checkpoint is missing component: {name}"
                )

            # assign=True attaches the checkpoint tensors directly
            # instead of copying them into newly allocated parameters.
            models[name].load_state_dict(
                state_dict[name],
                strict=True,
                assign=True,
            )

            models[name].eval()

            # Verify that the component has no uninitialized
            # meta-device parameters or buffers remaining.
            for key, tensor in models[name].state_dict().items():

                if tensor.device.type == "meta":
                    raise RuntimeError(
                        f"Uninitialized tensor: {name}.{key}"
                    )

    finally:
        # The models retain references to their assigned tensors.
        del state_dict

    return models
