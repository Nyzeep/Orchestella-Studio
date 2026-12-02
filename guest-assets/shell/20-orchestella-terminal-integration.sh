#!/bin/bash
# Bash-only semantic markers for the guest's real prompt and submitted commands.
# No Android input is mirrored. Only a newly added Bash history entry may be annotated;
# HISTCONTROL/HISTIGNORE exclusions and silent password reads remain excluded.
#
# W03-01 contract:
#   * OSC 133;A / 133;B wrap the real prompt so a command block has a left rail.
#   * OSC 133;C;cmd=<base64> (or a bare 133;C boundary) is emitted from PS0.
#   * OSC 133;D;<status> closes the block before the next prompt.
#   * OSC 133;B;orchestella=prompt keeps every existing readiness probe working.
#   * OSC 133;O;orchestella=systemd-ready fires once, only when the native-unit
#     marker exists, and never repeats.
# The hook appends to whatever PROMPT_COMMAND shape the distribution shipped
# (Bash 5.1+ array or legacy string) instead of replacing it, so a Fedora/Arch
# OSC 3008 title hook keeps running.
[ -n "${BASH_VERSION:-}" ] || return 0
case "$-" in *i*) ;; *) return 0 ;; esac
case "${TERM:-}" in dumb|'') return 0 ;; esac

__orchestella_terminal_before_prompt() {
    local result=$?
    printf '\033]133;D;%s\007' "$result"
    __orchestella_terminal_history_index=$HISTCMD
    return "$result"
}

__orchestella_terminal_after_prompt() {
    local result=$?
    local begin='\[\e]133;A;orchestella=1\a\]'
    local end='\[\e]133;B\a\]'
    # Native-systemd UML publishes /run/orchestella/systemd-ready from the
    # readiness oneshot unit. Emit the legacy probe once per shell.
    if [ "${__orchestella_terminal_systemd_announced:-0}" != 1 ] \
            && [ -r /run/orchestella/systemd-ready ]; then
        __orchestella_terminal_systemd_announced=1
        printf '\033]133;O;orchestella=systemd-ready\007'
    fi
    printf '\033]133;B;orchestella=prompt\007'
    # Existing prompt hooks (including Starship) run first. Remove only our own wrappers
    # so a static PS1 and repeated environment sourcing never accumulate markers.
    PS1="${PS1#"$begin"}"
    PS1="${PS1%"$end"}"
    PS1="$begin$PS1$end"
    local continuation_begin='\[\e]133;B;continuation=1\a\]'
    local continuation_end='\[\e]133;B;continuation=2\a\]'
    # Capture set-ness before stripping. ${PS2-} rather than ${PS2} because a guest login shell
    # may run under `set -u`, where expanding an unset PS2 is fatal on every prompt.
    local ps2_was_set=${PS2+x}
    local ps2_current=${PS2-}
    ps2_current="${ps2_current#"$continuation_begin"}"
    ps2_current="${ps2_current%"$continuation_end"}"
    # Only an unset PS2 falls back to '> '; explicit PS2="" and custom text survive
    # the re-wrap unchanged, and re-sourcing strips our own markers first (idempotent).
    if [ -z "$ps2_was_set" ]; then
        PS2='> '
    else
        PS2=$ps2_current
    fi
    PS2="$continuation_begin$PS2$continuation_end"
    return "$result"
}

__orchestella_terminal_before_command() {
    local entry command_text encoded HISTTIMEFORMAT='' LC_ALL=C
    # PS0 expands before execution. Unlike fc -ln -1, history 1 identifies THIS entry.
    # A command omitted by ignorespace/HISTIGNORE does not advance HISTCMD.
    if [[ $HISTCMD -gt ${__orchestella_terminal_history_index:-$HISTCMD} ]] \
            && [[ -o history ]] && command -v base64 >/dev/null 2>&1; then
        entry="$(builtin history 1)"
        if [[ $entry =~ ^[[:space:]]*[0-9]+[[:space:]]+(.*)$ ]]; then
            command_text=${BASH_REMATCH[1]}
            if [[ ${#command_text} -le 8192 ]]; then
                encoded="$(printf '%s' "$command_text" | base64 | tr -d '\r\n')"
                printf '\033]133;C;cmd=%s\007' "$encoded"
                return 0
            fi
        fi
    fi
    # Boundary only: do not archive an ignored/private command or stale history entry.
    printf '\033]133;C\007'
}

if [[ ${PS0:-} != *'__orchestella_terminal_before_command'* ]]; then
    PS0='$(__orchestella_terminal_before_command)'"${PS0:-}"
fi
if [[ ${PROMPT_COMMAND[*]:-} != *'__orchestella_terminal_before_prompt'* ]]; then
    if [[ $(declare -p PROMPT_COMMAND 2>/dev/null) == 'declare -a '* ]]; then
        # Bash 5.1+ array form: keep every existing hook and bracket it.
        PROMPT_COMMAND=(__orchestella_terminal_before_prompt ${PROMPT_COMMAND[@]+"${PROMPT_COMMAND[@]}"} __orchestella_terminal_after_prompt)
    else
        # Legacy string form: the same bracket, semicolon separated.
        PROMPT_COMMAND="__orchestella_terminal_before_prompt${PROMPT_COMMAND:+; $PROMPT_COMMAND}; __orchestella_terminal_after_prompt"
    fi
fi
