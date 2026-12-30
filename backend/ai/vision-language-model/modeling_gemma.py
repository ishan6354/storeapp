import math
import os
import time
from typing import Optional, Tuple, Callable

import torch
from torch import nn

from modeling_siglip import SiglipVisionModel
from config import GemmaConfig, PaliGemmaConfig


# ============================================================
# GEMMA RMS NORMALIZATION
# ============================================================

class GemmaRMSNorm(nn.Module):

    def __init__(
        self,
        dim: int,
        eps: float = 1e-6
    ):
        super().__init__()

        self.eps = eps

        self.weight = nn.Parameter(
            torch.zeros(dim)
        )

    def _norm(self, x):

        return x * torch.rsqrt(
            x.pow(2).mean(-1, keepdim=True) + self.eps
        )

    def forward(self, x):

        # Calculate normalization in FP32 for numerical stability.
        output = self._norm(x.float())

        output = output * (
            1.0 + self.weight.float()
        )

        return output.type_as(x)


# ============================================================
# GEMMA ROTARY POSITIONAL EMBEDDINGS
# ============================================================

class GemmaRotaryEmbedding(nn.Module):

    def __init__(
        self,
        dim,
        max_position_embeddings=2048,
        base=10000
    ):
        super().__init__()

        self.dim = dim

        self.max_position_embeddings = (
            max_position_embeddings
        )

        self.base = base

        inv_freq = 1.0 / (
            self.base ** (
                torch.arange(
                    0,
                    self.dim,
                    2,
                    dtype=torch.int64
                ).float() / self.dim
            )
        )

        # This buffer is not stored in the checkpoint.
        self.register_buffer(
            "inv_freq",
            tensor=inv_freq,
            persistent=False
        )

    @torch.no_grad()
    def forward(self, x, position_ids):

        inv_freq_expanded = (
            self.inv_freq[None, :, None]
            .float()
            .expand(position_ids.shape[0], -1, -1)
        )

        position_ids_expanded = position_ids[
            :, None, :
        ].float()

        with torch.autocast(
            device_type="cpu",
            enabled=False
        ):

            freqs = (
                inv_freq_expanded.float()
                @ position_ids_expanded.float()
            ).transpose(1, 2)

            emb = torch.cat(
                (freqs, freqs),
                dim=-1
            )

            cos = emb.cos()
            sin = emb.sin()

        return (
            cos.to(dtype=x.dtype),
            sin.to(dtype=x.dtype)
        )


# ============================================================
# ROTARY HELPER FUNCTIONS
# ============================================================

