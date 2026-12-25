// SPDX-License-Identifier: GPL-3.0-or-later
// Emit a genuine PT_INTERP segment for AGP-packaged ARM64 ELF executables
// without modifying unmodified upstream program sources.
__attribute__((section(".interp"), used, aligned(1)))
const char orchestella_pt_interp[] = "/lib/ld-musl-aarch64.so.1";
