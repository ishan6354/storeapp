import torch
from torch import nn
from torch.nn import functional as F
from attention import SelfAttention, CrossAttention

# TimeEmbedding: expands a small time embedding into a larger vector used by residual blocks.
# Input: (1, 320)  -> Output: (1, 1280)
class TimeEmbedding(nn.Module):
    def __init__(self, n_embd):
        super().__init__()
        # linear_1: projects from n_embd -> 4 * n_embd (320 -> 1280)
        self.linear_1 = nn.Linear(n_embd, 4 * n_embd)
        # linear_2: mixes the 1280 features (keeps same dim)
        self.linear_2 = nn.Linear(4 * n_embd, 4 * n_embd)

    def forward(self, x):
        # x: (1, 320)
        # after linear_1: (1, 1280)
        x = self.linear_1(x)

        # activation keeps shape: (1, 1280)
        x = F.silu(x)

        # linear_2 keeps shape: (1, 1280)
        x = self.linear_2(x)

        # return: (1, 1280)
        return x


# UNET_ResidualBlock: standard conv residual block that conditions on time embedding.
# feature: (B, C_in, H, W)
# time: (1, 1280)  -> projected to (1, C_out) then broadcast to (B, C_out, H, W)
class UNET_ResidualBlock(nn.Module):
    def __init__(self, in_channels, out_channels, n_time=1280):
        super().__init__()
        # GroupNorm operates per-channel; keep num_groups=32 as in original.
        self.groupnorm_feature = nn.GroupNorm(32, in_channels)
        # conv_feature: 3x3 conv that maps in_channels -> out_channels
        self.conv_feature = nn.Conv2d(in_channels, out_channels, kernel_size=3, padding=1)
        # linear_time: projects time embedding (1280) -> out_channels
        self.linear_time = nn.Linear(n_time, out_channels)

        # After adding time, we apply another GN + conv
        self.groupnorm_merged = nn.GroupNorm(32, out_channels)
        self.conv_merged = nn.Conv2d(out_channels, out_channels, kernel_size=3, padding=1)

        # If channel dims differ, use 1x1 conv to match for residual addition
        if in_channels == out_channels:
            self.residual_layer = nn.Identity()
        else:
            self.residual_layer = nn.Conv2d(in_channels, out_channels, kernel_size=1, padding=0)

    def forward(self, feature, time):
        # feature: (B, C_in, H, W)
        # time: (1, 1280)
        residue = feature  # keep original for final residual

        # Normalize feature: (B, C_in, H, W) -> (B, C_in, H, W)
        feature = self.groupnorm_feature(feature)

        # Non-linearity: (B, C_in, H, W) -> (B, C_in, H, W)
        feature = F.silu(feature)

        # Spatial conv: (B, C_in, H, W) -> (B, C_out, H, W)
        feature = self.conv_feature(feature)

        # Time path: apply activation then linear projection
        # time: (1, 1280) -> F.silu -> (1, 1280)
        time = F.silu(time)

        # time linear: (1, 1280) -> (1, C_out)
        time = self.linear_time(time)

        # Broadcast time to spatial dims and add to conv output:
        # time.unsqueeze -> (1, C_out, 1, 1)
        # broadcast add -> (B, C_out, H, W)
        merged = feature + time.unsqueeze(-1).unsqueeze(-1)

        # Normalize merged features: (B, C_out, H, W) -> (B, C_out, H, W)
        merged = self.groupnorm_merged(merged)

        # Activation: (B, C_out, H, W) -> (B, C_out, H, W)
        merged = F.silu(merged)

        # Final conv: (B, C_out, H, W) -> (B, C_out, H, W)
        merged = self.conv_merged(merged)

        # Residual path: if channels differ, residual_layer maps (B, C_in, H, W) -> (B, C_out, H, W)
        # Final output: (B, C_out, H, W)
        return merged + self.residual_layer(residue)


