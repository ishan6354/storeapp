from torch import nn
from torch.nn import functional as F
from attention import SelfAttention

class VAE_AttentionBlock(nn.Module):
    """
    Self-attention block used inside the VAE bottleneck.
    - Accepts a 4D tensor (B, C, H, W).
    - Applies GroupNorm, reshapes to a sequence (B, S, C) where S = H*W,
      runs self-attention across spatial positions, then reshapes back.
    - Adds a residual connection so the block learns a correction rather than replacing features.
    """
    def __init__(self, channels):
        super().__init__()
        # GroupNorm normalizes channels in groups; stable for small batch sizes.
        self.groupnorm = nn.GroupNorm(32, channels)
        # SelfAttention expects input shaped (B, SequenceLength, Features).
        # Here we pass 1 as the number of heads or a config value expected by your SelfAttention.
        self.attention = SelfAttention(1, channels)
    
    def forward(self, x):
        # x: (Batch_Size, Channels, Height, Width)
        residue = x  # keep original input for the residual connection

        # Normalize channels per group; helps training stability.
        # Output shape remains (B, C, H, W).
        x = self.groupnorm(x)

        # Save shape values for reshaping back later.
        n, c, h, w = x.shape

        # Flatten spatial dimensions so each spatial location becomes a sequence element.
        # New shape: (B, C, H*W)
        x = x.view((n, c, h * w))

        # Transpose to (B, H*W, C) because attention operates on sequences:
        # sequence length = number of spatial positions, features = channels.
        x = x.transpose(-1, -2)

        # Self-attention across spatial positions (no mask).
        # Input: (B, S, C) -> Output: (B, S, C)
        x = self.attention(x)

        # Transpose back to (B, C, H*W)
        x = x.transpose(-1, -2)

        # Restore 4D shape (B, C, H, W)
        x = x.view((n, c, h, w))

        # Residual connection: add the original input to the attention output.
        # This helps gradients flow and lets the block learn a residual correction.
        x += residue

        return x


class VAE_ResidualBlock(nn.Module):
    """
    A standard residual block used throughout encoder and decoder.
    - If in_channels != out_channels, a 1x1 conv projects the input to match output channels.
    - Uses GroupNorm + SiLU activation between convolutions.
    - Convolutions use padding=1 with kernel_size=3 to preserve spatial size.
    """
    def __init__(self, in_channels, out_channels):
        super().__init__()
        # First normalization and conv
        self.groupnorm_1 = nn.GroupNorm(32, in_channels)
        self.conv_1 = nn.Conv2d(in_channels, out_channels, kernel_size=3, padding=1)

        # Second normalization and conv
        self.groupnorm_2 = nn.GroupNorm(32, out_channels)
        self.conv_2 = nn.Conv2d(out_channels, out_channels, kernel_size=3, padding=1)

        # If channel counts differ, use a 1x1 conv to match them for the residual add.
        if in_channels == out_channels:
            self.residual_layer = nn.Identity()
        else:
            self.residual_layer = nn.Conv2d(in_channels, out_channels, kernel_size=1, padding=0)
    
    def forward(self, x):
        # x: (Batch_Size, In_Channels, Height, Width)
        residue = x  # keep original input for the skip connection

        # Normalize and activate before the first conv (pre-activation residual design).
        x = self.groupnorm_1(x)
        x = F.silu(x)  # SiLU (a.k.a. swish) activation

        # First convolution: may change channel count but keeps spatial dims.
        x = self.conv_1(x)

        # Normalize and activate again before the second conv.
        x = self.groupnorm_2(x)
        x = F.silu(x)

        # Second convolution: keeps channel count equal to out_channels.
        x = self.conv_2(x)

        # Add the (possibly projected) residual to the block output.
        # If channels differed, residue was projected by a 1x1 conv to match out_channels.
        return x + self.residual_layer(residue)


class VAE_Decoder(nn.Sequential):
    """
    Decoder that mirrors the encoder structure in reverse:
    - Input: (B, 4, H/8, W/8) latent tensor
    - Output: (B, 3, H, W) reconstructed RGB image
    - Uses upsampling (nearest by default) followed by convs and residual blocks.
    """
    def __init__(self):
        super().__init__(
            # Small 1x1 conv to allow mixing of the 4 latent channels if needed.
            nn.Conv2d(4, 4, kernel_size=1, padding=0),

            # Project latent channels up to 512 feature maps for decoding.
            nn.Conv2d(4, 512, kernel_size=3, padding=1),
            
            # Bottleneck residual and attention blocks (same as encoder but in decoder)
            VAE_ResidualBlock(512, 512), 
            # Attention in the decoder lets the model re‑inject global context while reconstructing details.
            # → Example: when drawing a face, the decoder needs to keep the eyes aligned with the nose and mouth, not just generate them independently.
            VAE_AttentionBlock(512), 
            VAE_ResidualBlock(512, 512), 
            VAE_ResidualBlock(512, 512), 
            VAE_ResidualBlock(512, 512), 
            VAE_ResidualBlock(512, 512), 
            
            # Upsample spatial resolution by 2 (H/8 -> H/4). Upsample repeats values (nearest).
            nn.Upsample(scale_factor=2),
            
            # Convolution to refine features after upsampling.
            nn.Conv2d(512, 512, kernel_size=3, padding=1), 
            VAE_ResidualBlock(512, 512), 
            VAE_ResidualBlock(512, 512), 
            VAE_ResidualBlock(512, 512), 
            
            # Second upsample (H/4 -> H/2)
            nn.Upsample(scale_factor=2), 
            nn.Conv2d(512, 512, kernel_size=3, padding=1), 
            
            # Reduce channels from 512 -> 256 to gradually approach image channels.
            VAE_ResidualBlock(512, 256), 
            VAE_ResidualBlock(256, 256), 
            VAE_ResidualBlock(256, 256), 
            
            # Final upsample to original image resolution (H/2 -> H)
            nn.Upsample(scale_factor=2), 
            nn.Conv2d(256, 256, kernel_size=3, padding=1), 
            
            # Reduce channels further to 128 and refine
            VAE_ResidualBlock(256, 128), 
            VAE_ResidualBlock(128, 128), 
            VAE_ResidualBlock(128, 128), 
            
            # Final normalization and activation before projecting to RGB
            nn.GroupNorm(32, 128), 
            nn.SiLU(), 
            
            # Project to 3 channels (RGB) with kernel_size=3 padding=1 to preserve spatial dims.
            nn.Conv2d(128, 3, kernel_size=3, padding=1), 
        )

    def forward(self, x):
        # x: (Batch_Size, 4, Height / 8, Width / 8)
        # The encoder multiplied the latent by 0.18215 before returning it.
        # We undo that scaling here so the decoder receives the original magnitude.
        x /= 0.18215

        # Run through the sequential decoder modules.
        for module in self:
            x = module(x)

        # Output: (Batch_Size, 3, Height, Width)
        return x
