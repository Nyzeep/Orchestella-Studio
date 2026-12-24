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
    conf/sysconf.c env/getenv.c fcntl/fcntl.c fcntl/open.c internal/procfdname.c internal/version.c
    ldso/aarch64/tlsdesc.s ldso/dlerror.c linux/membarrier.c linux/prctl.c linux/sysinfo.c
    linux/utimes.c malloc/libc_calloc.c malloc/mallocng/donate.c malloc/replaced.c misc/getauxval.c
    misc/getrlimit.c signal/aarch64/restore.s signal/sigaction.c stat/fchmod.c stat/fstat.c
    stat/fstatat.c stat/futimesat.c stat/lstat.c stat/mkdir.c stat/stat.c stat/utimensat.c
    stdio/dprintf.c stdio/vdprintf.c string/memmove.c string/memrchr.c string/strdup.c
    string/strrchr.c thread/__timedwait.c thread/__tls_get_addr.c thread/__wait.c
    thread/aarch64/__unmapself.s thread/aarch64/clone.s thread/lock_ptc.c
    thread/pthread_cleanup_push.c thread/pthread_cond_broadcast.c thread/pthread_cond_timedwait.c
    thread/pthread_cond_wait.c thread/pthread_create.c thread/pthread_mutex_lock.c
    thread/pthread_mutex_timedlock.c thread/pthread_mutex_trylock.c thread/pthread_mutex_unlock.c
    thread/pthread_rwlock_rdlock.c thread/pthread_rwlock_timedrdlock.c
    thread/pthread_rwlock_timedwrlock.c thread/pthread_rwlock_tryrdlock.c
    thread/pthread_rwlock_trywrlock.c thread/pthread_rwlock_unlock.c thread/pthread_rwlock_wrlock.c
    thread/pthread_setcancelstate.c thread/pthread_testcancel.c thread/sem_destroy.c
    thread/sem_init.c thread/sem_post.c thread/sem_timedwait.c thread/sem_trywait.c
    thread/sem_wait.c thread/vmlock.c time/__map_file.c time/__month_to_secs.c time/__secs_to_tm.c
    time/__tz.c time/__utc.c time/__year_to_secs.c time/clock_nanosleep.c time/gettimeofday.c
    time/localtime.c time/localtime_r.c time/nanosleep.c unistd/access.c unistd/fchown.c
    unistd/fsync.c unistd/ftruncate.c unistd/getcwd.c unistd/geteuid.c unistd/getpid.c
    unistd/pread.c unistd/pwrite.c unistd/readlink.c unistd/rmdir.c unistd/unlink.c unistd/write.c
)
list(TRANSFORM shared_sources PREPEND "${musl}/src/")
# Keep all object names in the long Ninja response file ASCII, even when
# the Windows checkout path contains characters outside the active codepage.
set(loader "${unpacked}/compat_loader.c")
configure_file("${CMAKE_CURRENT_LIST_DIR}/compat_loader.c" "${loader}" COPYONLY)
set(dynstart "${musl}/ldso/dlstart.c")
add_library(orchestella_musl SHARED ${libc_sources} ${shared_sources} "${loader}" "${dynstart}")
target_include_directories(orchestella_musl PRIVATE "${musl}/src/include" "${musl}/src/internal" "${musl}")
target_compile_definitions(orchestella_musl PRIVATE _XOPEN_SOURCE=700)
target_compile_options(orchestella_musl PRIVATE -ffreestanding -Wno-unused-command-line-argument
    -Wno-shift-op-parentheses -Wno-deprecated-non-prototype)
set_source_files_properties("${loader}" "${dynstart}" PROPERTIES COMPILE_OPTIONS "-fno-stack-protector")
set_source_files_properties("${loader}" PROPERTIES INCLUDE_DIRECTORIES "${CMAKE_CURRENT_LIST_DIR}")
set_target_properties(orchestella_musl PROPERTIES NO_SONAME TRUE)
target_link_options(orchestella_musl PRIVATE -Wl,-e,_dlstart,-soname,libc.so)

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
set(linux_targets orchestella_musl orchestella_sqlite orchestella_zlib orchestella_gzstream orchestella_sqlfuncs)
set(app_entries "")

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
file(CONFIGURE OUTPUT "${unpacked}/compat_apps.h" CONTENT "${app_entries}" @ONLY)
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
