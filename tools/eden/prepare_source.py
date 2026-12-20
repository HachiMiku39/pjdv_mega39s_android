"""Apply the small, pinned Android host adaptations to the dedicated source checkout."""
import sys
from pathlib import Path

source = Path(sys.argv[1])


def replace_once(path, original, replacement):
    file = source / path
    contents = file.read_text()
    if replacement in contents:
        return
    if contents.count(original) != 1:
        raise SystemExit(f"Unexpected upstream source in {path}")
    file.write_text(contents.replace(original, replacement, 1))


# CMake's legacy quoted fragment passed a literal slash escape to glslang on volumes with spaces.
replace_once(
    "src/video_core/host_shaders/CMakeLists.txt",
    '-I"${FIDELITYFX_INCLUDE_DIR}"',
    '"-I${FIDELITYFX_INCLUDE_DIR}"',
)

# The PJDV Android host uses the Android public Vulkan loader for its default driver.
replace_once(
    "src/android/app/src/main/jni/native.cpp",
    "    // Try to load a custom driver.",
    '    if (custom_driver_name.empty()) {\n'
    '        m_vulkan_library = std::make_shared<Common::DynamicLibrary>("libvulkan.so");\n'
    '        return;\n'
    '    }\n\n'
    '    // Try to load a custom driver.',
)

part = "src/core/file_sys/patch_manager.cpp"
include = '#include "core/file_sys/pjdv_effective_fonts.inc"'
if include not in (source / part).read_text():
    replace_once(part, '#include "common/logging.h"', '#include "common/logging.h"\n#ifdef __ANDROID__\n' + include + '\n#endif')
call = "        ApplyLayeredFS(romfs, title_id, type, fs_controller);"
replace_once(part, call, call + """
#ifdef __ANDROID__
        if (title_id == 0x0100F3100DA46000ULL && type == ContentRecordType::Program)
            romfs = PjdvFont::apply(std::move(romfs));
#endif""")
font = Path(__file__).with_name("pjdv_effective_fonts.inc").read_bytes()
destination = source / "src/core/file_sys/pjdv_effective_fonts.inc"
if not destination.is_file() or destination.read_bytes() != font:
    destination.write_bytes(font)
