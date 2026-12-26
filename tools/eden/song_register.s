// M39 JP 1.0.9. Instructions referenced by index in pjdv_scores.inc.
// Two callers enumerate the song DB, then consult the guest's record map.
.text
.p2align 2
register_rows:
 stp x29,x30,[sp,#-48]!
 stp x19,x20,[sp,#16]
 mov x29,sp
 bl .                           // 3: enumerate
 str x0,[sp,#32]
 adrp x19,0
 mov w20,#1
1:
 ldr w0,[x19]
 mov x1,x19
 bl .                           // 9: register
 add x19,x19,#1,lsl #12
 add x19,x19,#500
 subs w20,w20,#1
 b.ne 1b
 ldr x0,[sp,#32]
 ldp x19,x20,[sp,#16]
 ldp x29,x30,[sp],#48
 ret
snapshot:
 adrp x9,0                      // 18: live
 adrp x10,0                     // 19: shadow
 mov w11,#1
 mov w12,#4596
 mul w11,w11,w12
 add x13,x10,x11
 ldr w14,[x13]
 add w14,w14,#1
 str w14,[x13]
 dmb ish
2:
 ldr w12,[x9],#4
 str w12,[x10],#4
 subs w11,w11,#4
 b.ne 2b
 add w14,w14,#1
 stlr w14,[x13]
 b .                             // 34: original serializer
