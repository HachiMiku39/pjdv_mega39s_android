"""Attach the title-specific private-save guard to the pinned Eden NSO loader."""
from pathlib import Path
import sys

def prepare(source):
    dest=source/"src/core/loader"
    src=dest/"nso.cpp"
    text=src.read_text()
    for anchor,addition in [
        ('#include "core/loader/nso.h"', '\n#ifdef __ANDROID__\n#include "core/loader/pjdv_autoplay.inc"\n#endif'),
        ('    const auto name = nso_file.GetName();', '''
#ifdef __ANDROID__
    const std::span<const u8> pjdv_image(codeset.memory.data()+module_start,codeset.memory.size()-module_start);
    if (name=="main" && !PjdvAutoPlay::before(nso_header,pjdv_image)) return std::nullopt;
#endif'''),
        ('        std::copy(pi_header.begin() + sizeof(NSOHeader), pi_header.end(), patchable_section.data());\n    }','''
#ifdef __ANDROID__
    if (name=="main" && !PjdvAutoPlay::after(pjdv_image,load_into_process)) return std::nullopt;
#endif''')]:
        inserted=anchor+addition
        if inserted in text: continue
        if text.count(anchor)!=1: raise ValueError("Unexpected Eden NSO loader")
        text=text.replace(anchor,inserted,1)
    anchor='    if (pm && (pm->HasNSOPatch(nso_header.build_id, name) || Settings::values.dump_nso)) {'
    block='''#ifdef __ANDROID__
    if (name=="main" && PjdvAutoPlay::mode()==PjdvAutoPlay::Mode::Isolated) {
        std::span<u8> writable(codeset.memory.data()+module_start,codeset.memory.size()-module_start);
        if (!PjdvAutoPlay::apply(writable)) return std::nullopt;
    } else
#endif
'''
    if block+anchor not in text:
        if text.count(anchor)!=1: raise ValueError("Unexpected upstream IPS loader")
        text=text.replace(anchor,block+anchor,1)
    if text!=src.read_text(): src.write_text(text)
    inc=Path(__file__).with_name("pjdv_autoplay.inc").read_bytes()
    target=dest/"pjdv_autoplay.inc"
    if not target.exists() or inc!=target.read_bytes(): target.write_bytes(inc)

if __name__=="__main__":
    prepare(Path(sys.argv[1]))
