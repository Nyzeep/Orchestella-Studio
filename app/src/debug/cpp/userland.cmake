# Called only by the arm64 compat lab. Use the NDK compiler, assembler and
# builtins, but musl's Linux headers, static PIE startup and libc. No host
# make, network access, external sysroot, downloaded binaries or scripts.
enable_language(ASM)
set(unpacked "${CMAKE_CURRENT_BINARY_DIR}/userland")
function(compat_unpack name sha)
    set(archive "${CMAKE_CURRENT_LIST_DIR}/third_party/${name}.tar.gz")
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${archive}")
    file(SHA256 "${archive}" actual)
    if(NOT actual STREQUAL sha)
        message(FATAL_ERROR "Invalid ${name} source archive")
    endif()
    file(ARCHIVE_EXTRACT INPUT "${archive}" DESTINATION "${unpacked}")
endfunction()

# Original releases from https://www.lua.org/ftp/ and https://musl.libc.org/releases/
compat_unpack(lua-5.4.9 2335b6c582a52654f94612bf10d2f4672805d05329aa6568b1d8cd9e5c6fb8e6)
compat_unpack(musl-1.2.6 d585fd3b613c66151fc3249e8ed44f77020cb5e6c1e635a616d3f9f82460512a)
# Original source from https://distfiles.alpinelinux.org/distfiles/v3.22/zlib-1.3.1.tar.gz
compat_unpack(zlib-1.3.1 9a93b2b7dfdac77ceba5a558a580e74667dd6fede4585b91eefb60f03b72df23)
# Original release from https://github.com/mity/md4c/archive/refs/tags/release-0.5.2.tar.gz
compat_unpack(md4c-0.5.2 55d0111d48fb11883aaee91465e642b8b640775a4d6993c2d0e7a8092758ef21)
set(zlib "${unpacked}/zlib-1.3.1")
set(lua "${unpacked}/lua-5.4.9/src")
set(musl "${unpacked}/musl-1.2.6")
set(md4c_root "${unpacked}/md4c-release-0.5.2")
set(arch "${musl}/arch/aarch64")

# Reproduce musl's tools/mkalltypes.sed and bits/syscall.h for aarch64.
file(READ "${arch}/bits/alltypes.h.in" arch_types)
file(READ "${musl}/include/alltypes.h.in" types)
string(REGEX REPLACE "TYPEDEF ([^\n]*) ([A-Za-z0-9_]+);\n"
    "#if defined(__NEED_\\2) && !defined(__DEFINED_\\2)\ntypedef \\1 \\2;\n#define __DEFINED_\\2\n#endif\n"
    types "${arch_types}${types}")
string(REGEX REPLACE "STRUCT ([A-Za-z0-9_]+) ([^\n]*);\n"
    "#if defined(__NEED_struct_\\1) && !defined(__DEFINED_struct_\\1)\nstruct \\1 \\2;\n#define __DEFINED_struct_\\1\n#endif\n"
    types "${types}")
file(CONFIGURE OUTPUT "${unpacked}/bits/alltypes.h" CONTENT "${types}" @ONLY)
file(READ "${arch}/bits/syscall.h.in" syscalls)
string(REPLACE "__NR_" "SYS_" aliases "${syscalls}")
file(CONFIGURE OUTPUT "${unpacked}/bits/syscall.h" CONTENT "${syscalls}${aliases}" @ONLY)

