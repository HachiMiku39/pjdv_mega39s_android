// JP 1.0.9 guest diagnostic call, ARM64 ABI: x0=game, x1=target.
// The original judgement caller still handles group promotion, effects, scoring
// and results. Only the isolated test launch installs this call-site replacement.
.text
.global judge
judge:
    cbz x0, pending
    cbz x1, pending
    adrp x9, scratch_slot
    ldr x9, [x9, :lo12:scratch_slot]
    cbz x9, pending
    strh wzr, [x9]
    ldrb w9, [x0]
    cbz w9, pending
    adrp x9, pv_flags
    add x9, x9, :lo12:pv_flags
    ldrb w10, [x9]
    cbz w10, pending
    ldrb w10, [x9, #1]
    cbnz w10, pending
    ldr w10, [x1, #0x14]
    cmp w10, #24
    b.hi pending
    ldr s0, [x1, #0x18]
    fmov w10, s0
    ubfx w10, w10, #23, #8
    cmp w10, #255
    b.eq pending
    fcmp s0, #0.0
    b.gt pending
    str wzr, [x1, #0x1c]
    mov w0, #0
    ret
pending:
    mov w0, #21
    ret
