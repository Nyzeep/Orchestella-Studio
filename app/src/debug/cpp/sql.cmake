# Pinned upstream source, https://www.sqlite.org/2026/sqlite-amalgamation-3550000.zip
# SQLite is public domain (https://www.sqlite.org/copyright.html).
set(sqlite_name sqlite-amalgamation-3550000)
set(sqlite_archive "${CMAKE_CURRENT_LIST_DIR}/third_party/${sqlite_name}.zip")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${sqlite_archive}")
file(SHA3_256 "${sqlite_archive}" sqlite_hash)
if(NOT sqlite_hash STREQUAL "d1ae05ff834bde94ce8d795034d3727ea12fae09711b96703539ba580b824214")
    message(FATAL_ERROR "Invalid SQLite source archive")
endif()
file(ARCHIVE_EXTRACT INPUT "${sqlite_archive}" DESTINATION "${unpacked}")
set(sqlite "${unpacked}/${sqlite_name}")

# Build just the pinned musl objects for the loader and these applications'
# imports, in addition to the existing static tool's Linux libc sources.
# Recompile with exported symbols. Never glob a previous build's leftovers.
file(CONFIGURE OUTPUT "${unpacked}/version.h" CONTENT "#define VERSION \"1.2.6\"\n" @ONLY)
set(shared_sources
    conf/sysconf.c ctype/isalpha.c ctype/isdigit.c ctype/isgraph.c ctype/islower.c
    ctype/isprint.c ctype/isspace.c ctype/isupper.c env/getenv.c fcntl/fcntl.c fcntl/open.c
    internal/intscan.c internal/procfdname.c internal/version.c ldso/aarch64/tlsdesc.s ldso/dlerror.c
    linux/membarrier.c linux/memfd_create.c linux/prctl.c linux/sysinfo.c linux/utimes.c
    locale/__mo_lookup.c locale/c_locale.c locale/langinfo.c locale/locale_map.c locale/newlocale.c
    locale/setlocale.c locale/uselocale.c
    malloc/calloc.c malloc/libc_calloc.c malloc/mallocng/donate.c malloc/replaced.c
    math/ceil.c math/round.c math/trunc.c
    misc/getauxval.c misc/getrlimit.c misc/syscall.c misc/uname.c
    multibyte/internal.c multibyte/mbrtowc.c multibyte/mbsinit.c
    network/recvmsg.c network/sendmsg.c
    process/execve.c process/posix_spawn.c process/posix_spawn_file_actions_addclose.c
    process/posix_spawn_file_actions_adddup2.c process/posix_spawn_file_actions_destroy.c
    process/posix_spawn_file_actions_init.c process/posix_spawnattr_destroy.c
    process/posix_spawnattr_init.c process/posix_spawnattr_setflags.c
    process/posix_spawnattr_setsigdefault.c process/posix_spawnattr_setsigmask.c
    process/system.c process/waitpid.c
    signal/aarch64/restore.s signal/sigaction.c signal/sigaddset.c signal/sigemptyset.c
    signal/sigfillset.c signal/sigismember.c signal/signal.c signal/sigprocmask.c
    stat/chmod.c stat/fchmod.c stat/fstat.c stat/fstatat.c stat/futimesat.c stat/lstat.c
    stat/mkdir.c stat/stat.c stat/umask.c stat/utimensat.c
    stdio/clearerr.c stdio/dprintf.c stdio/fgetc.c stdio/fgets.c stdio/fileno.c
    stdio/flockfile.c stdio/fseek.c stdio/ftell.c stdio/ftrylockfile.c
    stdio/funlockfile.c stdio/getc_unlocked.c
    stdio/getchar.c stdio/pclose.c stdio/perror.c stdio/popen.c stdio/putchar.c stdio/putc.c
    stdio/remove.c stdio/rename.c stdio/setvbuf.c stdio/sscanf.c stdio/tmpfile.c stdio/tmpnam.c
    stdio/ungetc.c stdio/vdprintf.c stdio/vfscanf.c stdio/vsscanf.c
    stdlib/abs.c stdlib/atoi.c stdlib/atol.c stdlib/bsearch.c stdlib/labs.c stdlib/qsort.c stdlib/qsort_nr.c
    stdlib/strtol.c
    string/memmove.c string/memrchr.c string/stpncpy.c string/strcat.c string/strdup.c
    string/strncat.c string/strncpy.c string/strrchr.c string/strtok.c string/strtok_r.c
    temp/__randname.c temp/mkostemps.c temp/mkstemp.c
    thread/__timedwait.c thread/__tls_get_addr.c thread/__wait.c
    thread/aarch64/__unmapself.s thread/aarch64/clone.s thread/lock_ptc.c
    thread/pthread_cleanup_push.c thread/pthread_cond_broadcast.c thread/pthread_cond_timedwait.c
    thread/pthread_cond_wait.c thread/pthread_create.c thread/pthread_mutex_lock.c
    thread/pthread_mutex_timedlock.c thread/pthread_mutex_trylock.c thread/pthread_mutex_unlock.c
    thread/pthread_rwlock_rdlock.c thread/pthread_rwlock_timedrdlock.c
    thread/pthread_rwlock_timedwrlock.c thread/pthread_rwlock_tryrdlock.c
    thread/pthread_rwlock_trywrlock.c thread/pthread_rwlock_unlock.c thread/pthread_rwlock_wrlock.c
    thread/pthread_setcancelstate.c thread/pthread_sigmask.c thread/pthread_testcancel.c thread/sem_destroy.c
    thread/sem_init.c thread/sem_post.c thread/sem_timedwait.c thread/sem_trywait.c
    thread/sem_wait.c thread/vmlock.c
    time/__map_file.c time/__month_to_secs.c time/__secs_to_tm.c time/__tm_to_secs.c
    time/__tz.c time/__utc.c time/__year_to_secs.c time/clock_nanosleep.c time/difftime.c
    time/gettimeofday.c time/gmtime.c time/gmtime_r.c time/localtime.c time/localtime_r.c
    time/mktime.c time/nanosleep.c time/strftime.c
    unistd/access.c unistd/chdir.c unistd/chown.c unistd/faccessat.c unistd/fchown.c
    unistd/fsync.c unistd/ftruncate.c unistd/getcwd.c unistd/getegid.c unistd/geteuid.c
    unistd/getgid.c unistd/getpid.c unistd/getuid.c unistd/isatty.c unistd/pipe.c
    unistd/pipe2.c unistd/pread.c unistd/pwrite.c unistd/readlink.c unistd/readv.c
    unistd/rmdir.c unistd/sleep.c unistd/unlink.c unistd/usleep.c unistd/write.c unistd/writev.c
)
list(TRANSFORM shared_sources PREPEND "${musl}/src/")