# UNET_AttentionBlock: converts spatial features to sequence, applies self-attn, cross-attn (conditioning), and a GeGLU FFN.
# Input x: (B, C, H, W) where C = n_head * n_embd
# context: (B, S, D)  (e.g., text embeddings)
class UNET_AttentionBlock(nn.Module):
    def __init__(self, n_head: int, n_embd: int, d_context=768):
        super().__init__()
        channels = n_head * n_embd  # total channels

        # GroupNorm on channels (keeps shape)
        self.groupnorm = nn.GroupNorm(32, channels, eps=1e-6)
        # 1x1 conv to mix channels without changing spatial dims
        self.conv_input = nn.Conv2d(channels, channels, kernel_size=1, padding=0)

        # LayerNorm and attention modules operate on sequence dimension (seq_len, features)
        self.layernorm_1 = nn.LayerNorm(channels)
        self.attention_1 = SelfAttention(n_head, channels, in_proj_bias=False)
        self.layernorm_2 = nn.LayerNorm(channels)
        self.attention_2 = CrossAttention(n_head, channels, d_context, in_proj_bias=False)
        self.layernorm_3 = nn.LayerNorm(channels)

        # GeGLU: expand features by 4x then reduce back
        # linear_geglu_1 outputs 2 * (4 * channels) so we can chunk into x and gate
        self.linear_geglu_1  = nn.Linear(channels, 4 * channels * 2)
        self.linear_geglu_2 = nn.Linear(4 * channels, channels)

        # 1x1 conv to project back to conv space
        self.conv_output = nn.Conv2d(channels, channels, kernel_size=1, padding=0)

    def forward(self, x, context):
        # x: (B, C, H, W)
        # context: (B, S, D)
        residue_long = x  # for final skip connection

        # GroupNorm + 1x1 conv keep spatial dims: (B, C, H, W)
        x = self.groupnorm(x)
        x = self.conv_input(x)

        # Save shape
        n, c, h, w = x.shape  # n=B, c=C, h=H, w=W

        # Flatten spatial dims to sequence:
        # x.view -> (B, C, H*W)
        x = x.view((n, c, h * w))

        # transpose to (B, H*W, C) for attention modules
        x = x.transpose(-1, -2)  # (B, seq_len, features) where seq_len = H*W, features = C

        # --- Self-Attention block with residual ---
        residue_short = x  # (B, seq_len, C)
        x = self.layernorm_1(x)  # (B, seq_len, C)
        x = self.attention_1(x)  # (B, seq_len, C)
        x = x + residue_short    # residual add -> (B, seq_len, C)

        # --- Cross-Attention block with residual (conditioning on context) ---
        residue_short = x
        x = self.layernorm_2(x)          # (B, seq_len, C)
        x = self.attention_2(x, context) # (B, seq_len, C)
        x = x + residue_short            # residual add -> (B, seq_len, C)

        # --- Feed-forward with GeGLU and residual ---
        residue_short = x
        x = self.layernorm_3(x)  # (B, seq_len, C)

        # linear_geglu_1: (B, seq_len, C) -> (B, seq_len, 8 * C)
        # chunk into two tensors along last dim -> each (B, seq_len, 4 * C)
        x, gate = self.linear_geglu_1(x).chunk(2, dim=-1)

        # GeGLU gating: x * GELU(gate) -> (B, seq_len, 4 * C)
        x = x * F.gelu(gate)

        # project back: (B, seq_len, 4 * C) -> (B, seq_len, C)
        x = self.linear_geglu_2(x)

        # residual add -> (B, seq_len, C)
        x = x + residue_short

        # restore to conv shape:
        # transpose back: (B, C, H*W)
        x = x.transpose(-1, -2)

        # view to (B, C, H, W)
        x = x.view((n, c, h, w))

        # final 1x1 conv and long residual add:
        # conv_output(x): (B, C, H, W)
        return self.conv_output(x) + residue_long