def rotate_half(x):

    x1 = x[..., :x.shape[-1] // 2]

    x2 = x[..., x.shape[-1] // 2:]

    return torch.cat(
        (-x2, x1),
        dim=-1
    )


def apply_rotary_pos_emb(
    q,
    k,
    cos,
    sin,
    unsqueeze_dim=1
):

    cos = cos.unsqueeze(unsqueeze_dim)

    sin = sin.unsqueeze(unsqueeze_dim)

    q_embed = (
        q * cos
        + rotate_half(q) * sin
    )

    k_embed = (
        k * cos
        + rotate_half(k) * sin
    )

    return q_embed, k_embed


# ============================================================
# GEMMA MLP
# ============================================================

class GemmaMLP(nn.Module):

    def __init__(self, config):
        super().__init__()

        self.config = config

        self.hidden_size = config.hidden_size

        self.intermediate_size = config.intermediate_size

        self.gate_proj = nn.Linear(
            self.hidden_size,
            self.intermediate_size,
            bias=False
        )

        self.up_proj = nn.Linear(
            self.hidden_size,
            self.intermediate_size,
            bias=False
        )

        self.down_proj = nn.Linear(
            self.intermediate_size,
            self.hidden_size,
            bias=False
        )

    def forward(self, x):

        # Preserve the incoming activation precision.
        input_dtype = x.dtype

        # Use the precision of the MLP weights.
        # GPU MLPs remain FP16; optimized CPU MLPs use FP32.
        compute_dtype = self.gate_proj.weight.dtype

        # Convert activations when the MLP weights use
        # a different precision.
        if x.dtype != compute_dtype:
            x = x.to(dtype=compute_dtype)

        # Gate projection and GELU activation.
        gate = nn.functional.gelu(
            self.gate_proj(x),
            approximate="tanh"
        )

        # Up projection.
        up = self.up_proj(x)

        # Down projection.
        output = self.down_proj(gate * up)

        # Restore the incoming activation dtype.
        # This preserves the existing residual connection.
        if output.dtype != input_dtype:
            output = output.to(dtype=input_dtype)

        return output


# ============================================================
# GEMMA ATTENTION WITH KV CACHING
# ============================================================

class GemmaAttention(nn.Module):

    def __init__(
        self,
        config: GemmaConfig,
        layer_idx: Optional[int] = None
    ):
        super().__init__()

        self.config = config

        self.layer_idx = layer_idx

        self.attention_dropout = config.attention_dropout

        self.hidden_size = config.hidden_size

        self.num_heads = config.num_attention_heads

        self.head_dim = config.head_dim

        self.num_key_value_heads = (
            config.num_key_value_heads
        )

        self.num_key_value_groups = (
            self.num_heads // self.num_key_value_heads
        )

        self.max_position_embeddings = (
            config.max_position_embeddings
        )

        self.rope_theta = config.rope_theta

        self.is_causal = True

        assert self.hidden_size % self.num_heads == 0

        # Query projection.
        self.q_proj = nn.Linear(
            self.hidden_size,
            self.num_heads * self.head_dim,
            bias=config.attention_bias
        )

        # Key projection.
        self.k_proj = nn.Linear(
            self.hidden_size,
            self.num_key_value_heads * self.head_dim,
            bias=config.attention_bias
        )

        # Value projection.
        self.v_proj = nn.Linear(
            self.hidden_size,
            self.num_key_value_heads * self.head_dim,
            bias=config.attention_bias
        )

        # Output projection.
        self.o_proj = nn.Linear(
            self.num_heads * self.head_dim,
            self.hidden_size,
            bias=config.attention_bias
        )

        # Rotary positional embeddings.
        self.rotary_emb = GemmaRotaryEmbedding(
            self.head_dim,
            max_position_embeddings=self.max_position_embeddings,
            base=self.rope_theta
        )

    def forward(
        self,
        hidden_states: torch.Tensor,
        attention_mask: Optional[torch.Tensor] = None,
        position_ids: Optional[torch.LongTensor] = None,
        past_key_value: Optional[Tuple[torch.Tensor, torch.Tensor]] = None,
        use_cache: bool = False,
        **kwargs,
    ):

        batch_size, query_length, _ = hidden_states.size()

        # ----------------------------------------------------
        # 1. QUERY, KEY AND VALUE PROJECTIONS
        # ----------------------------------------------------

        query_states = self.q_proj(hidden_states)

        key_states = self.k_proj(hidden_states)

        value_states = self.v_proj(hidden_states)

        # Separate attention heads.
        query_states = query_states.view(
            batch_size,
            query_length,
            self.num_heads,
            self.head_dim
        ).transpose(1, 2)

        key_states = key_states.view(
            batch_size,
            query_length,
            self.num_key_value_heads,
            self.head_dim
        ).transpose(1, 2)

        value_states = value_states.view(
            batch_size,
            query_length,
            self.num_key_value_heads,
            self.head_dim
        ).transpose(1, 2)

        # ----------------------------------------------------
        # 2. ROTARY POSITIONAL EMBEDDINGS
        # ----------------------------------------------------

        cos, sin = self.rotary_emb(
            value_states,
            position_ids
        )

        query_states, key_states = apply_rotary_pos_emb(
            query_states,
            key_states,
            cos,
            sin
        )

        # ----------------------------------------------------
        # 3. APPEND PREVIOUS KV CACHE
        # ----------------------------------------------------

        if past_key_value is not None:

            past_keys, past_values = past_key_value

            key_states = torch.cat(
                [past_keys, key_states],
                dim=2
            )

            value_states = torch.cat(
                [past_values, value_states],
                dim=2
            )

        # Store compact KV heads in the cache.
        present_key_value = (
            (key_states, value_states)
            if use_cache
            else None
        )

        # ----------------------------------------------------
        # 4. GROUPED-QUERY ATTENTION
        # ----------------------------------------------------

        key_states_for_attention = key_states.repeat_interleave(
            self.num_key_value_groups,
            dim=1
        )

        value_states_for_attention = value_states.repeat_interleave(
            self.num_key_value_groups,
            dim=1
        )

        if attention_mask is None:

            raise ValueError(
                "Gemma attention requires an attention mask."
            )

        # ----------------------------------------------------
        # 5. CHUNKED SCALED DOT-PRODUCT ATTENTION
        # ----------------------------------------------------

        attention_chunk_size = 128

        attention_outputs = []

        for chunk_start in range(
            0,
            query_length,
            attention_chunk_size
        ):

            chunk_end = min(
                chunk_start + attention_chunk_size,
                query_length
            )

            query_chunk = query_states[
                :, :, chunk_start:chunk_end, :
            ]

            attention_mask_chunk = attention_mask[
                :, :, chunk_start:chunk_end, :
            ]

            chunk_output = nn.functional.scaled_dot_product_attention(
                query_chunk,
                key_states_for_attention,
                value_states_for_attention,
                attn_mask=attention_mask_chunk,
                dropout_p=(
                    self.attention_dropout
                    if self.training
                    else 0.0
                ),
                is_causal=False
            )

            attention_outputs.append(chunk_output)

        attn_output = torch.cat(
            attention_outputs,
            dim=2
        )

        # ----------------------------------------------------
        # 6. RECONSTRUCT ATTENTION OUTPUT
        # ----------------------------------------------------

        attn_output = attn_output.transpose(
            1, 2
        ).contiguous()

        attn_output = attn_output.reshape(
            batch_size,
            query_length,
            -1
        )

        attn_output = self.o_proj(attn_output)

        return (
            attn_output,
            None,
            present_key_value
        )


# ============================================================
# GEMMA DECODER LAYER
# ============================================================

class GemmaDecoderLayer(nn.Module):

    def __init__(
        self,
        config: GemmaConfig,
        layer_idx: int
    ):
        super().__init__()

        self.hidden_size = config.hidden_size

        self.self_attn = GemmaAttention(
            config=config,
            layer_idx=layer_idx
        )

        self.mlp = GemmaMLP(config)

        self.input_layernorm = GemmaRMSNorm(
            config.hidden_size,
            eps=config.rms_norm_eps
        )

        self.post_attention_layernorm = GemmaRMSNorm(
            config.hidden_size,
            eps=config.rms_norm_eps
        )

    def forward(
        self,
        hidden_states: torch.Tensor,
        attention_mask: Optional[torch.Tensor] = None,
        position_ids: Optional[torch.LongTensor] = None,
        past_key_value=None,
        use_cache: bool = False,
    ):

        # Save the original input for the residual connection.
        residual = hidden_states

        # Normalize before attention.
        hidden_states = self.input_layernorm(hidden_states)

        # Run attention with the supplied KV cache.
        hidden_states, _, present_key_value = self.self_attn(
            hidden_states=hidden_states,
            attention_mask=attention_mask,
            position_ids=position_ids,
            past_key_value=past_key_value,
            use_cache=use_cache
        )

        hidden_states = residual + hidden_states

        # Feed-forward network.
        residual = hidden_states

        hidden_states = self.post_attention_layernorm(
            hidden_states
        )

        hidden_states = self.mlp(hidden_states)

        hidden_states = residual + hidden_states

        return hidden_states, present_key_value


# ============================================================
# GEMMA MODEL WITH KV CACHING AND PROGRESS
# ============================================================

class GemmaModel(nn.Module):

    def __init__(self, config: GemmaConfig):
        super().__init__()

        self.config = config

        self.padding_idx = config.pad_token_id

        self.vocab_size = config.vocab_size

        self.embed_tokens = nn.Embedding(
            config.vocab_size,
            config.hidden_size,
            self.padding_idx
        )

        self.layers = nn.ModuleList(
            [
                GemmaDecoderLayer(config, layer_idx)
                for layer_idx in range(config.num_hidden_layers)
            ]
        )

        self.norm = GemmaRMSNorm(
            config.hidden_size,
            eps=config.rms_norm_eps
        )

    def get_input_embeddings(self):
        return self.embed_tokens

    def forward(
        self,
        attention_mask: Optional[torch.Tensor] = None,
        position_ids: Optional[torch.LongTensor] = None,
        inputs_embeds: Optional[torch.FloatTensor] = None,
        past_key_values=None,
        use_cache: bool = False,
        progress_callback: Optional[Callable] = None,
    ):

        if inputs_embeds is None:
            raise ValueError(
                "GemmaModel requires inputs_embeds."
            )

        # Enable detailed profiling only when explicitly requested.
        profile_layers = (
            os.environ.get("PALIGEMMA_PROFILE_LAYERS", "0") == "1"
        )

        # Apply Gemma's embedding scaling.
        hidden_states = inputs_embeds * (
            self.config.hidden_size ** 0.5
        )

        # Validate the incoming KV cache.
        if past_key_values is not None:

            if len(past_key_values) != len(self.layers):
                raise ValueError(
                    "KV cache layer count does not match Gemma architecture."
                )

        next_cache = [] if use_cache else None

        total_layers = len(self.layers)

        if profile_layers:
            print(
                "\n========== GEMMA PER-LAYER PROFILING ==========",
                flush=True
            )

        # ----------------------------------------------------
        # PROCESS TRANSFORMER LAYERS
        # ----------------------------------------------------

        for layer_index, decoder_layer in enumerate(self.layers):

            layer_parameter = next(
                decoder_layer.parameters()
            )

            layer_device = layer_parameter.device
            layer_dtype = layer_parameter.dtype

            # Synchronize preceding CUDA work before measuring
            # the current layer independently.
            if profile_layers and torch.cuda.is_available():
                torch.cuda.synchronize()

            layer_start = (
                time.perf_counter()
                if profile_layers
                else None
            )

            # Move hidden states to the current layer.
            hidden_states = hidden_states.to(
                device=layer_device,
                dtype=layer_dtype
            )

            # ----------------------------------------------------
            # MOVE ATTENTION MASK TO THE CURRENT LAYER
            # ----------------------------------------------------

            if attention_mask is None:

                layer_attention_mask = None

            elif attention_mask.dtype == torch.bool:

                # Boolean masks must remain boolean.
                layer_attention_mask = attention_mask.to(
                    device=layer_device
                )

            elif attention_mask.is_floating_point():

                # Additive attention masks must match the query dtype.
                # This is especially important when CPU layers use FP32
                # and CUDA layers use FP16.
                layer_attention_mask = attention_mask.to(
                    device=layer_device,
                    dtype=layer_dtype
                )

            else:

                # Convert integer masks into boolean masks.
                layer_attention_mask = attention_mask.to(
                    device=layer_device
                ).bool()

            # Move positional IDs.
            layer_position_ids = (
                position_ids.to(layer_device)
                if position_ids is not None
                else None
            )

            # Retrieve the layer's previous KV cache.
            past_key_value = (
                past_key_values[layer_index]
                if past_key_values is not None
                else None
            )

            if past_key_value is not None:
                past_key_value = tuple(
                    cache_tensor.to(
                        device=layer_device,
                        dtype=layer_dtype
                    )
                    for cache_tensor in past_key_value
                )

            # Execute the transformer layer.
            hidden_states, present_key_value = decoder_layer(
                hidden_states=hidden_states,
                attention_mask=layer_attention_mask,
                position_ids=layer_position_ids,
                past_key_value=past_key_value,
                use_cache=use_cache
            )

            # Synchronize CUDA so asynchronous execution is
            # included in the measured duration.
            if profile_layers and layer_device.type == "cuda":
                torch.cuda.synchronize(layer_device)

            # Report actual layer duration.
            if profile_layers:

                elapsed = time.perf_counter() - layer_start

                print(
                    f"[LAYER TIMING] "
                    f"Layer {layer_index + 1:02d}/{total_layers} | "
                    f"{str(layer_device).upper():6s} | "
                    f"{elapsed:.3f}s",
                    flush=True
                )

            if use_cache:
                next_cache.append(present_key_value)

            if progress_callback is not None:
                progress_callback(
                    layer_index + 1,
                    total_layers
                )

        # ----------------------------------------------------
        # FINAL NORMALIZATION
        # ----------------------------------------------------

        norm_parameter = next(
            self.norm.parameters()
        )

        hidden_states = hidden_states.to(
            device=norm_parameter.device,
            dtype=norm_parameter.dtype
        )

        hidden_states = self.norm(hidden_states)

        return (
            hidden_states,
            tuple(next_cache) if use_cache else None
        )

# ============================================================
# GEMMA CAUSAL LANGUAGE MODEL
# ============================================================

class GemmaForCausalLM(nn.Module):

    def __init__(self, config):
        super().__init__()

        self.config = config

        self.model = GemmaModel(config)

        self.vocab_size = config.vocab_size

        self.lm_head = nn.Linear(
            config.hidden_size,
            config.vocab_size,
            bias=False
        )

    def get_input_embeddings(self):

        return self.model.embed_tokens

    def tie_weights(self):

        # Share the input embedding matrix and output projection.
        self.lm_head.weight = self.model.embed_tokens.weight

    def forward(
        self,
        attention_mask: Optional[torch.Tensor] = None,
        position_ids: Optional[torch.LongTensor] = None,
        inputs_embeds: Optional[torch.FloatTensor] = None,
        past_key_values=None,
        use_cache: bool = False,
        progress_callback: Optional[Callable] = None,
    ):

        hidden_states, present_key_values = self.model(
            attention_mask=attention_mask,
            position_ids=position_ids,
            inputs_embeds=inputs_embeds,
            past_key_values=past_key_values,
            use_cache=use_cache,
            progress_callback=progress_callback
        )

        # Generation needs logits only for the final sequence position.
        # Generation needs logits only for the final sequence position.
        hidden_states = hidden_states[:, -1:, :]

        # The final normalization and output projection may reside
        # on different devices during hybrid CPU/GPU execution.
        lm_head_weight = self.lm_head.weight

        hidden_states = hidden_states.to(
            device=lm_head_weight.device,
            dtype=lm_head_weight.dtype
        )

        logits = self.lm_head(hidden_states)

        # FP32 logits improve numerical stability during token selection.
        logits = logits.float()

        return {
            "logits": logits,
            "past_key_values": present_key_values
        }


# ============================================================
# PALIGEMMA MULTIMODAL PROJECTOR
# ============================================================

class PaliGemmaMultiModalProjector(nn.Module):

    def __init__(self, config: PaliGemmaConfig):
        super().__init__()

        self.linear = nn.Linear(
            config.vision_config.hidden_size,
            config.vision_config.projection_dim,
            bias=True
        )

    def forward(self, image_features):

        return self.linear(image_features)


# ============================================================
# PALIGEMMA CONDITIONAL GENERATION MODEL
# ============================================================

class PaliGemmaForConditionalGeneration(nn.Module):

    def __init__(self, config: PaliGemmaConfig):
        super().__init__()

        self.config = config

        # SigLIP vision encoder.
        self.vision_tower = SiglipVisionModel(
            config.vision_config
        )

        # Multimodal projection layer.
        self.multi_modal_projector = (
            PaliGemmaMultiModalProjector(config)
        )

        self.vocab_size = config.vocab_size

        # Gemma language model.
        self.language_model = GemmaForCausalLM(
            config.text_config
        )

        self.pad_token_id = (
            self.config.pad_token_id
            if self.config.pad_token_id is not None
            else -1
        )

    def tie_weights(self):

        return self.language_model.tie_weights()

    # --------------------------------------------------------
    # IMAGE ENCODING AND CACHING
    # --------------------------------------------------------

    def encode_image(
        self,
        pixel_values: torch.Tensor,
        progress_callback: Optional[Callable] = None
    ) -> torch.Tensor:

        """
        Encode an image using the configured vision device.

        The vision tower can execute on CUDA while the
        multimodal projector remains on CPU.

        Returned image features are placed on the projector's
        device so that multimodal embedding fusion works
        without additional device changes.
        """

        # ----------------------------------------------------
        # 1. DETERMINE VISION DEVICE
        # ----------------------------------------------------

        vision_parameter = next(
            self.vision_tower.parameters()
        )

        vision_device = vision_parameter.device
        vision_dtype = vision_parameter.dtype

        # Transfer image input to the vision encoder.
        pixel_values = pixel_values.to(
            device=vision_device,
            dtype=vision_dtype
        )

        # ----------------------------------------------------
        # 2. RUN SIGLIP VISION ENCODER
        # ----------------------------------------------------

        selected_image_feature = self.vision_tower(
            pixel_values,
            progress_callback=progress_callback
        )

        # ----------------------------------------------------
        # 3. MOVE FEATURES TO PROJECTOR DEVICE
        # ----------------------------------------------------

        projector_parameter = next(
            self.multi_modal_projector.parameters()
        )

        selected_image_feature = selected_image_feature.to(
            device=projector_parameter.device,
            dtype=projector_parameter.dtype
        )

        # ----------------------------------------------------
        # 4. PROJECT IMAGE FEATURES
        # ----------------------------------------------------

        image_features = self.multi_modal_projector(
            selected_image_feature
        )

        return image_features

    # --------------------------------------------------------
    # IMAGE AND TEXT EMBEDDING FUSION
    # --------------------------------------------------------

    def _merge_input_ids_with_image_features(
        self,
        image_features: torch.Tensor,
        inputs_embeds: torch.Tensor,
        input_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        prefix_length: Optional[int] = None
    ):

        batch_size, sequence_length = input_ids.shape

        _, image_token_count, embed_dim = image_features.shape

        dtype = inputs_embeds.dtype
        device = inputs_embeds.device

        # Scale image features before inserting them into the
        # language-model embedding sequence.
        scaled_image_features = (
            image_features / (self.config.hidden_size ** 0.5)
        )

        # Identify image, text and padding positions.
        text_mask = (
            (input_ids != self.config.image_token_index)
            & (input_ids != self.pad_token_id)
        )

        image_mask = (
            input_ids == self.config.image_token_index
        )

        pad_mask = (
            input_ids == self.pad_token_id
        )

        # Verify that image placeholders match the image features.
        image_counts = image_mask.sum(dim=1)

        if not torch.all(image_counts == image_token_count):

            raise ValueError(
                "Number of image placeholders does not match "
                "the number of encoded image tokens."
            )

        # Create the complete multimodal embedding sequence.
        final_embedding = torch.zeros(
            batch_size,
            sequence_length,
            embed_dim,
            dtype=dtype,
            device=device
        )

        text_mask_expanded = text_mask.unsqueeze(-1).expand(
            -1, -1, embed_dim
        )

        pad_mask_expanded = pad_mask.unsqueeze(-1).expand(
            -1, -1, embed_dim
        )

        image_mask_expanded = image_mask.unsqueeze(-1).expand(
            -1, -1, embed_dim
        )

        # Insert the regular text embeddings.
        final_embedding = torch.where(
            text_mask_expanded,
            inputs_embeds,
            final_embedding
        )

        # Insert the projected image embeddings.
        final_embedding = final_embedding.masked_scatter(
            image_mask_expanded,
            scaled_image_features
        )

        # Ensure padding positions remain zero.
        final_embedding = torch.where(
            pad_mask_expanded,
            torch.zeros_like(final_embedding),
            final_embedding
        )

        # ----------------------------------------------------
        # PREFIX-LM ATTENTION MASK
        # ----------------------------------------------------

        query_length = sequence_length

        # By default, the whole initial multimodal input is
        # treated as the bidirectional prefix.
        if prefix_length is None:

            prefix_length = query_length

        if not 0 <= prefix_length <= query_length:

            raise ValueError(
                f"Invalid prefix length {prefix_length} "
                f"for sequence length {query_length}."
            )

        positions = torch.arange(
            query_length,
            device=device
        )

        query_positions = positions[:, None]

        key_positions = positions[None, :]

        # Prefix queries can attend to every prefix key.
        prefix_queries = (
            query_positions < prefix_length
        )

        prefix_keys = (
            key_positions < prefix_length
        )

        prefix_block = (
            prefix_queries & prefix_keys
        )

        # Generated suffix queries can attend to:
        # the whole prefix and all previous suffix tokens.
        suffix_causal = (
            (query_positions >= prefix_length)
            & (key_positions <= query_positions)
        )

        allowed_attention = (
            prefix_block | suffix_causal
        )

        # Allowed attention positions receive zero.
        # Future positions receive negative infinity.
        causal_mask = torch.zeros(
            query_length,
            query_length,
            dtype=dtype,
            device=device
        )

        causal_mask = causal_mask.masked_fill(
            ~allowed_attention,
            float("-inf")
        )

        # Expected shape:
        # [Batch, 1, Query_Length, Key_Length].
        causal_mask = (
            causal_mask.unsqueeze(0)
            .unsqueeze(0)
            .expand(batch_size, 1, -1, -1)
        )

        # Generate zero-based position IDs.
        position_ids = (
            attention_mask.cumsum(-1) - 1
        )

        position_ids = position_ids.masked_fill(
            attention_mask == 0,
            0
        )

        return (
            final_embedding,
            causal_mask,
            position_ids.to(device)
        )

    # --------------------------------------------------------
    # COMPLETE FORWARD PASS WITH KV CACHING
    # --------------------------------------------------------

    def forward(
        self,
        input_ids: torch.LongTensor = None,
        pixel_values: Optional[torch.FloatTensor] = None,
        attention_mask: Optional[torch.Tensor] = None,
        prefix_length: Optional[int] = None,
        image_features: Optional[torch.Tensor] = None,
        past_key_values=None,
        use_cache: bool = False,
        progress_callback: Optional[Callable] = None,
    ):

        if input_ids is None:

            raise ValueError(
                "input_ids must be provided."
            )

        if attention_mask is None:

            raise ValueError(
                "attention_mask must be provided."
            )

        # ----------------------------------------------------
        # ALIGN INPUTS WITH THE TOKEN EMBEDDING DEVICE
        # ----------------------------------------------------

        # The embedding layer may reside on CPU or CUDA.
        # Token IDs must always be on the same device.
        embedding_layer = (
            self.language_model.get_input_embeddings()
        )

        embedding_device = embedding_layer.weight.device

        input_ids = input_ids.to(
            device=embedding_device
        )

        attention_mask = attention_mask.to(
            device=embedding_device
        )




        # ----------------------------------------------------
        # INITIAL PREFILL
        # ----------------------------------------------------

        if past_key_values is None:

            # Encode the image if visual features were not supplied.
            if image_features is None:

                if pixel_values is None:

                    raise ValueError(
                        "Initial prefill requires pixel_values "
                        "or precomputed image_features."
                    )

                image_features = self.encode_image(
                    pixel_values,
                    progress_callback=progress_callback
                )

            # Convert text token IDs into embeddings.
            inputs_embeds = (
                self.language_model
                .get_input_embeddings()(input_ids)
            )

            # Match visual features to the language-model dtype.
            image_features = image_features.to(
                device=inputs_embeds.device,
                dtype=inputs_embeds.dtype
            )

            # Combine image and text embeddings.
            (
                inputs_embeds,
                causal_mask,
                position_ids
            ) = self._merge_input_ids_with_image_features(
                image_features,
                inputs_embeds,
                input_ids,
                attention_mask,
                prefix_length=prefix_length
            )

            attention_mask = causal_mask

        # ----------------------------------------------------
        # INCREMENTAL DECODING
        # ----------------------------------------------------

        else:

            # Only one new token should be supplied per cached pass.
            if input_ids.shape[1] != 1:

                raise ValueError(
                    "Cached generation must receive exactly one new token."
                )

            inputs_embeds = (
                self.language_model
                .get_input_embeddings()(input_ids)
            )

            # Determine how many tokens are already cached.
            cached_length = (
                past_key_values[0][0].shape[2]
            )

            expected_length = cached_length + 1

            if attention_mask.shape[1] != expected_length:

                raise ValueError(
                    f"Attention mask length {attention_mask.shape[1]} "
                    f"does not match expected cache length {expected_length}."
                )

            # Calculate the new token's position.
            position_ids = (
                attention_mask.long().cumsum(-1) - 1
            )[:, -1:]

            position_ids = position_ids.to(
                input_ids.device
            )

            # Every key in the cache is from the past or current
            # position, so all available keys are allowed.
            causal_mask = torch.zeros(
                (
                    input_ids.shape[0],
                    1,
                    1,
                    expected_length
                ),
                dtype=inputs_embeds.dtype,
                device=inputs_embeds.device
            )

            attention_mask = causal_mask

        # ----------------------------------------------------
        # RUN GEMMA
        # ----------------------------------------------------

        outputs = self.language_model(
            attention_mask=attention_mask,
            position_ids=position_ids,
            inputs_embeds=inputs_embeds,
            past_key_values=past_key_values,
            use_cache=use_cache,
            progress_callback=progress_callback
        )

        return outputs