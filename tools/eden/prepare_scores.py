"""Build the M39 registration adapter and attach once to the pinned Eden sources."""
import os, struct, subprocess, sys, tempfile
from pathlib import Path

def prepare(source,ndk):
    src = Path(__file__).parent
    dest = source / 'src/core/loader'
    llvm = next((ndk/'toolchains/llvm/prebuilt').glob('*/bin'))
    with tempfile.TemporaryDirectory() as tmp:
        obj = Path(tmp)/'register.o'
        raw = Path(tmp)/'register.bin'
        subprocess.run([llvm/'clang','-target','aarch64-linux-android28','-c',src/'song_register.s','-o',obj],check=True)
        subprocess.run([llvm/'llvm-objcopy','-O','binary','--only-section=.text',obj,raw],check=True)
        words=struct.unpack('<35I',raw.read_bytes())
    def update(path,text):
        if not path.exists() or path.read_text()!=text:
            path.write_text(text)
    update(dest/'pjdv_register.inc',','.join(hex(w) for w in words)+'\n')
    update(dest/'pjdv_scores.inc',(src/'pjdv_scores.inc').read_text())
    def insert(path,anchor,extra):
        text=path.read_text()
        if text.count(anchor)!=1:raise ValueError('Unexpected Eden revision: '+str(path))
        if anchor+extra not in text:update(path,text.replace(anchor,anchor+extra,1))
    insert(dest/'nso.cpp','#include "core/memory.h"','\n#ifdef __ANDROID__\n#include "core/loader/pjdv_scores.inc"\n#endif')
    insert(dest/'nso.cpp','if (name=="main" && !PjdvAutoPlay::after(pjdv_image,load_into_process)) return std::nullopt;\n#endif',
        '\n#ifdef __ANDROID__\n    if (name=="main" && !PjdvScores::prepare(nso_header,codeset,module_start,image_size,load_base,load_into_process)) return std::nullopt;\n#endif')
    insert(dest/'nso.cpp','u32 image_size = PageAlignSize(u32(codeset.memory.size()) + nso_header.segments[2].bss_size);',
        '\n#ifdef __ANDROID__\n    if (nso_file.GetName()=="main" && !PjdvScores::reserveMain(codeset,image_size)) return std::nullopt;\n#endif')
    fs=source/'src/core/hle/service/filesystem/fsp/fs_i_filesystem.cpp'
    insert(fs,'#include "core/hle/service/filesystem/fsp/fs_i_filesystem.h"',
        '\n#ifdef __ANDROID__\n#include "core/file_sys/errors.h"\nnamespace PjdvScores { bool persist(Core::System&); }\n#endif')
    insert(fs,'Result IFileSystem::Commit() {',
        '\n#ifdef __ANDROID__\n    if (!PjdvScores::persist(system)) R_RETURN(FileSys::ResultInvalidArgument);\n#endif')

if __name__=='__main__':prepare(Path(sys.argv[1]),Path(sys.argv[2]))