# Upsample: nearest neighbor upsampling followed by a conv to reduce checkerboard artifacts.
# Input: (B, C, H, W) -> after interpolate: (B, C, 2H, 2W) -> conv keeps (B, C, 2H, 2W)
class Upsample(nn.Module):
    def __init__(self, channels):
        super().__init__()
        self.conv = nn.Conv2d(channels, channels, kernel_size=3, padding=1)

    def forward(self, x):
        # x: (B, C, H, W)
        x = F.interpolate(x, scale_factor=2, mode='nearest')  # -> (B, C, 2H, 2W)
        return self.conv(x)  # -> (B, C, 2H, 2W)


# SwitchSequential: helper that routes inputs to attention or residual blocks with the right args.
class SwitchSequential(nn.Sequential):
    def forward(self, x, context, time):
        # x: (B, C, H, W)
        for layer in self:
            if isinstance(layer, UNET_AttentionBlock):
                # attention blocks expect (x, context)
                x = layer(x, context)
            elif isinstance(layer, UNET_ResidualBlock):
                # residual blocks expect (feature, time)
                x = layer(x, time)
            else:
                # convs, upsample, etc. expect only x
                x = layer(x)
        return x


# UNET: encoder-bottleneck-decoder architecture with skip connections.
class UNET(nn.Module):
    def __init__(self):
        super().__init__()
        # Encoder stack: list of processing stages from input latent to bottleneck.
        # Each element is a SwitchSequential that may contain:
        #  - plain conv layers (operate on x only)           -> Plain layer branch
        #  - UNET_ResidualBlock (operate on x and time)     -> Residual branch
        #  - UNET_AttentionBlock (operate on x and context) -> Attention branch
        # Comments show tensor shape as (B, C, H_scale, W_scale) where H_scale/W_scale
        # are relative to the original input image (e.g., H/8).
        self.encoders = nn.ModuleList([
            # Stage 0: Input projection
            # Layers: nn.Conv2d(4, 320)
            # Shape: (B, 4, H/8, W/8) -> (B, 320, H/8, W/8)
            # Branches called: Plain layer branch
            SwitchSequential(nn.Conv2d(4, 320, kernel_size=3, padding=1)),

            # Stage 1: Residual + Attention
            # Layers: UNET_ResidualBlock(320, 320); UNET_AttentionBlock(8, 40)
            # Shape: (B, 320, H/8, W/8) -> (B, 320, H/8, W/8)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(320, 320), UNET_AttentionBlock(8, 40)),

            # Stage 2: Residual + Attention
            # Layers: UNET_ResidualBlock(320, 320); UNET_AttentionBlock(8, 40)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(320, 320), UNET_AttentionBlock(8, 40)),

            # Stage 3: Downsample conv
            # Layers: nn.Conv2d(320, 320, stride=2)
            # Shape: (B, 320, H/8, W/8) -> (B, 320, H/16, W/16)
            # Branches called: Plain layer branch
            SwitchSequential(nn.Conv2d(320, 320, kernel_size=3, stride=2, padding=1)),

            # Stage 4: Residual (channel expand) + Attention
            # Layers: UNET_ResidualBlock(320, 640); UNET_AttentionBlock(8, 80)
            # Shape: (B, 320, H/16, W/16) -> (B, 640, H/16, W/16)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(320, 640), UNET_AttentionBlock(8, 80)),

            # Stage 5: Residual + Attention
            # Layers: UNET_ResidualBlock(640, 640); UNET_AttentionBlock(8, 80)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(640, 640), UNET_AttentionBlock(8, 80)),

            # Stage 6: Downsample conv
            # Layers: nn.Conv2d(640, 640, stride=2)
            # Shape: (B, 640, H/16, W/16) -> (B, 640, H/32, W/32)
            # Branches called: Plain layer branch
            SwitchSequential(nn.Conv2d(640, 640, kernel_size=3, stride=2, padding=1)),

            # Stage 7: Residual (channel expand) + Attention
            # Layers: UNET_ResidualBlock(640, 1280); UNET_AttentionBlock(8, 160)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(640, 1280), UNET_AttentionBlock(8, 160)),

            # Stage 8: Residual + Attention
            # Layers: UNET_ResidualBlock(1280, 1280); UNET_AttentionBlock(8, 160)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(1280, 1280), UNET_AttentionBlock(8, 160)),

            # Stage 9: Downsample to bottleneck scale
            # Layers: nn.Conv2d(1280, 1280, stride=2)
            # Shape: (B, 1280, H/32, W/32) -> (B, 1280, H/64, W/64)
            # Branches called: Plain layer branch
            SwitchSequential(nn.Conv2d(1280, 1280, kernel_size=3, stride=2, padding=1)),

            # Stage 10: Bottleneck residual 1
            # Layers: UNET_ResidualBlock(1280, 1280)
            # Branches called: Residual branch
            SwitchSequential(UNET_ResidualBlock(1280, 1280)),

            # Stage 11: Bottleneck residual 2
            # Layers: UNET_ResidualBlock(1280, 1280)
            # Branches called: Residual branch
            SwitchSequential(UNET_ResidualBlock(1280, 1280)),
        ])

        # Bottleneck: deeper processing at smallest spatial scale
        # Sequence: residual -> attention -> residual
        # Input/Output: (B, 1280, H/64, W/64)
        # Branches called: Residual branch, Attention branch, Residual branch
        self.bottleneck = SwitchSequential(
            UNET_ResidualBlock(1280, 1280),
            UNET_AttentionBlock(8, 160),
            UNET_ResidualBlock(1280, 1280),
        )

        # Decoder: each stage receives a concatenation of the decoder feature and
        # the corresponding encoder skip connection. Comments show the expected
        # concatenated channel count and the block's output channels.
        self.decoders = nn.ModuleList([
            # Decoder stage 0
            # Layers: UNET_ResidualBlock(2560, 1280)
            # Input after concat: (B, 2560, H/64, W/64) -> Output: (B, 1280, H/64, W/64)
            # Branches called: Residual branch
            SwitchSequential(UNET_ResidualBlock(2560, 1280)),

            # Decoder stage 1
            # Layers: UNET_ResidualBlock(2560, 1280)
            # Branches called: Residual branch
            SwitchSequential(UNET_ResidualBlock(2560, 1280)),

            # Decoder stage 2: residual then upsample
            # Layers: UNET_ResidualBlock(2560, 1280); Upsample(1280)
            # Branches called: Residual branch then Plain layer branch (Upsample)
            SwitchSequential(UNET_ResidualBlock(2560, 1280), Upsample(1280)),

            # Decoder stage 3: residual + attention at H/32
            # Layers: UNET_ResidualBlock(2560, 1280); UNET_AttentionBlock(8, 160)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(2560, 1280), UNET_AttentionBlock(8, 160)),

            # Decoder stage 4: residual + attention at H/32
            # Layers: UNET_ResidualBlock(2560, 1280); UNET_AttentionBlock(8, 160)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(2560, 1280), UNET_AttentionBlock(8, 160)),

            # Decoder stage 5: residual + attention then upsample to H/16
            # Layers: UNET_ResidualBlock(1920, 1280); UNET_AttentionBlock(8, 160); Upsample(1280)
            # Branches called: Residual branch, Attention branch, Plain layer branch (Upsample)
            SwitchSequential(UNET_ResidualBlock(1920, 1280), UNET_AttentionBlock(8, 160), Upsample(1280)),

            # Decoder stage 6: reduce to 640 + attention
            # Layers: UNET_ResidualBlock(1920, 640); UNET_AttentionBlock(8, 80)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(1920, 640), UNET_AttentionBlock(8, 80)),

            # Decoder stage 7: refine at H/16
            # Layers: UNET_ResidualBlock(1280, 640); UNET_AttentionBlock(8, 80)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(1280, 640), UNET_AttentionBlock(8, 80)),

            # Decoder stage 8: residual + attention then upsample to H/8
            # Layers: UNET_ResidualBlock(960, 640); UNET_AttentionBlock(8, 80); Upsample(640)
            # Branches called: Residual branch, Attention branch, Plain layer branch (Upsample)
            SwitchSequential(UNET_ResidualBlock(960, 640), UNET_AttentionBlock(8, 80), Upsample(640)),

            # Decoder stage 9: reduce to 320
            # Layers: UNET_ResidualBlock(960, 320); UNET_AttentionBlock(8, 40)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(960, 320), UNET_AttentionBlock(8, 40)),

            # Decoder stage 10: refine at H/8
            # Layers: UNET_ResidualBlock(640, 320); UNET_AttentionBlock(8, 40)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(640, 320), UNET_AttentionBlock(8, 40)),

            # Decoder stage 11: final refinement at H/8
            # Layers: UNET_ResidualBlock(640, 320); UNET_AttentionBlock(8, 40)
            # Branches called: Residual branch then Attention branch
            SwitchSequential(UNET_ResidualBlock(640, 320), UNET_AttentionBlock(8, 40)),
        ])

    def forward(self, x, context, time):
        # x: (B, 4, H/8, W/8)  -- latent input at a downsampled spatial scale
        # context: (B, S, D)   -- conditioning embeddings (e.g., text)
        # time: (1, 1280)      -- time embedding after TimeEmbedding

        skip_connections = []
        # Encoder pass: store outputs for skip connections
        for layers in self.encoders:
            # Each layers(...) returns a tensor of shape described in the encoder list comments
            x = layers(x, context, time)
            skip_connections.append(x)

        # Bottleneck processing at smallest spatial scale: (B, 1280, H/64, W/64)
        x = self.bottleneck(x, context, time)

        # Decoder pass: pop skip connections and concat along channel dim before each decoder block
        for layers in self.decoders:
            # concat: x (current) and skip (from encoder)
            # shapes must match spatially; channel dims add: (B, Cx + Cskip, H, W)
            x = torch.cat((x, skip_connections.pop()), dim=1)
            x = layers(x, context, time)

        # final decoder output shape depends on last decoder: expected (B, 320, H/8, W/8)
        return x