# Apply surgical, fail-closed security hooks to the unpacked copy of dynlink.c
# without modifying third_party/musl-1.2.6.tar.gz.
file(READ "${musl}/ldso/dynlink.c" dynlink_src)
function(dynlink_hook old new)
    string(FIND "${dynlink_src}" "${old}" pos)
    if(pos LESS 0)
        message(FATAL_ERROR "Expected musl dynlink hook anchor missing")
    endif()
    string(REPLACE "${old}" "${new}" dynlink_src "${dynlink_src}")
    set(dynlink_src "${dynlink_src}" PARENT_SCOPE)
endfunction()
dynlink_hook(
    "\t\tenv_path = getenv(\"LD_LIBRARY_PATH\");\n\t\tenv_preload = getenv(\"LD_PRELOAD\");"
    "\t\tenv_path = 0;\n\t\tenv_preload = 0;"
)
dynlink_hook(
    "\tif (dyn[0]&(1<<DT_RUNPATH))\n\t\tp->rpath_orig = p->strings + dyn[DT_RUNPATH];"
    "\tif (dyn[0]&(1<<DT_RUNPATH))\n\t\tp->rpath_orig = p->strings + dyn[DT_RUNPATH];\n\torchestella_check_dso(p->rpath_orig, dyn[0]);"
)
dynlink_hook(
    "\tif (strchr(name, '/')) {"
    "\tif (strchr(name, '/') || strstr(name, \"..\")) return 0;\n\tif (0) {"
)
dynlink_hook(
    "\t\t\tif (p->rpath)\n\t\t\t\tfd = path_open(name, p->rpath, buf, sizeof buf);"
    "\t\t\tif (p->rpath && !strcmp(p->rpath_orig, \"$ORIGIN\"))\n\t\t\t\tfd = path_open(name, sys_path, buf, sizeof buf);"
)
dynlink_hook(
    "\t\tclose(fd);\n\t\tldso.name = ldname;\n\t\tapp.name = argv[0];"
    "\t\tclose(fd);\n\t\torchestella_check_interp(app.phdr, app.phnum, app.phentsize, app.base);\n\t\tldso.name = ldname;\n\t\tapp.name = argv[0];"
)
dynlink_hook(
    "\tCRTJMP((void *)aux[AT_ENTRY], argv-1);"
    "\torchestella_pre_entry(aux[AT_ENTRY], argv-1);"
)
file(CONFIGURE OUTPUT "${unpacked}/dynlink_hooked.c" CONTENT "${dynlink_src}" @ONLY)
unset(dynlink_src)

