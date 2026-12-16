"""Run inside the product's network-isolated, read-only snapshot. No answer key is mounted."""
import contextlib
import io
import json
import os
import sys

sys.path.insert(0, os.getcwd())
with open("inputs.json", encoding="utf-8") as handle:
    inputs = json.load(handle)

actual = []
with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
    try:
        from subject import solve
    except BaseException as exc:
        actual = [{"exception": type(exc).__name__} for args in inputs]
    else:
        for args in inputs:
            try:
                # Freeze mutable return values before invoking the next case.
                value = json.loads(json.dumps(solve(*args), allow_nan=False))
                actual.append({"value": value})
            except BaseException as exc:
                actual.append({"exception": type(exc).__name__})
print("REPAIR_OBSERVATIONS=" + json.dumps(actual, ensure_ascii=True, allow_nan=False))
