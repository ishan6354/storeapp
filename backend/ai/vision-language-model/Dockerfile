# ============================================================
# BASE IMAGE
# ============================================================

# PyTorch with CUDA support.
FROM pytorch/pytorch:2.5.1-cuda12.1-cudnn9-runtime


# ============================================================
# ENVIRONMENT
# ============================================================

ENV PYTHONDONTWRITEBYTECODE=1
ENV PYTHONUNBUFFERED=1
ENV PIP_NO_CACHE_DIR=1

# Model weights are mounted from the host machine.
ENV MODEL_PATH=/models/vlm/paligemma-3b-pt-224-fp16


# ============================================================
# APPLICATION DIRECTORY
# ============================================================

WORKDIR /app


# ============================================================
# DEPENDENCIES
# ============================================================

COPY requirements.txt .

RUN python -m pip install --upgrade pip \
    && python -m pip install -r requirements.txt


# ============================================================
# APPLICATION SOURCE
# ============================================================

COPY . .


# ============================================================
# NETWORK
# ============================================================

EXPOSE 8000


# ============================================================
# CONTAINER HEALTH CHECK
# ============================================================

HEALTHCHECK --interval=30s --timeout=10s --start-period=15m --retries=3 CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/ready', timeout=5)" || exit 1


# ============================================================
# START APPLICATION
# ============================================================

# Use one worker so the 3B model is loaded only once.
CMD ["python", "-m", "uvicorn", "api:app", "--host", "0.0.0.0", "--port", "8000", "--workers", "1"]