// The Android build targets arm64 only. Bionic already has 64-bit off_t here.
#pragma once
#include <sys/types.h>
_Static_assert(sizeof(off_t) == 8, "The RAR reader requires 64-bit file offsets");
