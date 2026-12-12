FROM python:3.12-slim

RUN apt-get update && apt-get install -y --no-install-recommends \
    gocryptfs \
    fuse3 \
    ffmpeg \
    ca-certificates \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY app ./app
COPY .env.example ./.env.example

ENV HOST=0.0.0.0
ENV PORT=8080
ENV VAULT_CIPHER_DIR=/data/vault_cipher
ENV VAULT_MOUNT_DIR=/data/vault_mount

EXPOSE 8080

CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8080"]
