# Use the same CUDA and PyTorch versions as the VLM service.
FROM pytorch/pytorch:2.5.1-cuda12.1-cudnn9-runtime

ENV PYTHONDONTWRITEBYTECODE=1
ENV PYTHONUNBUFFERED=1
ENV PIP_NO_CACHE_DIR=1

# Model weights are mounted from the host.
ENV SD_MODEL_DIR=/models/stable-diffusion
ENV SD_DEVICE=auto

WORKDIR /app

COPY requirements.txt .

RUN python -m pip install --upgrade pip \
    && python -m pip install -r requirements.txt

# Copy application source, not model weights.
COPY . .

EXPOSE 8002

# Model initialization can take time.
HEALTHCHECK --interval=30s --timeout=10s --start-period=5m --retries=3 \
    CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8002/ready', timeout=5)" || exit 1

# One process keeps one copy of the model in memory.
CMD ["python", "-m", "uvicorn", "api:app", "--host", "0.0.0.0", "--port", "8002", "--workers", "1"]
