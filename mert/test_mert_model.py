# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (c) 2026 Bulat Ruslanovich
import importlib.util
import math
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from mert_model import load_weights, pool


class EmbeddingTests(unittest.TestCase):
    def test_pool_rejects_invalid_vectors(self):
        for vectors in [[], [[]], [[1], [1, 2]], [[math.nan]], [[math.inf]], [[0, 0]]]:
            with self.assertRaises(ValueError):
                pool(vectors)

    def test_pool_normalizes_the_mean(self):
        self.assertEqual(pool([[1, 0], [0, 1]]), [1 / math.sqrt(2), 1 / math.sqrt(2)])


@unittest.skipUnless(importlib.util.find_spec("torch"), "requires PyTorch")
class CheckpointCompatibilityTests(unittest.TestCase):
    def test_legacy_normalization_keeps_the_original_model_output(self):
        import torch

        legacy = torch.nn.utils.weight_norm(torch.nn.Conv1d(2, 3, 3), dim=2)
        current = torch.nn.utils.parametrizations.weight_norm(
            torch.nn.Conv1d(2, 3, 3), dim=2
        )
        with TemporaryDirectory() as temporary:
            path = Path(temporary) / "weights.bin"
            torch.save(legacy.state_dict(), path)
            load_weights(current, path)
        sample = torch.arange(18, dtype=torch.float32).reshape(1, 2, 9)
        torch.testing.assert_close(current(sample), legacy(sample))

    def test_an_incomplete_checkpoint_fails_instead_of_using_random_parameters(self):
        import torch

        model = torch.nn.Linear(2, 3)
        with TemporaryDirectory() as temporary:
            path = Path(temporary) / "weights.bin"
            torch.save({"weight": model.weight}, path)
            with self.assertRaises(RuntimeError):
                load_weights(model, path)


if __name__ == "__main__":
    unittest.main()
