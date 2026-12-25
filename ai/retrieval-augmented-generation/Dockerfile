# Use a maintained Python runtime.
FROM python:3.12-slim

# Python runtime configuration.
ENV PYTHONDONTWRITEBYTECODE=1
ENV PYTHONUNBUFFERED=1
ENV PIP_NO_CACHE_DIR=1
ENV PIP_DISABLE_PIP_VERSION_CHECK=1

# Temporary files generated during document processing.
ENV TMPDIR=/tmp/storeapp-rag

WORKDIR /app

# Install only the operating-system certificates needed for HTTPS.
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates \
    && rm -rf /var/lib/apt/lists/*

# Install Python dependencies separately to improve Docker caching.
COPY requirements.txt .

RUN python -m pip install --no-cache-dir -r requirements.txt

# Create an unprivileged application user.
RUN groupadd --system storeapp \
    && useradd --system \
       --gid storeapp \
       --home-dir /app \
       --shell /usr/sbin/nologin \
       storeapp \
    && mkdir -p /tmp/storeapp-rag \
    && chown -R storeapp:storeapp /app /tmp/storeapp-rag

# Copy the RAG application.
COPY --chown=storeapp:storeapp . .

# Do not run the service as root.
USER storeapp

EXPOSE 8001

# One worker initially.
# Document indexing and inference will have their own concurrency controls.
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8001", "--workers", "1"]