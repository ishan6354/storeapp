from typing import Optional, Tuple, Callable

import torch
import torch.nn as nn

from config import SiglipVisionConfig


# ============================================================
# SIGLIP VISION EMBEDDINGS
# ============================================================

class SiglipVisionEmbeddings(nn.Module):

    def __init__(self, config: SiglipVisionConfig):
        super().__init__()

        self.config = config
        self.embed_dim = config.hidden_size
        self.image_size = config.image_size
        self.patch_size = config.patch_size

        # Divide the image into non-overlapping patches.
        self.patch_embedding = nn.Conv2d(
            in_channels=config.num_channels,
            out_channels=self.embed_dim,
            kernel_size=self.patch_size,
            stride=self.patch_size,
            padding="valid",
        )

        # Calculate the number of patches.
        self.num_patches = (
            self.image_size // self.patch_size
        ) ** 2

        self.num_positions = self.num_patches

        # Learnable positional embeddings.
        self.position_embedding = nn.Embedding(
            self.num_positions,
            self.embed_dim
        )

        # Position indices are not part of the checkpoint.
        self.register_buffer(
            "position_ids",
            torch.arange(self.num_positions).expand((1, -1)),
            persistent=False,
        )

    def forward(
        self,
        pixel_values: torch.FloatTensor
    ) -> torch.Tensor:

        # Input: [Batch, Channels, Height, Width].
        _, _, height, width = pixel_values.shape

        # Convert image regions into patch embeddings.
        patch_embeds = self.patch_embedding(pixel_values)

        # Flatten the spatial dimensions.
        embeddings = patch_embeds.flatten(2)

        # [Batch, Embed_Dim, Patches] -> [Batch, Patches, Embed_Dim].
        embeddings = embeddings.transpose(1, 2)

        # Add positional information.
        embeddings = embeddings + self.position_embedding(
            self.position_ids
        )

        return embeddings


# ============================================================
# SIGLIP ATTENTION
# ============================================================

class SiglipAttention(nn.Module):

    def __init__(self, config):
        super().__init__()

        self.config = config

        self.embed_dim = config.hidden_size
        self.num_heads = config.num_attention_heads

        self.head_dim = (
            self.embed_dim // self.num_heads
        )

        self.scale = self.head_dim ** -0.5

        self.dropout = config.attention_dropout

        # Query, key and value projections.
        self.k_proj = nn.Linear(
            self.embed_dim,
            self.embed_dim
        )

        self.v_proj = nn.Linear(
            self.embed_dim,
            self.embed_dim
        )

        self.q_proj = nn.Linear(
            self.embed_dim,
            self.embed_dim
        )

        # Final output projection.
        self.out_proj = nn.Linear(
            self.embed_dim,
            self.embed_dim
        )

    def forward(
        self,
        hidden_states: torch.Tensor,
    ) -> Tuple[torch.Tensor, Optional[torch.Tensor]]:

        batch_size, seq_len, _ = hidden_states.size()

        # ----------------------------------------------------
        # QUERY, KEY AND VALUE PROJECTIONS
        # ----------------------------------------------------

        query_states = self.q_proj(hidden_states)
        key_states = self.k_proj(hidden_states)
        value_states = self.v_proj(hidden_states)

        # Separate attention heads.
        query_states = query_states.view(
            batch_size,
            seq_len,
            self.num_heads,
            self.head_dim
        ).transpose(1, 2)

        key_states = key_states.view(
            batch_size,
            seq_len,
            self.num_heads,
            self.head_dim
        ).transpose(1, 2)

        value_states = value_states.view(
            batch_size,
            seq_len,
            self.num_heads,
            self.head_dim
        ).transpose(1, 2)

        # ----------------------------------------------------
        # CHUNKED SCALED DOT-PRODUCT ATTENTION
        # ----------------------------------------------------

        # Process smaller groups of queries to limit the size
        # of individual attention computations.
        attention_chunk_size = 128

        attention_outputs = []

        for chunk_start in range(
            0,
            seq_len,
            attention_chunk_size
        ):

            chunk_end = min(
                chunk_start + attention_chunk_size,
                seq_len
            )

            query_chunk = query_states[
                :, :, chunk_start:chunk_end, :
            ]

            # Vision attention is bidirectional.
            chunk_output = nn.functional.scaled_dot_product_attention(
                query_chunk,
                key_states,
                value_states,
                dropout_p=(
                    self.dropout
                    if self.training
                    else 0.0
                ),
                is_causal=False,
            )

            attention_outputs.append(chunk_output)

        # Reconstruct the complete sequence.
        attn_output = torch.cat(
            attention_outputs,
            dim=2
        )

        # ----------------------------------------------------
        # RECONSTRUCT ATTENTION OUTPUT
        # ----------------------------------------------------

        attn_output = attn_output.transpose(
            1, 2
        ).contiguous()

        attn_output = attn_output.reshape(
            batch_size,
            seq_len,
            self.embed_dim
        )

        attn_output = self.out_proj(attn_output)

        # Attention weights are not needed during inference.
        return attn_output, None


