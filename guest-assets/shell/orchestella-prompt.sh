#!/bin/sh
# Orchestella modern single-line theme-aware shell prompt.
#
# Design contract (W03-08 hybrid):
#   <user>@<host>:<path> [(branch)] [✗ <status>]#   (root: bold magenta '#')
#   <user>@<host>:<path> [(branch)] [✗ <status>]$   (user: bold green '$')
#   - user@host uses theme cyan (36m), path uses theme blue (34m),
#     git branch uses theme yellow (33m), non-zero exit uses theme red (31m).
#   - Deep/long paths (> 24 chars, >= 3 segments) fold middle segments with
#     U+2026 (…) to preserve horizontal input space on narrow mobile screens.
#   - Semantic command spacing, submitted command highlight and the 2dp accent
#     rail come from OSC 133 in 20-orchestella-terminal-integration.sh.
#
# Glyph choice is font-verified: the bundled JetBrains Mono NL ships U+2717 (✗)
# and U+2026 (…) in both regular and bold weights (NOT U+2718 ✘).
#
# Runtime compatibility: POSIX sh, BusyBox ash, Debian dash and GNU bash. The
# renderer below never forks an external binary: directory, path folding, branch
# and root detection use shell builtins only, and BASH mode renders through a
# single command substitution.
#
# Opt out: export ORCHESTELLA_PROMPT_DISABLE=1 before the first prompt (for
# example in ~/.bashrc) and this file leaves PS1/PROMPT_COMMAND untouched. An
# external prompt framework that announces itself (STARSHIP_SHELL, POSH_SHELL, a
# starship/_omp_ PROMPT_COMMAND entry) is honoured the same way. The OSC 133
# integration in 20-orchestella-terminal-integration.sh keeps working either way.

# Accepts 1/yes/true/on in any case; anything else means "enabled".
__orchestella_prompt_disabled() {
    case "${ORCHESTELLA_PROMPT_DISABLE:-0}" in
        1|[Yy]|[Yy][Ee][Ss]|[Tt][Rr][Uu][Ee]|[Oo][Nn]) return 0 ;;
    esac
    return 1
}

# True when an external prompt framework already owns PS1. Starship and Oh My
# Posh both announce themselves; respecting that is cheaper and safer than
# guessing from the shape of PS1, which our own OSC wrapper also mutates.
__orchestella_prompt_external_owner() {
    [ -n "${STARSHIP_SHELL:-}" ] && return 0
    [ -n "${POSH_SHELL:-}" ] && return 0
    if [ -n "${BASH_VERSION:-}" ]; then
        _or_pc=''
        # Evaluated dynamically so POSIX sh / BusyBox ash / dash never parse Bash array syntax.
        eval '_or_pc="${PROMPT_COMMAND[*]:-}"'
        case "$_or_pc" in
            *starship*|*_omp_*) return 0 ;;
        esac
    fi
    return 1
}

# Sets __orchestella_prompt_dir_value to the display path: ~ for $HOME,
# ~/sub/dir below it, the absolute path everywhere else. Paths longer than 24
# characters with 3+ segments fold middle components to ~/…/parent/leaf (or
# ~/…/leaf when parent+leaf still exceeds 24 characters) using POSIX builtins.
__orchestella_prompt_dir() {
    _or_cwd=${PWD:-}
    if [ -z "$_or_cwd" ]; then
        _or_cwd=$(pwd 2>/dev/null)
    fi
    if [ -z "$_or_cwd" ]; then
        __orchestella_prompt_dir_value='?'
        return 0
    fi
    _or_path=$_or_cwd
    if [ -n "${HOME:-}" ]; then
        if [ "$_or_cwd" = "$HOME" ]; then
            __orchestella_prompt_dir_value='~'
            return 0
        fi
        case "$_or_cwd" in
            "$HOME"/*)
                _or_path="~${_or_cwd#"$HOME"}"
                ;;
        esac
    fi
    if [ "${#_or_path}" -gt 24 ]; then
        _or_prefix=''
        _or_rest=''
        # shellcheck disable=SC2088
        case "$_or_path" in
            '~/'*)
                _or_prefix='~'
                _or_rest=${_or_path#'~/'}
                ;;
            '/'*)
                _or_prefix=''
                _or_rest=${_or_path#'/'}
                ;;
        esac
        if [ -n "$_or_rest" ]; then
            _or_leaf=${_or_rest##*/}
            _or_head=${_or_rest%/*}
            if [ "$_or_head" != "$_or_rest" ]; then
                case "$_or_head" in
                    */*)
                        _or_parent=${_or_head##*/}
                        _or_folded="${_or_prefix}/…/${_or_parent}/${_or_leaf}"
                        if [ "${#_or_folded}" -gt 24 ]; then
                            _or_folded="${_or_prefix}/…/${_or_leaf}"
                        fi
                        if [ "${#_or_folded}" -lt "${#_or_path}" ]; then
                            _or_path=$_or_folded
                        fi
                        ;;
                esac
            fi
        fi
    fi
    __orchestella_prompt_dir_value=$_or_path
}

