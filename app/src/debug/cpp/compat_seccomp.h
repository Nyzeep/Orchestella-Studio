#pragma once

// Installed executables require these checks. No permissive mode.
int restrict_broker(void);
int restrict_interpreter(void);
int restrict_tool(int lua);
int restrict_app(void);
int restrict_elf_cli(void);
int restrict_wayland_client(void);
int check_broker(void);
int check_worker(void);
#define ISOLATION_FAILURE 122
#define TOOL_PROBE "--check-restrictions"
#define TOOL_READY "restricted-v1\n"
