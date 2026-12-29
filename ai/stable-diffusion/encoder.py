import torch
from torch import nn
from torch.nn import functional as F
from decoder import VAE_AttentionBlock, VAE_ResidualBlock

class VAE_Encoder(nn.Sequential):
    """
    Encoder for a VAE-like model.

    Input:
        x: Tensor shaped (B, 3, H, W)  -- RGB images
        noise: Tensor shaped (B, 4, H/8, W/8) -- standard normal noise for reparameterization

    Output:
        Tensor shaped (B, 4, H/8, W/8) -- sampled latent (after scaling)
    """

    def __init__(self):
        # We build the encoder as a Sequential container of layers and blocks.
        # Comments next to each layer describe the expected shape transformation.
        super().__init__(
            # Start: RGB -> 128 feature maps, keep spatial size (padding=1 with kernel_size=3)
            nn.Conv2d(3, 128, kernel_size=3, padding=1),

            # Residual blocks keep the same number of channels and spatial size.
            VAE_ResidualBlock(128, 128),
            VAE_ResidualBlock(128, 128),

            # Downsample: stride=2 reduces H and W roughly by half.
            # Note: padding=0 here, so we handle asymmetric padding in forward to avoid losing pixels.
            nn.Conv2d(128, 128, kernel_size=3, stride=2, padding=0),

            # Increase channels to 256 while keeping spatial size (after downsample).
            VAE_ResidualBlock(128, 256),
            VAE_ResidualBlock(256, 256),

            # Another downsample: spatial size halves again -> H/4, W/4
            nn.Conv2d(256, 256, kernel_size=3, stride=2, padding=0),

            # Increase channels to 512
            VAE_ResidualBlock(256, 512),
            VAE_ResidualBlock(512, 512),

            # Third downsample: spatial size halves -> H/8, W/8
            nn.Conv2d(512, 512, kernel_size=3, stride=2, padding=0),

            # Several residual blocks at the bottleneck (512 channels, H/8 x W/8)
            VAE_ResidualBlock(512, 512),
            VAE_ResidualBlock(512, 512),
            VAE_ResidualBlock(512, 512),

            # Self-attention block to let the model capture long-range dependencies
            VAE_AttentionBlock(512),

            # One more residual block after attention
            VAE_ResidualBlock(512, 512),

            # Normalization and activation before final projection
            nn.GroupNorm(32, 512),
            nn.SiLU(),

            # Final projection to 8 channels. These 8 channels will be split into:
            #   - mean: 4 channels
            #   - log_variance: 4 channels
            # Kernel size 3 with padding=1 preserves spatial size (H/8, W/8).
            nn.Conv2d(512, 8, kernel_size=3, padding=1),

            # A 1x1 conv to mix the 8 channels if needed (keeps same shape).
            nn.Conv2d(8, 8, kernel_size=1, padding=0),
        )

    def forward(self, x, noise):
        """
        Forward pass with careful handling of asymmetric padding for downsampling convs.

        Args:
            x: input images, shape (B, 3, H, W)
            noise: random normal noise, shape (B, 4, H/8, W/8)

        Returns:
            sampled_latent: Tensor (B, 4, H/8, W/8) scaled by 0.18215
        """

        # Iterate through the modules in the Sequential container.
        # We need to detect downsampling convs (stride == (2,2)) and apply asymmetric padding
        # before calling them. This preserves the intended spatial alignment when kernel_size=3
        # and padding=0 is used for the downsample convs.
        for module in self:
            # Some modules (like Conv2d) have a 'stride' attribute; others (ResidualBlock, Attention)
            # do not. getattr returns None if attribute missing.
            if getattr(module, 'stride', None) == (2, 2):
                # When stride=(2,2) and padding=0, the conv would reduce H and W by 2 (kernel-1)
                # in some edge cases. To ensure consistent downsampling and avoid losing the
                # bottom/right pixels, we pad asymmetrically: pad right and bottom by 1.
                # F.pad expects pad as (left, right, top, bottom).
                # We pad (0,1,0,1) which adds one column on the right and one row on the bottom.
                # Example: if H and W are odd, this ensures the conv sees the extra pixel.
                x = F.pad(x, (0, 1, 0, 1))

            # Apply the module to x. For Residual/Attention blocks, their forward will be used.
            x = module(x)

        # At this point x has shape (B, 8, H/8, W/8).
        # We split the 8 channels into two tensors along the channel dimension:
        #   - mean: first 4 channels
        #   - log_variance: last 4 channels
        # torch.chunk returns a tuple of tensors.
        mean, log_variance = torch.chunk(x, 2, dim=1)

        # Clamp log_variance to a reasonable range to avoid numerical instability.
        # Without clamping, extremely large positive log-variance -> huge variance -> NaNs,
        # and extremely negative log-variance -> near-zero variance -> vanishing gradients.
        # The chosen bounds (-30, 20) are wide: exp(-30) ~ 9.3e-14, exp(20) ~ 4.85e8.
        log_variance = torch.clamp(log_variance, -30, 20)

        # Convert log-variance to variance and then to standard deviation.
        variance = log_variance.exp()
        stdev = variance.sqrt()

        # Reparameterization trick:
        # We transform a standard normal sample `noise ~ N(0,1)` into a sample from
        # N(mean, variance) using: sample = mean + stdev * noise.
        # This keeps the sampling operation differentiable w.r.t. mean and log_variance.
        x = mean + stdev * noise

        # Many implementations scale the latent by a constant factor before passing it
        # to the decoder or downstream model. 0.18215 is such a constant used in some
        # latent diffusion / VAE variants to match expected latent magnitudes.
        x *= 0.18215

        # Return the sampled latent tensor (B, 4, H/8, W/8).
        return x