# Sets __orchestella_prompt_branch_value by reading .git/HEAD directly. A
# worktree's ".git" file indirection is followed without running git(1).
__orchestella_prompt_branch() {
    __orchestella_prompt_branch_value=''
    _or_walk=${PWD:-}
    _or_git=''
    while [ -n "$_or_walk" ]; do
        if [ -e "$_or_walk/.git" ]; then
            if [ -d "$_or_walk/.git" ]; then
                _or_git="$_or_walk/.git"
            else
                _or_head=''
                IFS= read -r _or_head < "$_or_walk/.git" 2>/dev/null || _or_head=''
                case "$_or_head" in
                    'gitdir: '*)
                        _or_dest=${_or_head#gitdir: }
                        case "$_or_dest" in
                            /*) _or_git=$_or_dest ;;
                            *) _or_git="$_or_walk/$_or_dest" ;;
                        esac
                        ;;
                esac
            fi
            break
        fi
        _or_up=${_or_walk%/*}
        [ "$_or_up" = "$_or_walk" ] && break
        _or_walk=$_or_up
    done
    [ -n "$_or_git" ] || return 0
    [ -f "$_or_git/HEAD" ] || return 0

    _or_ref=''
    IFS= read -r _or_ref < "$_or_git/HEAD" 2>/dev/null || return 0
    case "$_or_ref" in
        'ref: refs/heads/'*) __orchestella_prompt_branch_value=${_or_ref#ref: refs/heads/} ;;
        'ref: refs/'*) __orchestella_prompt_branch_value=${_or_ref#ref: refs/} ;;
        '') ;;
        *)
            # Detached HEAD: keep the 7-character short hash. The nested
            # expansion takes the first seven characters without forking.
            if [ "${#_or_ref}" -ge 7 ]; then
                __orchestella_prompt_branch_value=${_or_ref%"${_or_ref#???????}"}
            else
                __orchestella_prompt_branch_value=$_or_ref
            fi
            ;;
    esac
}

# True for uid 0. EUID is a bash builtin variable, so bash never forks; ash and
# dash fall back to USER, then to a single id(1) call when USER is unset.
__orchestella_prompt_is_root() {
    if [ -n "${EUID:-}" ]; then
        [ "$EUID" = "0" ] && return 0
        return 1
    fi
    case "${USER:-${LOGNAME:-}}" in
        root) return 0 ;;
        '') ;;
        *) return 1 ;;
    esac
    if command -v id >/dev/null 2>&1; then
        [ "$(id -u 2>/dev/null || printf 1)" = "0" ] && return 0
    fi
    return 1
}

# Escapes literal \, $, `, and " for Bash PS1 so shopt -s promptvars never
# expands command substitutions or prompt backslash escapes inside user/host/dir/branch.
# Evaluated dynamically so POSIX sh / BusyBox ash / dash never parse Bash substitutions.
__orchestella_escape_ps1() {
    __orchestella_escape_ps1_value=$1
    eval '
        _or_val=$1
        if shopt -q promptvars 2>/dev/null; then
            _or_val=${_or_val//\\/\\\\\\\\}
            _or_val=${_or_val//\$/\\\\\$}
            _or_val=${_or_val//\`/\\\\\`}
            _or_val=${_or_val//\"/\\\\\"}
        else
            _or_val=${_or_val//\\/\\\\}
        fi
        __orchestella_escape_ps1_value=$_or_val
    '
}

# Escapes literal backslashes for BusyBox ash parse_and_put_prompt(), which
# interprets \u, \w, \[, \], etc. after $(...) expansion inside PS1.
__orchestella_escape_ash_bs() {
    _or_rem=$1
    _or_out=''
    _or_bs='\'
    while :; do
        case "$_or_rem" in
            *"$_or_bs"*)
                _or_head=${_or_rem%%"$_or_bs"*}
                _or_out="${_or_out}${_or_head}${_or_bs}${_or_bs}"
                _or_rem=${_or_rem#*"$_or_bs"}
                ;;
            *)
                __orchestella_escape_ash_bs_value="${_or_out}${_or_rem}"
                return 0
                ;;
        esac
    done
}

# Prints the single-line theme-aware prompt. $1 is the previous exit status,
# $2 is "bash" for Bash PS1, "ash" for BusyBox ash PS1 (brackets non-printing
# escapes with \[ \] so lineedit measures exact visible width), or "sh" for
# plain POSIX terminal output.
__orchestella_build_prompt() {
    _or_status=${1:-0}
    _or_mode=${2:-sh}

    case "$_or_status" in
        ''|*[!0-9]*) _or_status=0 ;;
    esac

    __orchestella_prompt_dir
    __orchestella_prompt_branch

    _or_user=${USER:-${LOGNAME:-}}
    if [ -z "$_or_user" ] && command -v id >/dev/null 2>&1; then
        _or_user=$(id -un 2>/dev/null)
    fi
    # BusyBox ash sets HOSTNAME; bash sets it too. Only a stricter POSIX shell
    # falls back to the hostname(1) call below.
    # shellcheck disable=SC3028
    _or_host=${HOSTNAME:-}
    if [ -z "$_or_host" ] && command -v hostname >/dev/null 2>&1; then
        _or_host=$(hostname 2>/dev/null)
    fi

    _or_is_root=0
    if __orchestella_prompt_is_root; then
        _or_is_root=1
    fi

    _or_has_meta=0
    if [ -n "$__orchestella_prompt_branch_value" ] || [ "$_or_status" != 0 ]; then
        _or_has_meta=1
    fi

    if [ "$_or_mode" = bash ]; then
        # PS1 needs literal escape bytes inside \[ \] so bash can measure the
        # visible width. printf -v is a builtin, so this stays fork-free.
        # shellcheck disable=SC3045
        printf -v _or_esc '\033'
        __orchestella_escape_ps1 "$_or_user"
        _or_ps1_user=$__orchestella_escape_ps1_value
        __orchestella_escape_ps1 "$_or_host"
        _or_ps1_host=$__orchestella_escape_ps1_value
        __orchestella_escape_ps1 "$__orchestella_prompt_dir_value"
        _or_ps1_dir=$__orchestella_escape_ps1_value
        __orchestella_escape_ps1 "$__orchestella_prompt_branch_value"
        _or_ps1_branch=$__orchestella_escape_ps1_value
        if [ -n "$_or_user" ] && [ -n "$_or_host" ]; then
            _or_line="\[${_or_esc}[36m\]${_or_ps1_user}@${_or_ps1_host}\[${_or_esc}[0m\]:\[${_or_esc}[34m\]${_or_ps1_dir}\[${_or_esc}[0m\]"
        else
            _or_line="\[${_or_esc}[34m\]${_or_ps1_dir}\[${_or_esc}[0m\]"
        fi
        if [ -n "$__orchestella_prompt_branch_value" ]; then
            _or_line="$_or_line \[${_or_esc}[33m\](${_or_ps1_branch})\[${_or_esc}[0m\]"
        fi
        if [ "$_or_status" != 0 ]; then
            _or_line="$_or_line \[${_or_esc}[31m\]✗ $_or_status\[${_or_esc}[0m\]"
        fi
        if [ "$_or_has_meta" -eq 1 ]; then
            _or_line="$_or_line "
        fi
        if [ "$_or_is_root" -eq 1 ]; then
            printf '%s\[%s[1;35m\]#\[%s[0m\] ' "$_or_line" "$_or_esc" "$_or_esc"
        else
            printf '%s\[%s[1;32m\]$\[%s[0m\] ' "$_or_line" "$_or_esc" "$_or_esc"
        fi
    elif [ "$_or_mode" = ash ]; then
        # BusyBox ash (ENABLE_FEATURE_EDITING_FANCY_PROMPT) parses \[ \] after
        # $(...) expansion to exclude ANSI/OSC escape bytes from prompt width.
        __orchestella_escape_ash_bs "$_or_user"
        _or_ash_user=$__orchestella_escape_ash_bs_value
        __orchestella_escape_ash_bs "$_or_host"
        _or_ash_host=$__orchestella_escape_ash_bs_value
        __orchestella_escape_ash_bs "$__orchestella_prompt_dir_value"
        _or_ash_dir=$__orchestella_escape_ash_bs_value
        __orchestella_escape_ash_bs "$__orchestella_prompt_branch_value"
        _or_ash_branch=$__orchestella_escape_ash_bs_value
        if [ -n "$_or_user" ] && [ -n "$_or_host" ]; then
            printf '\\[\033[36m\\]%s@%s\\[\033[0m\\]:\\[\033[34m\\]%s\\[\033[0m\\]' "$_or_ash_user" "$_or_ash_host" "$_or_ash_dir"
        else
            printf '\\[\033[34m\\]%s\\[\033[0m\\]' "$_or_ash_dir"
        fi
        if [ -n "$__orchestella_prompt_branch_value" ]; then
            printf ' \\[\033[33m\\](%s)\\[\033[0m\\]' "$_or_ash_branch"
        fi
        if [ "$_or_status" != 0 ]; then
            printf ' \\[\033[31m\\]✗ %s\\[\033[0m\\]' "$_or_status"
        fi
        if [ "$_or_has_meta" -eq 1 ]; then
            printf ' '
        fi
        if [ "$_or_is_root" -eq 1 ]; then
            printf '\\[\033[1;35m\\]#\\[\033[0m\\] '
        else
            printf '\\[\033[1;32m\\]$\\[\033[0m\\] '
        fi
        if [ -n "${TERM:-}" ] && [ "$TERM" != "dumb" ]; then
            printf '\\[\033]133;B;orchestella=prompt\007\\]'
        fi
    else
        # POSIX sh prints the prompt itself, so the escapes go straight into
        # printf's format and no colour variable is needed.
        if [ -n "$_or_user" ] && [ -n "$_or_host" ]; then
            printf '\033[36m%s@%s\033[0m:\033[34m%s\033[0m' "$_or_user" "$_or_host" "$__orchestella_prompt_dir_value"
        else
            printf '\033[34m%s\033[0m' "$__orchestella_prompt_dir_value"
        fi
        if [ -n "$__orchestella_prompt_branch_value" ]; then
            printf ' \033[33m(%s)\033[0m' "$__orchestella_prompt_branch_value"
        fi
        if [ "$_or_status" != 0 ]; then
            printf ' \033[31m✗ %s\033[0m' "$_or_status"
        fi
        if [ "$_or_has_meta" -eq 1 ]; then
            printf ' '
        fi
        if [ "$_or_is_root" -eq 1 ]; then
            printf '\033[1;35m#\033[0m '
        else
            printf '\033[1;32m$\033[0m '
        fi
        # Only the POSIX/BusyBox path emits the readiness probe inline: this
        # shell has no PROMPT_COMMAND, and 133;B without a matching 133;A is
        # what the Alpine transcript consumes.
        if [ -n "${TERM:-}" ] && [ "$TERM" != "dumb" ]; then
            printf '\033]133;B;orchestella=prompt\007'
        fi
    fi
}

if __orchestella_prompt_disabled || __orchestella_prompt_external_owner; then
    : # Nothing to install; OSC 133 wrapping still comes from the terminal hook.
elif [ -n "${BASH_VERSION:-}" ]; then
    # Capture $? first, render, then return the same status so a later
    # PROMPT_COMMAND entry (distribution title hook, OSC 3008) still sees it.
    __orchestella_prompt_render() {
        _or_last_status=$?
        if ! __orchestella_prompt_disabled && ! __orchestella_prompt_external_owner; then
            PS1="$(__orchestella_build_prompt "$_or_last_status" bash)"
        fi
        return "$_or_last_status"
    }
    # Prepend without ever replacing an existing scalar or array PROMPT_COMMAND.
    # Evaluated dynamically so POSIX sh / BusyBox ash / dash never parse Bash array syntax.
    eval '
        case "${PROMPT_COMMAND[*]:-}" in
            *__orchestella_prompt_render*) ;;
            *)
                if [[ $(declare -p PROMPT_COMMAND 2>/dev/null) == "declare -a "* ]]; then
                    PROMPT_COMMAND=(__orchestella_prompt_render ${PROMPT_COMMAND[@]+"${PROMPT_COMMAND[@]}"})
                else
                    PROMPT_COMMAND="__orchestella_prompt_render${PROMPT_COMMAND:+; $PROMPT_COMMAND}"
                fi
                ;;
        esac
    '
    PS1="$(__orchestella_build_prompt 0 bash)"
else
    # PS1 intentionally holds an unevaluated command substitution, re-evaluated
    # on every prompt draw (POSIX sh has no PROMPT_COMMAND). Detect BusyBox ash
    # once at source time so its fancy-prompt parser excludes ANSI/OSC width.
    _or_sh_mode='sh'
    if [ -r /proc/$$/exe ] && command -v readlink >/dev/null 2>&1; then
        case "$(readlink /proc/$$/exe 2>/dev/null || :)" in
            *busybox*) _or_sh_mode='ash' ;;
        esac
    fi
    if [ "$_or_sh_mode" = 'sh' ]; then
        case "${0##*/}" in
            ash|-ash|busybox) _or_sh_mode='ash' ;;
        esac
    fi
    if [ "$_or_sh_mode" = 'ash' ]; then
        # shellcheck disable=SC2089
        PS1='$(__orchestella_build_prompt "$?" ash)'
    else
        # shellcheck disable=SC2089
        PS1='$(__orchestella_build_prompt "$?" sh)'
    fi
fi
# shellcheck disable=SC2090
export PS1

# Public compatibility alias from the DroidLayer rename. User dotfiles that still call it in
# their own PS1 keep working; nothing inside Orchestella calls it.
__droidlayer_build_prompt() { __orchestella_build_prompt "$@"; }
