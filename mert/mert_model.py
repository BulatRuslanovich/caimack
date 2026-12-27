# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (c) 2026 Bulat Ruslanovich
"""Model settings and embedding operations shared by inference and benchmarks."""

import math
from pathlib import Path

MODEL = "m-a-p/MERT-v1-330M"
REVISION = "5240c2708a5acaee1007f43fb9735c7dcd0b78c9"
SAMPLE_RATE = 24_000


def pool(vectors: list[list[float]]) -> list[float]:
    if (
        not vectors
        or not vectors[0]
        or any(len(row) != len(vectors[0]) for row in vectors)
    ):
        raise ValueError("fragment embeddings must have equal nonzero dimensions")
    averaged = [sum(column) / len(vectors) for column in zip(*vectors)]
    norm = math.sqrt(sum(value * value for value in averaged))
    if not math.isfinite(norm) or norm < 1e-12:
        raise ValueError("MERT returned a non-finite or zero embedding")
    return [value / norm for value in averaged]


def load_weights(model, checkpoint: Path) -> None:
    import torch

    # Native loading runs PyTorch's compatibility hooks for legacy weight_norm.
    # Transformers 4.38's from_pretrained path can skip these trained parameters.
    state = torch.load(checkpoint, map_location="cpu", weights_only=True, mmap=True)
    model.load_state_dict(state, strict=True)