# Keep all object names in the long Ninja response file ASCII, even when
# the Windows checkout path contains characters outside the active codepage.
set(loader "${unpacked}/compat_loader.c")
configure_file("${CMAKE_CURRENT_LIST_DIR}/compat_loader.c" "${loader}" COPYONLY)
configure_file("${CMAKE_CURRENT_LIST_DIR}/compat_seccomp.h" "${unpacked}/compat_seccomp.h" COPYONLY)
configure_file("${CMAKE_CURRENT_LIST_DIR}/linux_syscall.h" "${unpacked}/linux_syscall.h" COPYONLY)
set(loader_seccomp "${unpacked}/compat_seccomp_loader.c")
configure_file("${CMAKE_CURRENT_LIST_DIR}/compat_seccomp.c" "${loader_seccomp}" COPYONLY)
# Build separately from -nostdinc targets so NDK UAPI headers resolve cleanly on all hosts,
# while keeping the object path ASCII for the long Ninja response file.
add_library(compat_seccomp_loader OBJECT "${loader_seccomp}")
target_compile_options(compat_seccomp_loader PRIVATE -O2 -Wall -Wextra -Werror -ffreestanding
    -fno-stack-protector -fvisibility=hidden -mbranch-protection=standard
    -ffunction-sections -fdata-sections
    "-ffile-prefix-map=${CMAKE_CURRENT_BINARY_DIR}=." -fdebug-compilation-dir=.)
set(dynstart "${musl}/ldso/dlstart.c")
add_library(orchestella_musl SHARED ${libc_sources} ${shared_sources} "${loader}" "${dynstart}" $<TARGET_OBJECTS:compat_seccomp_loader>)
target_include_directories(orchestella_musl PRIVATE "${musl}/src/include" "${musl}/src/internal" "${musl}")
target_compile_definitions(orchestella_musl PRIVATE _XOPEN_SOURCE=700)
target_compile_options(orchestella_musl PRIVATE -ffreestanding -Wno-unused-command-line-argument
    -Wno-shift-op-parentheses -Wno-deprecated-non-prototype)
set_source_files_properties("${loader}" "${dynstart}" PROPERTIES COMPILE_OPTIONS "-fno-stack-protector")
set_source_files_properties("${loader}" PROPERTIES INCLUDE_DIRECTORIES "${CMAKE_CURRENT_LIST_DIR}")
set_target_properties(orchestella_musl PROPERTIES NO_SONAME TRUE)
target_link_options(orchestella_musl PRIVATE -Wl,-e,_dlstart,-soname,libc.so,-Bsymbolic-functions)

add_library(orchestella_sqlite SHARED "${sqlite}/sqlite3.c")
target_compile_definitions(orchestella_sqlite PRIVATE SQLITE_THREADSAFE=0 SQLITE_TEMP_STORE=3
    SQLITE_OMIT_LOAD_EXTENSION SQLITE_OMIT_SHARED_CACHE SQLITE_OMIT_WAL SQLITE_OMIT_DEPRECATED
    SQLITE_DQS=0 SQLITE_MAX_LENGTH=1048576 SQLITE_MAX_SQL_LENGTH=65536
    SQLITE_MAX_EXPR_DEPTH=100 SQLITE_MAX_COLUMN=128 SQLITE_MAX_VARIABLE_NUMBER=128)
