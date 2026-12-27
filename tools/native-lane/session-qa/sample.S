// SPDX-License-Identifier: GPL-3.0-or-later
// Fixed ARM64 loader exercise: write one marker to stdout, then exit.
.text
.global _start
_start:
    mov x0, #1
    adr x1, marker
    mov x2, #10
    mov x8, #64
    svc #0
    cmp x0, #10
    cset x0, ne
    mov x8, #93
    svc #0
marker:
    .ascii "QA_LOADED\n"
