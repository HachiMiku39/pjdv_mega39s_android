"""Run the real local Maxwell->SPIR-V translator on a miss using the Android Tier 1 cache ABI."""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import re
import struct
import subprocess
import tempfile


def engine_id(translator, dotnet, validator):
    h = hashlib.sha256()
    def add(data):
        h.update(len(data).to_bytes(8, "big"))
        h.update(data)
    libraries = list(translator.parent.glob("*.dll")) + list(translator.parent.glob("*.json"))
    for path in sorted(libraries):
        add(path.name.encode())
        add(hashlib.sha256(path.read_bytes()).digest())
    # Runtime inventory and validator revisions affect reproducibility of the reference adapter.
    runtimes = subprocess.check_output([dotnet, "--list-runtimes"], text=True)
    add("\n".join(sorted(line.partition(" [")[0] for line in runtimes.splitlines())).encode())
    add(subprocess.check_output([validator, "--version"]))
    return "dmsh-v1/" + h.hexdigest()


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--source", type=Path, required=True, help="private generated Shaders directory with jobs.json and shader_map.tsv")
    p.add_argument("--dotnet", type=Path, required=True)
    p.add_argument("--translator", type=Path, required=True, help="locally built dmsh_xlate.dll")
    p.add_argument("--spirv-tools", type=Path, required=True)
    p.add_argument("--cache", type=Path, required=True, help="private Tier 1 cache directory")
    p.add_argument("--out", type=Path, required=True, help="private tool output; keep outside source control")
    p.add_argument("--device-qa", nargs=2, metavar=("ADB", "PRIVATE_DEX"),
                   help="stream real inputs to PortableRead in a caller-staged shell-private DEX on the USB device")
    args = p.parse_args()
    root = Path(__file__).resolve().parents[2]
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    private = args.source.resolve()
    translator = args.translator.resolve(strict=True)
    tool = args.spirv_tools.resolve(strict=True)
    dotnet = args.dotnet.resolve(strict=True)
    engine = engine_id(translator, dotnet, tool / "spirv-val")
    with (private/"shader_map.tsv").open() as table:
        keys = [r["dm_ctl_sha16"] for r in csv.DictReader(table, delimiter="\t")
                if r["package"] == "sprite/sprite_pc.bnsh" and r["index"] == "0"]
    jobs = {job["key"]: job for job in json.loads((private/"jobs.json").read_bytes())}
    retry_profile = private / "jobs-retry.json"
    if retry_profile.is_file():
        # The source importer records successful fallback profiles separately (e.g. debug IR).
        jobs.update({job["key"]: job for job in json.loads(retry_profile.read_bytes())})
    if len(keys) != 2 or any(not re.fullmatch("[0-9a-f]{16}", s) for s in keys):
        raise ValueError("expected the sprite_pc stage pair")
    if {jobs[k]["stage"] for k in keys} != {"vs", "ps"}:
        raise ValueError("unexpected sprite stages")
    with tempfile.TemporaryDirectory(dir=out) as temp:
        w = Path(temp)
        subprocess.run(["javac", "-d", w, root/"app/src/main/java/org/pjdv/android/ShaderContentCache.java",
                        root/"tools/shaders/TranslateOne.java"], check=True)
        for k in keys:
            stage_dir = w/k
            stage_dir.mkdir()
            params = {n: v for n,v in jobs[k].items() if n not in ("code", "key")}
            profile = {"facts": params, "target": "vulkan1.1", "layout": "dmsh-original",
                       "adapter": "android-alpha-host-reference-1"}
            (stage_dir/"profile.json").write_text(json.dumps(profile, sort_keys=True, separators=(",", ":")))
            (stage_dir/"job.json").write_text(json.dumps([{**params, "key": "shader", "code": "machine.bin"}]))
            run = subprocess.run(["java", "-cp", w, "TranslateOne", stage_dir, args.cache.resolve(),
                            params["stage"], private/(k+".bin"), private/(k+".control.bin"),
                            engine, dotnet, translator, out, tool/"spirv-val", k],
                            stdout=subprocess.PIPE, text=True, check=True)
            print(run.stdout, end="", flush=True)
            if args.device_qa:
                adb, dex = args.device_qa
                if not re.fullmatch(r"/data/local/tmp/pjdv-tier1\.[A-Za-z0-9]{6}/qa\.jar", dex):
                    raise ValueError("device QA path must be a shell-private mktemp directory")
                stage, _, digest = run.stdout.splitlines()[-1].split()
                if stage != params["stage"] or not re.fullmatch("[0-9a-f]{64}",digest):
                    raise ValueError("unexpected translator result")
                parts = [(private/(k+".bin")).read_bytes(), (private/(k+".control.bin")).read_bytes(),
                         (stage_dir/"profile.json").read_bytes(), engine.encode(),
                         (args.cache/(digest+".pjs")).read_bytes(), hashlib.sha256((out/(k+".spv")).read_bytes()).digest()]
                payload = b"".join(struct.pack(">I",len(part)) + part for part in parts)
                subprocess.run([adb, "-d", "shell", "-T", "CLASSPATH="+dex, "app_process", "/system/bin",
                                "PortableRead", dex.rsplit("/",1)[0], digest, stage], input=payload, check=True)


if __name__ == "__main__":
    main()