target_link_libraries(orchestella_sqlite PRIVATE orchestella_musl)

# Only the buffer APIs. No gzFile, filesystem or external compressor.
set(zlib_sources adler32.c crc32.c deflate.c inffast.c inflate.c inftrees.c trees.c zutil.c)
list(TRANSFORM zlib_sources PREPEND "${zlib}/")
add_library(orchestella_zlib SHARED ${zlib_sources})
target_link_libraries(orchestella_zlib PRIVATE orchestella_musl)

# Full gz* stdio-backed APIs in a separate library so existing R12 tools keep exact DT_NEEDED graphs.
set(zlibio_sources gzlib.c gzread.c gzwrite.c gzclose.c)
list(TRANSFORM zlibio_sources PREPEND "${zlib}/")
add_library(orchestella_zlibio SHARED ${zlibio_sources})
target_include_directories(orchestella_zlibio PRIVATE "${zlib}")
target_compile_definitions(orchestella_zlibio PRIVATE HAVE_UNISTD_H=1)
target_link_libraries(orchestella_zlibio PRIVATE orchestella_zlib orchestella_musl)

# Full unmodified Lua 5.4.9 runtime library (MIT) for the unmodified upstream lua.c CLI.
set(lua54_sources
    lapi.c lauxlib.c lbaselib.c lcode.c lcorolib.c lctype.c ldblib.c ldebug.c ldo.c ldump.c
    lfunc.c lgc.c linit.c liolib.c llex.c lmathlib.c lmem.c loadlib.c lobject.c lopcodes.c
    loslib.c lparser.c lstate.c lstring.c lstrlib.c ltable.c ltablib.c ltm.c lundump.c
    lutf8lib.c lvm.c lzio.c
)
list(TRANSFORM lua54_sources PREPEND "${lua}/")
add_library(orchestella_lua54 SHARED ${lua54_sources})
target_include_directories(orchestella_lua54 PRIVATE "${lua}")
target_compile_definitions(orchestella_lua54 PRIVATE LUA_USE_POSIX)
target_link_libraries(orchestella_lua54 PRIVATE orchestella_musl)

# Unmodified md4c 0.5.2 CommonMark/GFM parser and HTML renderer (MIT).
add_library(orchestella_md4c SHARED
    "${md4c_root}/src/md4c.c"
    "${md4c_root}/src/md4c-html.c"
    "${md4c_root}/src/entity.c"
)
target_include_directories(orchestella_md4c PRIVATE "${md4c_root}/src")
target_compile_definitions(orchestella_md4c PRIVATE MD4C_USE_UTF8)
target_link_libraries(orchestella_md4c PRIVATE orchestella_musl)

set(app_start "${musl}/crt/crt1.c")
set_source_files_properties("${app_start}" PROPERTIES COMPILE_OPTIONS "-DCRT;-fno-stack-protector"
    INCLUDE_DIRECTORIES "${musl}/src/include;${musl}/src/internal")
add_library(orchestella_gzstream SHARED "${CMAKE_CURRENT_LIST_DIR}/compat_gzstream.c")
target_include_directories(orchestella_gzstream PRIVATE "${zlib}")
target_link_libraries(orchestella_gzstream PRIVATE orchestella_zlib orchestella_musl)
target_compile_options(orchestella_gzstream PRIVATE -Wall -Wextra -Werror)
# The pinned amalgamation also contains upstream ext/misc sources. Compile
# only these sections, never the CLI, fileio, .load or a module search path.
file(READ "${sqlite}/shell.c" sqlite_shell)
foreach(ext IN ITEMS shathree decimal base64 regexp series)
    string(FIND "${sqlite_shell}" "/************************* Begin ext/misc/${ext}.c " begin)
    string(FIND "${sqlite_shell}" "/************************* End ext/misc/${ext}.c " end)
    if(begin LESS 0 OR end LESS_EQUAL begin)
        message(FATAL_ERROR "Missing pinned SQLite extension")
    endif()
    math(EXPR length "${end} - ${begin}")
    string(SUBSTRING "${sqlite_shell}" ${begin} ${length} ext_source)
    file(CONFIGURE OUTPUT "${unpacked}/${ext}.inc" CONTENT "${ext_source}" @ONLY)
