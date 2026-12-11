"""Prepare a privately supplied shader pair for the Android driver probe."""
import argparse
import csv
import json
from pathlib import Path
import re
import subprocess
import tempfile


def run(*args):
    result = subprocess.run(args, text=True, capture_output=True)
    if result.returncode:
        raise RuntimeError(f"{Path(args[0]).name}: {result.stderr.strip()}")
    return result.stdout



def packed_integer_color(code):
    # The actual sprite streams contain four unsigned bytes. The translator's untyped
    # float load followed by a bitcast describes the guest instruction, but does not
    # describe the Vulkan vertex format. Match only the observed scalar-access path.
    lines = [line.strip() for line in code]
    def ident(rhs):
        return next((m[1] for line in lines if (m := re.fullmatch(r"(%\d+) = " + rhs, line))), None)

    def mentions(line, name):
        return name in line.split()

    def exactly_one(values):
        if len(values) != 1:
            raise ValueError("Unexpected packed color input in guest shader")
        return values[0]

    u32 = ident("OpTypeInt 32 0")
    f32 = ident("OpTypeFloat 32")
    color = exactly_one([m[1] for line in lines if (m := re.fullmatch(r"OpDecorate (%\d+) Location 1", line))
                         and any(re.fullmatch(m[1] + r" = OpVariable %\d+ Input", x) for x in lines)])
    if not u32 or not f32:
        raise ValueError("Expected 32-bit float and uint intermediates")
    decl = []
    def require_type(rhs, label):
        existing = ident(rhs)
        if existing:
            return existing
        decl.append(f"{label} = {rhs}")
        return label
    vector = require_type(f"OpTypeVector {u32} 4", "%pjdv_color_uint4")
    pvector = require_type(f"OpTypePointer Input {vector}", "%pjdv_color_vector_ptr")
    pscalar = require_type(f"OpTypePointer Input {u32}", "%pjdv_color_component_ptr")

    new = {}
    addresses = []
    for i, line in enumerate(lines):
        if not mentions(line, color):
            continue
        if re.fullmatch(color + r" = OpVariable %\d+ Input", line):
            new[i] = [*decl, f"{color} = OpVariable {pvector} Input"]
        elif (m := re.fullmatch(r"(%\d+) = OpAccessChain %\d+ " + color + r" (%\d+)", line)):
            addresses.append(m[1])
            new[i] = [f"{m[1]} = OpAccessChain {pscalar} {color} {m[2]}"]
        elif line.split()[0] not in {"OpEntryPoint", "OpDecorate", "OpName"}:
            raise ValueError(f"Unexpected color attribute use: {line}")
    if not 3 <= len(addresses) <= 4:
        raise ValueError("Expected three or four packed color component reads")

    for address in addresses:
        users = [(i, line) for i, line in enumerate(lines) if mentions(line, address) and not line.startswith(address + " =")]
        i, line = exactly_one(users)
        load = re.fullmatch(r"(%\d+) = OpLoad " + f32 + " " + address, line)
        if not load:
            raise ValueError(f"Unexpected color component access: {line}")
        bits = load[1]
        new[i] = [f"{bits} = OpLoad {u32} {address}"]
        uses = [(j, x) for j, x in enumerate(lines) if mentions(x, bits) and not x.startswith(bits + " =")]
        j, use = exactly_one(uses)
        cast = re.fullmatch(r"(%\d+) = OpBitcast " + u32 + " " + bits, use)
        if not cast:
            raise ValueError(f"Expected exact bit reinterpretation for color: {use}")
        new[j] = [f"{cast[1]} = OpCopyObject {u32} {bits}"]
    return [out for i, original in enumerate(code) for out in new.get(i, [original])]

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tools", type=Path, required=True, help="Directory containing spirv-val/as/dis/opt")
    parser.add_argument("--map", type=Path, required=True)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True, help="Private scratch directory outside the repo")
    parser.add_argument("--material", choices=["sprite", "skin", "sprite_pctdn", "sprite_pct_movie", "sprite_pct2"], default="sprite")
    args = parser.parse_args()
    package, layout = {
        "sprite": ("sprite/sprite_pc.bnsh", {"vs": ([1], []), "ps": ([2], [1])}),
        "sprite_pctdn": ("sprite/sprite_pctdn.bnsh", {"vs": ([1], []), "ps": ([2], [1])}),
        "sprite_pct_movie": ("sprite/sprite_pct_movie.bnsh", {"vs": ([1], []), "ps": ([3], [1, 2])}),
        "sprite_pct2": ("sprite/sprite_pct2.bnsh", {"vs": ([1], []), "ps": ([4, 5], [1, 2, 3])}),
        "skin": ("hlsl/skin_defaults.bnsh", {
            "vs": ([1, 3, 4, 5, 6], [2]), "ps": ([11, 12, 13, 14, 15], list(range(1, 11)))})
    }[args.material]
    args.out.mkdir(parents=True, exist_ok=True)
    stages = {}
    with args.map.open(encoding="utf-8") as file:
        for row in csv.DictReader(file, delimiter="\t"):
            if row["package"] != package or row["index"] != "0":
                continue
            key = row["dm_ctl_sha16"]
            if not re.fullmatch("[a-fA-F0-9]{16}", key):
                raise ValueError("Invalid shader key")
            meta = json.loads((args.cache / f"{key}.res.json").read_text())
            stage = meta["stage"]
            actual = (sorted(c["binding"] for c in meta["cbufs"]), sorted(t["binding"] for t in meta["textures"]))
            if actual != layout.get(stage) or meta["images"] or meta["sbufs"]:
                raise ValueError(f"{key}: descriptor layout differs for {package}")
            stages[stage] = key
    if set(stages) != {"vs", "ps"}:
        raise ValueError(f"Expected the vertex and fragment stages for {package} index 0")

    for stage in ("vs", "ps"):
        key = stages[stage]
        source = args.cache / f"{key}.spv"
        tool = args.tools
        env = ["--target-env", "vulkan1.1"]
        run(tool / "spirv-val", *env, source)
        with tempfile.TemporaryDirectory(dir=args.out) as directory:
            work = Path(directory)
            optimized = work / "optimized.spv"
            # Preserve the descriptor slots used by the runtime and the host layout.
            run(tool / "spirv-opt", "--target-env=vulkan1.1", "--preserve-bindings", "-O",
                source, "-o", optimized)
            code = run(tool / "spirv-dis", "--raw-id", optimized).splitlines()
            if stage == "vs" and args.material in {"sprite_pctdn", "sprite_pct_movie", "sprite_pct2"}:
                code = packed_integer_color(code)
            # Each guest stage independently numbers its resources from binding 0.
            # Give the fragment stage its own Vulkan descriptor set.
            if stage == "ps":
                code = [re.sub(r"(\bOpDecorate %\d+ DescriptorSet )0$", r"\g<1>1", line) for line in code]
            extension = 'OpExtension "SPV_EXT_fragment_shader_interlock"'
            removed = []
            for original in list(code):
                op = original.strip()
                if ((not op.startswith("OpCapability ") or op == "OpCapability Shader")
                        and op != extension):
                    continue
                candidate = [line for line in code if line != original]
                assembly = work / "probe.spvasm"
                binary = work / "probe.spv"
                assembly.write_text("\n".join(candidate) + "\n")
                run(tool / "spirv-as", *env, assembly, "-o", binary)
                result = subprocess.run([tool / "spirv-val", *env, binary], capture_output=True)
                if result.returncode == 0:
                    code = candidate
                    removed.append(op)
            caps = [line.strip() for line in code if "OpCapability " in line or "OpExtension " in line]
            if caps != ["OpCapability Shader"]:
                raise ValueError(f"{key} requires features outside the minimal probe: {caps}")
            assembly = work / "final.spvasm"
            final = args.out / f"{args.material}-{stage}.spv"
            assembly.write_text("\n".join(code) + "\n")
            run(tool / "spirv-as", *env, assembly, "-o", final)
            run(tool / "spirv-val", *env, final)
            print(f"{stage} {key}: {source.stat().st_size} -> {final.stat().st_size} bytes; "
                  f"removed {len(removed)} declarations; validated Vulkan 1.1; retained {caps}")


if __name__ == "__main__":
    main()
