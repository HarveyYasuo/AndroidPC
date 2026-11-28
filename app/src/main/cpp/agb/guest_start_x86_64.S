/*
 * x86_64 process entry point for the AGB glibc guest demo (Box64/Wine path).
 *
 * Mirrors sysdeps/x86_64/start.S: glibc moved the init/fini arguments out of
 * __libc_start_main in 2.34, so only main/argc/argv/rtld_fini/stack_end
 * matter. Used because the build host has no x86_64 libc6-dev startup objects.
 */
    .text
    .globl _start
    .type _start, %function
_start:
    xorl    %ebp, %ebp          /* mark the outermost frame */
    movq    %rdx, %r9           /* rtld_fini */
    popq    %rsi                /* argc */
    movq    %rsp, %rdx          /* argv */
    andq    $-16, %rsp
    pushq   %rax
    pushq   %rsp                /* stack_end */
    xorl    %r8d, %r8d          /* fini (unused since glibc 2.34) */
    xorl    %ecx, %ecx          /* init (unused since glibc 2.34) */
    leaq    main(%rip), %rdi
    call    __libc_start_main@PLT
    hlt
    .size _start, .-_start

    .section .note.GNU-stack, "", %progbits
