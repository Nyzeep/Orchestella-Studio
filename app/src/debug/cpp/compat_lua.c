// Standalone Linux program for trusted, locally entered Lua source only.
// No host paths, module loader, environment, bytecode reader or shell API.
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>
#include <unistd.h>
#include <lua.h>
#include <lauxlib.h>
#include <lualib.h>
#include "compat_notices.h"
#include "compat_seccomp.h"

#define BYTE_LIMIT 65536
#define HEAP_LIMIT (8 * 1024 * 1024)
static char source[BYTE_LIMIT + 1], input[BYTE_LIMIT + 1];
static int input_len;
static size_t allocated;

static void *limited_allocator(void *ud, void *ptr, size_t old, size_t size) {
    (void)ud;
    if (!ptr) old = 0;  // Lua supplies a type tag for new objects.
    if (!size) {
        allocated -= old;
        free(ptr);
        return NULL;
    }
    if (size > HEAP_LIMIT - allocated + old) return NULL;
    void *p = realloc(ptr, size);
    if (p) allocated = allocated - old + size;
    return p;
}

static int read_bounded(int fd, char *buffer) {
    int n = 0;
    while (n <= BYTE_LIMIT) {
        ssize_t count = read(fd, buffer + n, BYTE_LIMIT + 1 - n);
        if (count < 0 && errno == EINTR) continue;
        if (count < 0) return -1;
        if (!count) return n;
        n += (int)count;
    }
    return -1;
}

static int read_input(lua_State *L) {
    lua_pushlstring(L, input, input_len);
    return 1;
}

// An error raised with lua_error could be caught by pcall in a loop.
static void budget(lua_State *L, lua_Debug *ar) {
    (void)L;
    (void)ar;
    static unsigned remaining = 2000;
    if (--remaining == 0) _exit(124);
}

static void init_libraries(lua_State *L) {
    static const luaL_Reg libraries[] = {
        {LUA_GNAME, luaopen_base}, {LUA_TABLIBNAME, luaopen_table},
        {LUA_STRLIBNAME, luaopen_string}, {LUA_MATHLIBNAME, luaopen_math},
        {LUA_UTF8LIBNAME, luaopen_utf8}, {NULL, NULL}
    };
    for (const luaL_Reg *lib = libraries; lib->name; ++lib) {
        luaL_requiref(L, lib->name, lib->func, 1);
        lua_pop(L, 1);
    }
    const char *removed[] = {"load", "dofile", "loadfile", "warn", "collectgarbage", NULL};
    for (unsigned i = 0; removed[i]; ++i) {
        lua_pushnil(L);
        lua_setglobal(L, removed[i]);
    }
    lua_getglobal(L, LUA_STRLIBNAME);
    lua_pushnil(L);
    lua_setfield(L, -2, "dump");
    lua_pop(L, 1);
    lua_register(L, "input", read_input);
    lua_sethook(L, budget, LUA_MASKCOUNT, 1000);
}

int main(int argc, char **argv) {
    if (restrict_tool(1)) return ISOLATION_FAILURE;
    if (argc == 2 && !strcmp(argv[1], TOOL_PROBE)) {
        return fwrite(TOOL_READY, 1, sizeof(TOOL_READY) - 1, stdout) != sizeof(TOOL_READY) - 1;
    }
    if (argc == 2 && !strcmp(argv[1], "-v")) {
        puts(LUA_COPYRIGHT);
        return 0;
    }
    if (argc == 2 && !strcmp(argv[1], "--license")) {
        puts(compat_notices);
        return 0;
    }
    // Include native library functions and finalizers in the wall clock limit.
    const struct itimerval timer = {.it_value.tv_sec = 2};
    if (setitimer(ITIMER_REAL, &timer, NULL) < 0) return 124;
    int first = 1;
    if (argc > 1 && !strcmp(argv[1], "--input")) {
        input_len = read_bounded(3, input);
        close(3);
        if (input_len < 0) return 123;
        ++first;
    }
    if (first >= argc) return 2;
    const char *program;
    int size;
    if (!strcmp(argv[first], "-e") && first + 1 < argc) {
        program = argv[++first];
        size = (int)strlen(program);
    } else if (!strcmp(argv[first], "-")) {
        program = source;
        size = read_bounded(0, source);
    } else {
        return 2;
    }
    if (size < 0 || size > BYTE_LIMIT) return 123;
    lua_State *L = lua_newstate(limited_allocator, NULL);
    if (!L) return 125;
    init_libraries(L);
    lua_createtable(L, argc - first - 1, 1);
    for (int i = first; i < argc; ++i) {
        lua_pushstring(L, i == first ? "lua" : argv[i]);
        lua_rawseti(L, -2, i - first);
    }
    lua_setglobal(L, "arg");
    int rc = luaL_loadbufferx(L, program, size, "=script", "t");
    if (!rc) rc = lua_pcall(L, 0, 0, 0);
    if (rc) {
        const char *error = lua_tostring(L, -1);
        printf("lua: %s\n", error ? error : "script failed");
    }
    lua_close(L);
    return rc ? 1 : 0;
}