# ============================================================
# SIGLIP MLP
# ============================================================

class SiglipMLP(nn.Module):

    def __init__(self, config):
        super().__init__()

        self.config = config

        self.fc1 = nn.Linear(
            config.hidden_size,
            config.intermediate_size
        )

        self.fc2 = nn.Linear(
            config.intermediate_size,
            config.hidden_size
        )

    def forward(
        self,
        hidden_states: torch.Tensor
    ) -> torch.Tensor:

        # Expand the hidden representation.
        hidden_states = self.fc1(hidden_states)

        # Apply GELU activation.
        hidden_states = nn.functional.gelu(
            hidden_states,
            approximate="tanh"
        )

        # Project back to the original dimension.
        hidden_states = self.fc2(hidden_states)

        return hidden_states


# ============================================================
# SIGLIP ENCODER LAYER
# ============================================================

class SiglipEncoderLayer(nn.Module):

    def __init__(self, config: SiglipVisionConfig):
        super().__init__()

        self.embed_dim = config.hidden_size

        self.self_attn = SiglipAttention(config)

        self.layer_norm1 = nn.LayerNorm(
            self.embed_dim,
            eps=config.layer_norm_eps
        )

        self.mlp = SiglipMLP(config)

        self.layer_norm2 = nn.LayerNorm(
            self.embed_dim,
            eps=config.layer_norm_eps
        )

    def forward(
        self,
        hidden_states: torch.Tensor
    ) -> torch.Tensor:

        # ----------------------------------------------------
        # SELF ATTENTION
        # ----------------------------------------------------

        residual = hidden_states

        hidden_states = self.layer_norm1(hidden_states)

        hidden_states, _ = self.self_attn(hidden_states)

        hidden_states = residual + hidden_states

        # ----------------------------------------------------
        # FEED-FORWARD NETWORK
        # ----------------------------------------------------

        residual = hidden_states

        hidden_states = self.layer_norm2(hidden_states)

        hidden_states = self.mlp(hidden_states)

        hidden_states = residual + hidden_states

        return hidden_states


# ============================================================
# SIGLIP ENCODER WITH LAYER-LEVEL PROGRESS
# ============================================================

class SiglipEncoder(nn.Module):

    def __init__(self, config: SiglipVisionConfig):
        super().__init__()

        self.config = config

        self.layers = nn.ModuleList(
            [
                SiglipEncoderLayer(config)
                for _ in range(config.num_hidden_layers)
            ]
        )

    def forward(
        self,
        inputs_embeds: torch.Tensor,
        progress_callback: Optional[Callable] = None
    ) -> torch.Tensor:

        hidden_states = inputs_embeds

        total_layers = len(self.layers)

        for layer_index, encoder_layer in enumerate(self.layers):

            # Execute one vision transformer layer.
            hidden_states = encoder_layer(hidden_states)

            # Report progress only after the layer finishes.
            if progress_callback is not None:

                progress_callback(
                    layer_index + 1,
                    total_layers
                )

        return hidden_states


# ============================================================
# SIGLIP VISION TRANSFORMER
# ============================================================

class SiglipVisionTransformer(nn.Module):

    def __init__(self, config: SiglipVisionConfig):
        super().__init__()

        self.config = config

        embed_dim = config.hidden_size

        self.embeddings = SiglipVisionEmbeddings(config)

        self.encoder = SiglipEncoder(config)

        self.post_layernorm = nn.LayerNorm(
            embed_dim,
            eps=config.layer_norm_eps
        )

    def forward(
        self,
        pixel_values: torch.Tensor,
        progress_callback: Optional[Callable] = None
    ) -> torch.Tensor:

        # Convert image pixels into patch embeddings.
        hidden_states = self.embeddings(pixel_values)

        # Run the vision transformer layers.
        last_hidden_state = self.encoder(
            inputs_embeds=hidden_states,
            progress_callback=progress_callback
        )

        # Final normalization.
        last_hidden_state = self.post_layernorm(
            last_hidden_state
        )

        return last_hidden_state


# ============================================================
# SIGLIP VISION MODEL
# ============================================================

class SiglipVisionModel(nn.Module):

    def __init__(self, config: SiglipVisionConfig):
        super().__init__()

        self.config = config

        self.vision_model = SiglipVisionTransformer(config)

    def forward(
        self,
        pixel_values: torch.Tensor,
        progress_callback: Optional[Callable] = None
    ) -> Tuple[torch.Tensor]:

        return self.vision_model(
            pixel_values=pixel_values,
            progress_callback=progress_callback
        )