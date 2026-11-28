/*
 * aarch64 process entry point for the AGB glibc guest demo.
 *
 * The demo is linked without a C runtime startup object (no libc6-dev on the
 * build host), so this replaces glibc's Scrt1.o: it forwards to
 * __libc_start_main() the same way sysdeps/aarch64/start.S does.
 */
    .text
    .globl _start
    .type _start, %function
_start:
    mov     x29, #0
    mov     x30, #0
    mov     x5, x0          /* rtld_fini */
    ldr     x1, [sp]        /* argc */
    add     x2, sp, #8      /* argv */
    mov     x3, #0          /* init (unused since glibc 2.34) */
    mov     x4, #0          /* fini (unused since glibc 2.34) */
    mov     x6, sp          /* stack_end */
    adrp    x0, main
    add     x0, x0, :lo12:main
    bl      __libc_start_main
    brk     #0
    .size _start, .-_start

    .section .note.GNU-stack, "", %progbits