endforeach()
unset(sqlite_shell)
add_library(orchestella_sqlfuncs SHARED "${CMAKE_CURRENT_LIST_DIR}/compat_sqlfuncs.c")
target_include_directories(orchestella_sqlfuncs PRIVATE "${sqlite}")
target_compile_definitions(orchestella_sqlfuncs PRIVATE SQLITE_CORE SQLITE_OMIT_LOAD_EXTENSION NDEBUG)
target_link_libraries(orchestella_sqlfuncs PRIVATE orchestella_sqlite orchestella_musl)
set(linux_targets orchestella_musl orchestella_sqlite orchestella_zlib orchestella_zlibio
    orchestella_lua54 orchestella_md4c orchestella_gzstream orchestella_sqlfuncs)
set(app_entries "")
set(cli_app_entries "")
set(wl_app_entries "")

# Register an entry point once. The loader receives only literal names
# generated here, never a module path, linker flag or a user-supplied argv.
function(compat_linux_app name source)
    if(NOT name MATCHES "^[a-z][a-z0-9]*$")
        message(FATAL_ERROR "Invalid Linux application name")
    endif()
    set(target "orchestella_${name}")
    add_library(${target} SHARED "${CMAKE_CURRENT_LIST_DIR}/${source}"
        "${CMAKE_CURRENT_LIST_DIR}/compat_app.c" "${app_start}" $<TARGET_OBJECTS:compat_seccomp>)
    target_compile_options(${target} PRIVATE -Wall -Wextra -Werror)
    target_link_libraries(${target} PRIVATE ${ARGN} orchestella_musl)
    target_link_options(${target} PRIVATE -Wl,-e,_start)
    set(linux_targets ${linux_targets} ${target} PARENT_SCOPE)
    set(app_entries "${app_entries}APP(${name})\n" PARENT_SCOPE)
endfunction()

# Register an unmodified upstream ARM64 ELF CLI program (no compat_app.c wrapper,
# carries real PT_INTERP=/lib/ld-musl-aarch64.so.1; seccomp + RLIMITs applied by loader).
function(compat_upstream_cli_app name source_path)
    if(NOT name MATCHES "^[a-z][a-z0-9]*$")
        message(FATAL_ERROR "Invalid upstream CLI application name")
    endif()
    set(target "orchestella_${name}")
    add_library(${target} SHARED "${source_path}" "${app_start}" "${CMAKE_CURRENT_LIST_DIR}/compat_interp.c")
    target_link_libraries(${target} PRIVATE ${ARGN} orchestella_musl)
    target_link_options(${target} PRIVATE -Wl,-e,_start)
    set(linux_targets ${linux_targets} ${target} PARENT_SCOPE)
    set(cli_app_entries "${cli_app_entries}CLI_APP(${name})\n" PARENT_SCOPE)
endfunction()

function(compat_wl_client_app name source_path)
    if(NOT name MATCHES "^[a-z][a-z0-9]*$")
        message(FATAL_ERROR "Invalid Wayland client application name")
    endif()
    set(target "orchestella_${name}")
    add_library(${target} SHARED "${source_path}" "${app_start}" "${CMAKE_CURRENT_LIST_DIR}/compat_interp.c")
    target_compile_options(${target} PRIVATE -Wall -Wextra -Werror)
    target_link_libraries(${target} PRIVATE ${ARGN} orchestella_musl)
    target_link_options(${target} PRIVATE -Wl,-e,_start)
    set(linux_targets ${linux_targets} ${target} PARENT_SCOPE)
    set(wl_app_entries "${wl_app_entries}WL_APP(${name})\n" PARENT_SCOPE)
endfunction()

foreach(tool IN ITEMS sql query csvsql)
    compat_linux_app(${tool} compat_sql.c orchestella_sqlfuncs orchestella_sqlite)
    target_include_directories(orchestella_${tool} PRIVATE "${sqlite}")
