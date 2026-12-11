"""Check each pinned record against real local data, plus fail-closed scene cases without assets."""
import hashlib
import re
import struct
import sys
from pathlib import Path
tools = Path(__file__).resolve().parents[2] / "tools" / "eden"
sys.path.insert(0, str(tools))
from index_stock_adp import inspect, index

def blob(rows):
    return struct.pack("<3Q", len(rows), len(rows) * 32, 24) + b"".join(
        struct.pack("<fIiIIIfI", time, 0, group, 0, track, prop, scale, 13)
        for time, group, track, prop, scale in rows
    )

unchanged = (0., 0, 0, 10, 1.)
static = (0., 0, 0, 77, 0.6875)
assert inspect(blob([unchanged, static])) == (1, False)
assert inspect(blob([unchanged, (7., 0, 0, 11, 1.)])) == (1, True)
for candidate in [
    [static, static], [unchanged, (1., 0, 0, 77, .75)], [(0., 0, 1, 77, .75)],
    [(0., 0, 0, 77, .74)], [(0., 0, 0, 77, 1.)], [(float("nan"),0,0,20,1.)],
    [(0.,-1,0,20,1.)], [(0.,0,3,20,1.)],
]:
    assert inspect(blob(candidate)) is None
assert inspect(blob([unchanged])[:-1]) is None
if len(sys.argv) == 2:
    root = Path(sys.argv[1])
    current = (tools / "pjdv_stock_adp.inc").read_text()
    assert current == index(root), "stock SHA, paths or expected modifications differ"
    records = re.findall(r'\{0x([0-9a-f]+)ULL, "([^"]+)", (\d+), "([0-9a-f]{64})", (\d+), (true|false)\}', current)
    assert records
    inserted = 0
    base = 0x0100F3100DA46000
    for title, path, size, sha, row, insert in records:
        title = int(title, 16)
        folder = root / ("MEGA39-v1.0.9" if title == base else f"DLC/{title-base-0x1000}")
        raw = (folder / path).read_bytes()
        assert len(raw) == int(size) and hashlib.sha256(raw).hexdigest() == sha
        assert inspect(raw) == (int(row), insert == "true")
        mutated = bytearray(raw)
        mutated[-1] ^= 1
        assert hashlib.sha256(mutated).hexdigest() != sha
        inserted += insert == "true"
    print(f"{len(records)} stock identities verified ({inserted} insertions, {len(records)-inserted} static substitutions)")
print("animated, alternate, malformed, out-of-range and changed profile cases passed")
