import torch
from torch import nn
from torch.nn import functional as F


class SelfAttention(nn.Module):

    def __init__(
        self,
        n_heads,
        d_embed,
        in_proj_bias=True,
        out_proj_bias=True,
    ):
        super().__init__()

        # Keep existing parameter names for checkpoint compatibility.
        self.in_proj = nn.Linear(
            d_embed,
            3 * d_embed,
            bias=in_proj_bias,
        )

        self.out_proj = nn.Linear(
            d_embed,
            d_embed,
            bias=out_proj_bias,
        )

        self.n_heads = n_heads
        self.d_head = d_embed // n_heads

        if d_embed % n_heads != 0:
            raise ValueError("Embedding dimension must be divisible by head count.")

    def forward(self, x, causal_mask=False):

        batch_size, sequence_length, d_embed = x.shape

        # Project input into query, key and value.
        q, k, v = self.in_proj(x).chunk(3, dim=-1)

        # Reshape into attention heads.
        shape = (
            batch_size,
            sequence_length,
            self.n_heads,
            self.d_head,
        )

        q = q.view(shape).transpose(1, 2)
        k = k.view(shape).transpose(1, 2)
        v = v.view(shape).transpose(1, 2)

        # Use PyTorch's optimized attention implementation.
        output = F.scaled_dot_product_attention(
            q,
            k,
            v,
            dropout_p=0.0,
            is_causal=causal_mask,
        )

        # Restore the original tensor shape.
        output = output.transpose(1, 2).contiguous()
        output = output.view(batch_size, sequence_length, d_embed)

        return self.out_proj(output)


class CrossAttention(nn.Module):

    def __init__(
        self,
        n_heads,
        d_embed,
        d_cross,
        in_proj_bias=True,
        out_proj_bias=True,
    ):
        super().__init__()

        # Keep existing parameter names for checkpoint compatibility.
        self.q_proj = nn.Linear(
            d_embed,
            d_embed,
            bias=in_proj_bias,
        )

        self.k_proj = nn.Linear(
            d_cross,
            d_embed,
            bias=in_proj_bias,
        )

        self.v_proj = nn.Linear(
            d_cross,
            d_embed,
            bias=in_proj_bias,
        )

        self.out_proj = nn.Linear(
            d_embed,
            d_embed,
            bias=out_proj_bias,
        )

        self.n_heads = n_heads
        self.d_head = d_embed // n_heads

        if d_embed % n_heads != 0:
            raise ValueError("Embedding dimension must be divisible by head count.")

    def forward(self, x, y):

        batch_size, sequence_length, d_embed = x.shape

        # Project queries from the latent representation.
        q = self.q_proj(x)

        # Project keys and values from the text context.
        k = self.k_proj(y)
        v = self.v_proj(y)

        # Reshape all projections into attention heads.
        q = q.view(
            batch_size,
            sequence_length,
            self.n_heads,
            self.d_head,
        ).transpose(1, 2)

        k = k.view(
            batch_size,
            -1,
            self.n_heads,
            self.d_head,
        ).transpose(1, 2)

        v = v.view(
            batch_size,
            -1,
            self.n_heads,
            self.d_head,
        ).transpose(1, 2)

        # Memory-efficient cross-attention.
        output = F.scaled_dot_product_attention(
            q,
            k,
            v,
            dropout_p=0.0,
            is_causal=False,
        )

        # Restore the original latent sequence shape.
        output = output.transpose(1, 2).contiguous()
        output = output.view(batch_size, sequence_length, d_embed)

        return self.out_proj(output)
