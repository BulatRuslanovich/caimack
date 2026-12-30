# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (c) 2026 Bulat Ruslanovich
"""Model settings and weight loading shared by inference and benchmarks."""

from pathlib import Path

MODEL = "m-a-p/MERT-v1-330M"
REVISION = "5240c2708a5acaee1007f43fb9735c7dcd0b78c9"
SAMPLE_RATE = 24_000


def load_weights(model, checkpoint: Path) -> None:
    import torch

    # Native loading runs PyTorch's compatibility hooks for legacy weight_norm.
    # Transformers 4.38's from_pretrained path can skip these trained parameters.
    state = torch.load(checkpoint, map_location="cpu", weights_only=True, mmap=True)
    model.load_state_dict(state, strict=True)