endforeach()
target_compile_definitions(orchestella_query PRIVATE COMPAT_QUERY=1)
target_compile_definitions(orchestella_csvsql PRIVATE COMPAT_QUERY=1 COMPAT_CSV=1)
compat_linux_app(sha3sum compat_codec.c orchestella_sqlfuncs)
compat_linux_app(base64 compat_codec.c orchestella_sqlfuncs)
target_compile_definitions(orchestella_base64 PRIVATE COMPAT_ENCODE=1)
compat_linux_app(unbase64 compat_codec.c orchestella_sqlfuncs)
target_compile_definitions(orchestella_unbase64 PRIVATE COMPAT_DECODE=1)
compat_linux_app(crc32 compat_crc32.c orchestella_zlib)
target_include_directories(orchestella_crc32 PRIVATE "${zlib}")
compat_linux_app(gzip compat_gzip.c orchestella_gzstream)
compat_linux_app(gunzip compat_gzip.c orchestella_gzstream)
target_compile_definitions(orchestella_gunzip PRIVATE COMPAT_DECOMPRESS=1)
compat_linux_app(json compat_json.c orchestella_sqlite orchestella_gzstream)
target_include_directories(orchestella_json PRIVATE "${sqlite}")

# Unmodified upstream CLI programs sharing the exact same musl loader:
# 1. Lua 5.4.9 official CLI (MIT) -> liborchestella_lua54.so -> libc.so
compat_upstream_cli_app(lua54cli "${lua}/lua.c" orchestella_lua54)
target_include_directories(orchestella_lua54cli PRIVATE "${lua}")
target_compile_definitions(orchestella_lua54cli PRIVATE LUA_USE_POSIX)

# 2. zlib 1.3.1 official minigzip (zlib license) -> liborchestella_zlibio.so -> liborchestella_zlib.so -> libc.so
compat_upstream_cli_app(minigzip "${unpacked}/zlib-1.3.1/test/minigzip.c" orchestella_zlibio orchestella_zlib)
target_include_directories(orchestella_minigzip PRIVATE "${zlib}")
target_compile_definitions(orchestella_minigzip PRIVATE HAVE_UNISTD_H=1)

# 3. md4c 0.5.2 official md2html (MIT) -> liborchestella_md4c.so -> libc.so
compat_upstream_cli_app(md2html "${md4c_root}/md2html/md2html.c" orchestella_md4c)
target_sources(orchestella_md2html PRIVATE "${md4c_root}/md2html/cmdline.c")
target_include_directories(orchestella_md2html PRIVATE "${md4c_root}/src" "${md4c_root}/md2html")
target_compile_definitions(orchestella_md2html PRIVATE MD_VERSION_MAJOR=0 MD_VERSION_MINOR=5 MD_VERSION_RELEASE=2)

# 4. Real lightweight Linux user-space interactive Wayland client (wl_shm + memfd + xdg_shell + wl_seat)
compat_wl_client_app(wlclient "${CMAKE_CURRENT_LIST_DIR}/wayland/wlclient.c")

file(CONFIGURE OUTPUT "${unpacked}/compat_apps.h" CONTENT "${app_entries}" @ONLY)
file(CONFIGURE OUTPUT "${unpacked}/compat_cli_apps.h" CONTENT "${cli_app_entries}" @ONLY)
file(CONFIGURE OUTPUT "${unpacked}/compat_wl_apps.h" CONTENT "${wl_app_entries}" @ONLY)
target_include_directories(orchestella_compat PRIVATE "${unpacked}")

foreach(target IN LISTS linux_targets)
    set_target_properties(${target} PROPERTIES SKIP_BUILD_RPATH TRUE)
    target_include_directories(${target} PRIVATE "${arch}" "${musl}/arch/generic" "${unpacked}")
    target_include_directories(${target} SYSTEM PRIVATE "${musl}/include")
    target_compile_options(${target} PRIVATE -Os -nostdinc -fstack-protector-strong
        -mstack-protector-guard=global -mbranch-protection=standard -mno-outline-atomics
        -fno-emulated-tls -ffunction-sections -fdata-sections)
    target_link_libraries(${target} PRIVATE "${builtins}")
    target_link_options(${target} PRIVATE -nostdlib
        -Wl,--as-needed,--gc-sections,--exclude-libs,ALL,--pack-dyn-relocs=none
        -Wl,-z,defs,-z,max-page-size=16384,-z,relro,-z,now)
endforeach()
