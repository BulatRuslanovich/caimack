# syntax=docker/dockerfile:1
FROM python:3.12.12-slim-bookworm AS base

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1

RUN sed -i 's|http://deb.debian.org|https://deb.debian.org|g' /etc/apt/sources.list.d/debian.sources \
    && apt-get -o Acquire::Retries=2 -o Acquire::https::Timeout=30 update \
    && apt-get -o Acquire::Retries=2 -o Acquire::https::Timeout=30 install -y --no-install-recommends libgomp1 libnuma1 libelf1 \
    && rm -rf /var/lib/apt/lists/*

ARG TORCH_INDEX_URL=https://download.pytorch.org/whl/cu126
RUN --mount=type=cache,target=/root/.cache/pip \
    python -m venv /opt/venv \
    && /opt/venv/bin/pip install --timeout 120 torch==2.8.0 --index-url "${TORCH_INDEX_URL}"
RUN --mount=type=cache,target=/root/.cache/pip \
    /opt/venv/bin/pip install transformers==4.38.2 numpy==1.26.4 huggingface-hub==0.36.2 \
    && /opt/venv/bin/pip check

ENV PATH=/opt/venv/bin:$PATH \
    HF_HUB_DISABLE_TELEMETRY=1 \
    NVIDIA_DRIVER_CAPABILITIES=compute,utility \
    OMP_NUM_THREADS=2 \
    MKL_NUM_THREADS=2

WORKDIR /app

# Only the file-based benchmark needs ffprobe and ffmpeg. The API sends PCM.
FROM base AS benchmark
RUN apt-get -o Acquire::Retries=2 update \
    && apt-get -o Acquire::Retries=2 install -y --no-install-recommends ffmpeg \
    && rm -rf /var/lib/apt/lists/*
ENV HF_HOME=/output/huggingface
RUN install -d -o 1000 -g 1000 /output
COPY mert_model.py benchmark_mert.py ./
USER 1000:1000
ENTRYPOINT ["python", "benchmark_mert.py"]

FROM base AS runtime
ENV HF_HOME=/models
RUN install -d -o 1000 -g 1000 /models
COPY mert_model.py serve_mert.py ./
USER 1000:1000
ENTRYPOINT ["python", "serve_mert.py"]
