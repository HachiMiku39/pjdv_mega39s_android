"""Execute the emitted IPS call and guest instructions against the real v1.0.9 chart types."""
import hashlib
import re
import struct
import sys
from pathlib import Path
from unicorn import Uc, UC_ARCH_ARM64, UC_MODE_ARM
from unicorn.arm64_const import UC_ARM64_REG_X0, UC_ARM64_REG_X1


def check(ips, linked, main, chart):
    assert ips[:5] == b"IPS32" and ips[-4:] == b"EEOF"
    call, stub = 0x1AF6A4, 0x9FAD40
    assert struct.unpack_from("<I", main, 0x101 + call) == (0x940006D3,)
    patches = {}
    offset = 5
    while offset != len(ips) - 4:
        address, size = struct.unpack_from(">IH", ips, offset)
        patches[address - 0x100] = ips[offset + 6:offset + 6 + size]
        offset += 6 + size
    assert set(patches) == {call, stub} and patches[stub] == linked
    assert hashlib.sha256(chart).hexdigest() == "c1a0c480d8042ef3a89081af241e939742f4aed98d1bf6e4ee28857207b59613"
    profile = (Path(__file__).resolve().parents[2] / "tools/rhythm/ChartProfile.java").read_text()
    arity = [int(v) for v in re.search(r"ARITY = \{([^}]+)", profile).group(1).split(",")]
    words = list(struct.unpack(f"<{len(chart)//4}I", chart))
    assert words[0] == 0x15122517
    note_types = []
    i = 1
    while words[i]:
        op = words[i]
        if op == 6:
            note_types.append(words[i+1])
        i += 1 + arity[op]
    assert len(note_types) == 1006

    # A nonzero module base verifies that ADRP uses runtime PC, including the
    # 1.2 GiB relative reference to the original PV state. Do not run a score or timer here.
    base = 0x186000000
    game, target, scratch = base + 0x22000, base + 0x24000, base + 0x26000
    flags, pointer = base + 0x4D285788, base + 0xCDF608
    cpu = Uc(UC_ARCH_ARM64, UC_MODE_ARM)
    for address in (base+call, base+stub, game, target, scratch, flags, pointer):
        cpu.mem_map(address & ~4095, 4096)
    for rva, record in patches.items():
        cpu.mem_write(base + rva, record)
    cpu.mem_write(pointer, struct.pack("<Q", scratch))
    def judge(kind, remaining, *, playing=1, pv=1, paused=0):
        cpu.mem_write(game,bytes([playing]))
        cpu.mem_write(flags,bytes([pv,paused]))
        cpu.mem_write(scratch,b"\x55\x55")
        cpu.mem_write(target+0x14,struct.pack("<iff",kind,remaining,9.0))
        cpu.reg_write(UC_ARM64_REG_X0,game)
        cpu.reg_write(UC_ARM64_REG_X1,target)
        cpu.emu_start(base+call,base+call+4,count=100)
        grade=cpu.reg_read(UC_ARM64_REG_X0)
        assert cpu.mem_read(scratch,2)==b"\0\0"
        error,=struct.unpack("<f",cpu.mem_read(target+0x1c,4))
        assert error==(0.0 if grade==0 else 9.0)
        return grade
    for kind in note_types:
        assert judge(kind,0.015)==21
        assert judge(kind,0)==(0 if kind<=24 else 21)
    for value in (float("inf"),float("-inf"),float("nan")):
        assert judge(0,value)==21
    assert judge(0,-0.01)==0 and judge(0,0.0,paused=1)==21 and judge(0,0.0,pv=0)==21
    assert judge(-1,0)==21 and judge(25,0)==21 and judge(0,0,playing=0)==21
    print(f"IPS machine code passed on {len(note_types)} Ghost Rule TARGET records and pause/clock/type edge cases. No game score produced.")

if __name__=="__main__":
    check(*(Path(arg).read_bytes() for arg in sys.argv[1:]))
