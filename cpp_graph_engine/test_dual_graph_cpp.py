import sys
from pathlib import Path
import unittest

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dual_graph_cpp as dgc


class TestDualGraphCpp(unittest.TestCase):
    def test_cpp_available_and_exact_parity_with_python(self) -> None:
        self.assertTrue(dgc.cpp_available(), "libdualgraph shared library must be built")
        self.assertEqual(dgc.cpp_version(), "dualgraph-cpp17-csr-v2.0.0")

        rng = np.random.default_rng(20261217)
        n = 150
        m = 900
        src = rng.integers(0, n, size=m, dtype=np.int32)
        dst = rng.integers(0, n, size=m, dtype=np.int32)
        rel = rng.integers(0, 4, size=m, dtype=np.int32)
        ew = rng.uniform(0.2, 1.5, size=m)
        anchor = rng.uniform(0.0, 2.0, size=n)
        obs = (rng.random(n) < 0.15).astype(np.int32)
        rgain = np.array([1.2, 1.5, 1.1, 0.9], dtype=np.float64)

        s_py = dgc.propagate_csr_python(n, src, dst, rel, ew, anchor, obs, rgain, hops=2)
        s_cpp = dgc.propagate_csr(n, src, dst, rel, ew, anchor, obs, rgain, hops=2)
        self.assertLess(float(np.max(np.abs(s_py - s_cpp))), 1e-10)

        sa = rng.uniform(0.0, 10.0, size=n)
        sb = rng.uniform(0.0, 10.0, size=n)
        r_cpp = dgc.rrf_fuse_cpp(sa, sb)
        self.assertEqual(len(r_cpp), n)
        self.assertGreater(float(r_cpp.max()), 0.0)


if __name__ == "__main__":
    unittest.main()