# Carry the license texts into the installed ELF, available via lua --license.
file(READ "${lua}/lua.h" lua_header)
string(FIND "${lua_header}" "* Copyright (C) 1994-2026 Lua.org, PUC-Rio." start)
string(SUBSTRING "${lua_header}" ${start} -1 lua_license)
string(REGEX REPLACE "\n\\*+/.*" "" lua_license "${lua_license}")
file(READ "${musl}/COPYRIGHT" musl_license)
file(READ "${zlib}/LICENSE" zlib_license)
file(READ "${md4c_root}/LICENSE.md" md4c_license)
set(notices "${lua_license}\n\n${musl_license}
Copyright (c) 2012-2020, Arm Limited.
Copyright (c) 2018, Arm Limited.
SPDX-License-Identifier: MIT

Copyright (C) 1993 by Sun Microsystems, Inc. All rights reserved.
Developed at SunSoft, a Sun Microsystems, Inc. business.
Copyright 2004 Sun Microsystems, Inc.  All Rights Reserved.
Permission to use, copy, modify, and distribute this
software is freely granted, provided that this notice
is preserved.

zlib 1.3.1
${zlib_license}

md4c 0.5.2
${md4c_license}")
string(REPLACE "\"" "\\\"" notices "${notices}")
string(REPLACE "\n" "\\n\"\n\"" notices "${notices}")
file(CONFIGURE OUTPUT "${unpacked}/compat_notices.h"
    CONTENT "static const char compat_notices[] = \"${notices}\";\n" @ONLY)

# Only the archive members needed by this program, following musl's aarch64
# source overrides and mallocng. Keep libc separate from Lua's public headers.
set(libc_sources
    math/ldexp.c
    ctype/isalnum.c ctype/iscntrl.c ctype/ispunct.c ctype/isxdigit.c ctype/tolower.c
    ctype/toupper.c env/__environ.c env/__init_tls.c env/__libc_start_main.c
    env/__stack_chk_fail.c errno/__errno_location.c errno/strerror.c exit/_Exit.c
    exit/abort.c exit/abort_lock.c exit/exit.c internal/defsysinfo.c internal/floatscan.c
    internal/libc.c internal/shgetc.c internal/syscall_ret.c internal/vdso.c
    locale/__lctrans.c locale/localeconv.c locale/strcoll.c malloc/free.c
    malloc/lite_malloc.c malloc/mallocng/free.c malloc/mallocng/malloc.c
    malloc/mallocng/realloc.c malloc/realloc.c math/__cos.c math/__fpclassifyl.c
    math/__math_divzero.c math/__math_invalid.c math/__math_oflow.c math/__math_uflow.c
    math/__math_xflow.c math/__rem_pio2.c math/__rem_pio2_large.c math/__signbitl.c
    math/__sin.c math/__tan.c math/aarch64/fabs.c math/aarch64/floor.c math/aarch64/sqrt.c
    math/acos.c math/asin.c math/atan.c math/atan2.c math/copysignl.c math/cos.c math/exp.c
    math/exp_data.c math/fabsl.c math/fmod.c math/fmodl.c math/frexp.c math/frexpl.c
    math/log.c math/log10.c math/log2.c math/log2_data.c math/log_data.c math/pow.c
    math/pow_data.c math/scalbn.c math/scalbnl.c math/sin.c math/tan.c mman/mmap.c
    mman/mprotect.c mman/mremap.c mman/munmap.c multibyte/wcrtomb.c multibyte/wctomb.c
    setjmp/aarch64/longjmp.s setjmp/aarch64/setjmp.s signal/block.c signal/raise.c
    signal/setitimer.c stdio/__fdopen.c stdio/__fmodeflags.c stdio/__lockfile.c
    stdio/__overflow.c stdio/__stdio_close.c stdio/__stdio_exit.c stdio/__stdio_read.c
    stdio/__stdio_seek.c stdio/__stdio_write.c stdio/__stdout_write.c stdio/__toread.c
    stdio/__towrite.c stdio/__uflow.c stdio/fclose.c stdio/feof.c stdio/ferror.c
    stdio/fflush.c stdio/fopen.c stdio/fprintf.c stdio/fputc.c stdio/fputs.c stdio/fread.c
    stdio/freopen.c stdio/fwrite.c stdio/getc.c stdio/ofl.c stdio/ofl_add.c stdio/printf.c
    stdio/puts.c stdio/snprintf.c stdio/stderr.c stdio/stdin.c stdio/stdout.c
    stdio/vfprintf.c stdio/vsnprintf.c stdlib/strtod.c string/aarch64/memcpy.S
    string/aarch64/memset.S string/memchr.c string/memcmp.c string/stpcpy.c string/strchr.c
    string/strchrnul.c string/strcmp.c string/strcpy.c string/strcspn.c string/strlen.c
    string/strncmp.c string/strnlen.c string/strpbrk.c string/strspn.c string/strstr.c
    thread/__lock.c thread/__syscall_cp.c thread/aarch64/__set_thread_area.c
    thread/default_attr.c time/clock.c time/clock_gettime.c time/time.c unistd/_exit.c
    unistd/alarm.c unistd/close.c unistd/dup3.c unistd/lseek.c unistd/read.c
)
list(TRANSFORM libc_sources PREPEND "${musl}/src/")
add_library(compat_musl STATIC ${libc_sources})
target_include_directories(compat_musl PRIVATE "${musl}/src/include" "${musl}/src/internal")
target_compile_definitions(compat_musl PRIVATE _XOPEN_SOURCE=700)
target_compile_options(compat_musl PRIVATE -ffreestanding -fstack-protector-strong
    -mstack-protector-guard=global -Wno-unused-command-line-argument
    -Wno-shift-op-parentheses -Wno-deprecated-non-prototype)
set_source_files_properties(
    "${musl}/src/env/__init_tls.c" "${musl}/src/env/__libc_start_main.c"
    "${musl}/src/env/__stack_chk_fail.c" "${musl}/src/thread/aarch64/__set_thread_area.c"
    PROPERTIES COMPILE_OPTIONS "-fno-stack-protector")

set(lua_sources
    lapi.c lcode.c lctype.c ldebug.c ldo.c ldump.c lfunc.c lgc.c llex.c lmem.c
    lobject.c lopcodes.c lparser.c lstate.c lstring.c ltable.c ltm.c lundump.c
    lvm.c lzio.c lauxlib.c lbaselib.c lmathlib.c lstrlib.c ltablib.c lutf8lib.c
)
list(TRANSFORM lua_sources PREPEND "${lua}/")
set(startup "${musl}/crt/rcrt1.c")
set_source_files_properties("${startup}" PROPERTIES COMPILE_OPTIONS "-DCRT;-fno-stack-protector"
    INCLUDE_DIRECTORIES "${musl}/src/include;${musl}/src/internal")
add_library(orchestella_lua SHARED "${CMAKE_CURRENT_LIST_DIR}/compat_lua.c" ${lua_sources} "${startup}")
target_include_directories(orchestella_lua PRIVATE "${lua}")
target_compile_options(orchestella_lua PRIVATE -fstack-protector-strong -mstack-protector-guard=global)
foreach(target IN ITEMS compat_musl orchestella_lua)
    target_include_directories(${target} PRIVATE "${arch}" "${musl}/arch/generic" "${unpacked}" "${musl}/include")
    target_compile_options(${target} PRIVATE -Os -nostdinc -fvisibility=hidden -mbranch-protection=standard
        -mno-outline-atomics -ffunction-sections -fdata-sections -fno-emulated-tls)
endforeach()
# Soft-float long double helpers from this exact NDK. Explicit linkage keeps
# Android libc, libm and the Android dynamic linker out of the Linux program.
execute_process(COMMAND "${CMAKE_C_COMPILER}" "--target=${CMAKE_C_COMPILER_TARGET}" --print-libgcc-file-name
    OUTPUT_VARIABLE builtins OUTPUT_STRIP_TRAILING_WHITESPACE COMMAND_ERROR_IS_FATAL ANY)
target_link_libraries(orchestella_lua PRIVATE compat_musl "${builtins}")
target_link_options(orchestella_lua PRIVATE -nostdlib
    -Wl,-e,_start,--as-needed,--gc-sections,-Bsymbolic,--exclude-libs,ALL,--pack-dyn-relocs=none
    -Wl,-z,defs,-z,max-page-size=16384)

# Build the filter with NDK UAPI headers, including for the freestanding musl ELF.
# Use -fno-stack-protector (matching compat_seccomp_loader) so loaderless ELFs
# (compat, wc) never gain a GOT relocation for __stack_chk_guard.
add_library(compat_seccomp OBJECT "${CMAKE_CURRENT_LIST_DIR}/compat_seccomp.c")
target_compile_options(compat_seccomp PRIVATE -O2 -Wall -Wextra -Werror -ffreestanding
    -fno-stack-protector -fvisibility=hidden
    -mbranch-protection=standard -ffunction-sections -fdata-sections)
foreach(program IN ITEMS compat wc lua)
    target_sources(orchestella_${program} PRIVATE $<TARGET_OBJECTS:compat_seccomp>)
    target_link_options(orchestella_${program} PRIVATE -Wl,--gc-sections)
endforeach()

# The signed dynamic applications run independently of the static broker.
include("${CMAKE_CURRENT_LIST_DIR}/sql.cmake")
include("${CMAKE_CURRENT_LIST_DIR}/wayland/wayland.cmake")

# LLD hashes the DWARF sections into the ELF build ID before stripping.
# Normalise both the generated source tree and the checkout so that a
# clean rebuild in a different directory produces the same package bytes.
foreach(target IN ITEMS ${linux_targets} compat_seccomp compat_musl
                        orchestella_compat orchestella_wc orchestella_lua orchestella_wlshm)
    target_compile_options(${target} PRIVATE
        "-ffile-prefix-map=${CMAKE_CURRENT_BINARY_DIR}=."
        "-ffile-prefix-map=${CMAKE_CURRENT_LIST_DIR}=compat"
        -fdebug-compilation-dir=.)
endforeach()
foreach(target IN ITEMS compat_seccomp orchestella_compat orchestella_wc orchestella_wlshm)
    target_compile_options(${target} PRIVATE "-ffile-prefix-map=${CMAKE_ANDROID_NDK}=ndk")
endforeach()
# The assembler preprocessor escapes non-ASCII filenames before applying
# the prefix map. Omit line tables for these two upstream assembly files.
set_property(SOURCE "${musl}/src/string/aarch64/memcpy.S" "${musl}/src/string/aarch64/memset.S"
    APPEND PROPERTY COMPILE_OPTIONS -g0)
