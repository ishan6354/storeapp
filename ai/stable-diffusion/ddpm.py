import torch
import numpy as np

class DDPMSampler:
    """
    DDPMSampler: utilities for the forward (noising) and reverse (sampling) processes
    used in Denoising Diffusion Probabilistic Models (DDPMs).

    Read the inline comments below to understand the math and the code mapping.
    """

    def __init__(self, generator: torch.Generator, num_training_steps=1000,
                 beta_start: float = 0.00085, beta_end: float = 0.0120):
        # -----------------------------
        # Noise schedule (betas)
        # -----------------------------
        # Many diffusion implementations use a schedule of small positive numbers
        # β_1, β_2, ..., β_T that control how much noise is added at each step.
        # Here we create a linearly spaced schedule between sqrt(beta_start) and sqrt(beta_end),
        # then square it to get betas. Using the sqrt interpolation is a common trick
        # that makes the schedule slightly different than direct linear interpolation.
        # Result: self.betas is a tensor of length num_training_steps.
        self.betas = torch.linspace(beta_start ** 0.5,
                                    beta_end ** 0.5,
                                    num_training_steps,
                                    dtype=torch.float32) ** 2

        # α_t = 1 - β_t. These are the per-step "keep" factors (how much signal remains).
        self.alphas = 1.0 - self.betas

        # \bar{α}_t = \prod_{s=1}^t α_s (cumulative product across time).
        # This tells us how much of the original image x_0 remains at time t.
        self.alphas_cumprod = torch.cumprod(self.alphas, dim=0)

        # A scalar tensor representing 1.0 used as a fallback when prev timestep < 0.
        self.one = torch.tensor(1.0)

        # RNG generator used for reproducible noise sampling.
        self.generator = generator

        # Number of training timesteps (T in papers).
        self.num_train_timesteps = num_training_steps

        # Default inference timesteps: a reversed array [T-1, T-2, ..., 0]
        # We store timesteps as integers used during sampling.
        self.timesteps = torch.from_numpy(np.arange(0, num_training_steps)[::-1].copy())

    # -----------------------------
    # Inference schedule helpers
    # -----------------------------
    def set_inference_timesteps(self, num_inference_steps=50):
        """
        Choose a smaller set of timesteps for faster sampling.
        Many models are trained with T=1000 but at inference we use fewer steps (e.g., 50).
        This function picks evenly spaced training timesteps and reverses them.
        """
        self.num_inference_steps = num_inference_steps

        # step_ratio = how many training steps correspond to one inference step
        step_ratio = self.num_train_timesteps // self.num_inference_steps

        # Create indices: [0, step_ratio, 2*step_ratio, ...] then reverse them
        timesteps = (np.arange(0, num_inference_steps) * step_ratio).round()[::-1].copy().astype(np.int64)

        # Store as a torch tensor for later use
        self.timesteps = torch.from_numpy(timesteps)

    def _get_previous_timestep(self, timestep: int) -> int:
        """
        Given a current inference timestep index (t), compute the previous
        inference timestep index (t_prev) according to the chosen inference schedule.
        This is used to compute coefficients that map x_t -> x_{t-1}.
        """
        prev_t = timestep - self.num_train_timesteps // self.num_inference_steps
        return prev_t

    # -----------------------------
    # Variance computation
    # -----------------------------
    def _get_variance(self, timestep: int) -> torch.Tensor:
        """
        Compute the variance used when sampling x_{t-1} from the predicted mean.
        The formula implemented here follows the DDPM derivation:
          variance = (1 - \bar{α}_{t-1}) / (1 - \bar{α}_t) * β_t'
        where β_t' is the effective beta between the two chosen inference timesteps.

        We clamp the variance to avoid numerical zero which would break log/exp ops.
        """
        prev_t = self._get_previous_timestep(timestep)

        # \bar{α}_t and \bar{α}_{t-1}
        alpha_prod_t = self.alphas_cumprod[timestep]
        alpha_prod_t_prev = self.alphas_cumprod[prev_t] if prev_t >= 0 else self.one

        # current_beta_t is the effective beta between the two discrete timesteps:
        # current_beta_t = 1 - \bar{α}_t / \bar{α}_{t-1}
        current_beta_t = 1 - alpha_prod_t / alpha_prod_t_prev

        # variance formula derived in DDPM papers 
        variance = (1 - alpha_prod_t_prev) / (1 - alpha_prod_t) * current_beta_t

        # Clamp to a tiny positive value to avoid exact zero (prevents NaNs).
        variance = torch.clamp(variance, min=1e-20)

        return variance

    # -----------------------------
    # Strength (for image editing / inpainting workflows)
    # -----------------------------
    def set_strength(self, strength=1):
        """
        Adjust how many early timesteps to skip when starting from a real image.
        - strength = 1.0 -> use full noise schedule (start from pure noise)
        - strength = 0.0 -> skip all noise (output stays identical to input)
        Practically, we compute a start_step and slice the timesteps array.
        """
        # start_step: number of timesteps to skip at the beginning of the inference schedule
        start_step = self.num_inference_steps - int(self.num_inference_steps * strength)

        # Keep only the later timesteps (closer to 0) so the image is less corrupted.
        self.timesteps = self.timesteps[start_step:]
        self.start_step = start_step

    # -----------------------------
    # Single reverse step (x_t -> x_{t-1})
    # -----------------------------
    def step(self, timestep: int, latents: torch.Tensor, model_output: torch.Tensor):
        """
        Perform one reverse diffusion step.

        Args:
            timestep: integer index into the training schedule (e.g., 999 down to 0)
            latents: current noisy sample x_t (tensor)
            model_output: the model's prediction for the noise (often denoted ε_theta(x_t, t))
                          or sometimes the predicted x_0 depending on model convention.
                          This code assumes model_output is the predicted noise term.

        Returns:
            pred_prev_sample: a sample approximating x_{t-1}
        """

        t = timestep
        prev_t = self._get_previous_timestep(t)

        # -----------------------------
        # Compute coefficients used in the closed-form algebra
        # -----------------------------
        # \bar{α}_t and \bar{α}_{t-1}
        alpha_prod_t = self.alphas_cumprod[t]
        alpha_prod_t_prev = self.alphas_cumprod[prev_t] if prev_t >= 0 else self.one

        # beta_prod_t = 1 - \bar{α}_t  (the cumulative "noise" fraction at time t)
        beta_prod_t = 1 - alpha_prod_t
        beta_prod_t_prev = 1 - alpha_prod_t_prev

        # current_alpha_t = \bar{α}_t / \bar{α}_{t-1}
        current_alpha_t = alpha_prod_t / alpha_prod_t_prev

        # current_beta_t = 1 - current_alpha_t  (effective beta between t and prev_t)
        current_beta_t = 1 - current_alpha_t

        # -----------------------------
        # Predict the original clean sample x_0 from the model output
        # Algebraic rearrangement of:
        #   x_t = sqrt(\bar{α}_t) * x_0 + sqrt(1 - \bar{α}_t) * ε
        # Solve for x_0 given x_t and predicted ε (model_output)
        # -----------------------------
        pred_original_sample = (latents - beta_prod_t ** (0.5) * model_output) / alpha_prod_t ** (0.5)

        # -----------------------------
        # Compute the mean (mu) of q(x_{t-1} | x_t, x_0_pred)
        # The coefficients below come from the DDPM derivation.
        # pred_prev_sample = coef1 * x_0_pred + coef2 * x_t
        # -----------------------------
        pred_original_sample_coeff = (alpha_prod_t_prev ** (0.5) * current_beta_t) / beta_prod_t
        current_sample_coeff = current_alpha_t ** (0.5) * beta_prod_t_prev / beta_prod_t

        pred_prev_sample = pred_original_sample_coeff * pred_original_sample + current_sample_coeff * latents

        # -----------------------------
        # Add stochasticity: sample from N(pred_prev_sample, variance)
        # If t > 0 we add Gaussian noise scaled by the computed variance.
        # If t == 0 we typically return the mean (no noise).
        # -----------------------------
        variance = 0
        if t > 0:
            device = model_output.device
            # Draw standard normal noise with same shape as model_output
            noise = torch.randn(model_output.shape, generator=self.generator, device=device, dtype=model_output.dtype)

            # Scale the noise by sqrt(variance)
            variance = (self._get_variance(t) ** 0.5) * noise

        # The variable `variance` already contains noise * sqrt(var) when t>0, or 0 when t==0
        pred_prev_sample = pred_prev_sample + variance

        return pred_prev_sample

    # -----------------------------
    # Forward noising: sample x_t from x_0
    # -----------------------------
    def add_noise(
        self,
        original_samples: torch.FloatTensor,
        timesteps: torch.IntTensor,
    ) -> torch.FloatTensor:
        """
        Given clean images x_0 and a vector of timesteps t, return noisy images x_t
        sampled from q(x_t | x_0) using the closed-form:
            x_t = sqrt(\bar{α}_t) * x_0 + sqrt(1 - \bar{α}_t) * ε
        This is used during training to create noisy inputs for the model.
        """

        # Move precomputed alphas_cumprod to the same device and dtype as inputs
        alphas_cumprod = self.alphas_cumprod.to(device=original_samples.device, dtype=original_samples.dtype)
        timesteps = timesteps.to(original_samples.device)

        # sqrt_alpha_prod is sqrt(\bar{α}_t) for each sample's timestep
        sqrt_alpha_prod = alphas_cumprod[timesteps] ** 0.5
        sqrt_alpha_prod = sqrt_alpha_prod.flatten()

        # Expand dims so sqrt_alpha_prod can broadcast to original_samples shape
        while len(sqrt_alpha_prod.shape) < len(original_samples.shape):
            sqrt_alpha_prod = sqrt_alpha_prod.unsqueeze(-1)

        # sqrt_one_minus_alpha_prod is sqrt(1 - \bar{α}_t)
        sqrt_one_minus_alpha_prod = (1 - alphas_cumprod[timesteps]) ** 0.5
        sqrt_one_minus_alpha_prod = sqrt_one_minus_alpha_prod.flatten()
        while len(sqrt_one_minus_alpha_prod.shape) < len(original_samples.shape):
            sqrt_one_minus_alpha_prod = sqrt_one_minus_alpha_prod.unsqueeze(-1)

        # Sample standard normal noise ε
        noise = torch.randn(original_samples.shape, generator=self.generator, device=original_samples.device, dtype=original_samples.dtype)

        # Compose the noisy sample using the closed-form equation
        noisy_samples = sqrt_alpha_prod * original_samples + sqrt_one_minus_alpha_prod * noise
        return noisy_samples