# Output layer: normalize, activation, and conv to map back to 4-channel latent space.
class UNET_OutputLayer(nn.Module):
    def __init__(self, in_channels, out_channels):
        super().__init__()
        # in_channels expected 320, out_channels 4
        self.groupnorm = nn.GroupNorm(32, in_channels)
        self.conv = nn.Conv2d(in_channels, out_channels, kernel_size=3, padding=1)

    def forward(self, x):
        # x: (B, 320, H/8, W/8)
        x = self.groupnorm(x)  # -> (B, 320, H/8, W/8)
        x = F.silu(x)          # -> (B, 320, H/8, W/8)
        x = self.conv(x)       # -> (B, 4, H/8, W/8)
        return x               # final output: (B, 4, H/8, W/8)


# Diffusion wrapper: builds time embedding, UNET, and final output conv.
class Diffusion(nn.Module):
    def __init__(self):
        super().__init__()
        # TimeEmbedding expects n_embd=320 (input time token dim) -> outputs 1280
        self.time_embedding = TimeEmbedding(320)
        self.unet = UNET()
        # final maps UNET's 320-channel output back to 4 latent channels
        self.final = UNET_OutputLayer(320, 4)

    def forward(self, latent, context, time):
        # latent: (B, 4, H/8, W/8)
        # context: (B, S, D)
        # time: (1, 320)  -- raw time embedding input

        # Expand time: (1, 320) -> (1, 1280)
        time = self.time_embedding(time)

        # UNET forward: (B, 4, H/8, W/8) -> (B, 320, H/8, W/8)
        output = self.unet(latent, context, time)

        # Final projection: (B, 320, H/8, W/8) -> (B, 4, H/8, W/8)
        output = self.final(output)

        # Return predicted noise / denoised latent: (B, 4, H/8, W/8)
        return output
