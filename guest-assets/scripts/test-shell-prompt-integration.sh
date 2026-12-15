#!/usr/bin/env bash
# W03-01 real-shell verification for the authoritative prompt + OSC 133 hook.
#
# Runs the actual scripts through `bash --norc --noprofile -i` and `sh`, instead of
# grepping their text, so the checks cover the behaviour the guest depends on:
#   * PROMPT_COMMAND array/string coexistence with a distribution hook (OSC 3008 shape)
#   * re-sourcing idempotency
#   * PS2 set / empty / custom / unset handling (the W1-01 double '>' defect)
#   * $? propagation through the hook chain
#   * ORCHESTELLA_PROMPT_DISABLE=1 leaving PS1 alone
#   * POSIX mode emitting 133;B;orchestella=prompt and never 133;A
#
# Usage: guest-assets/scripts/test-shell-prompt-integration.sh
# Exit:  0 on success, 1 with a per-case failure list otherwise.

set -u

SHELL_DIR=$(cd "$(dirname "$0")/../shell" && pwd)
BASH_BIN=${BASH_BIN:-bash}
SH_BIN=${SH_BIN:-sh}
WORK=$(mktemp -d 2>/dev/null || mktemp -d -t orchshell)
trap 'rm -rf "$WORK" 2>/dev/null || :' EXIT

failures=0
passes=0

check() {
    # check <description> <haystack-file> <needle>
    if grep -Fq -- "$3" "$2"; then
        passes=$((passes + 1))
    else
        failures=$((failures + 1))
        printf 'FAIL: %s\n      missing: %s\n' "$1" "$3" >&2
    fi
}

reject() {
    # reject <description> <haystack-file> <needle>
    if grep -Fq -- "$3" "$2"; then
        failures=$((failures + 1))
        printf 'FAIL: %s\n      unexpected: %s\n' "$1" "$3" >&2
    else
        passes=$((passes + 1))
    fi
}

check_regex() {
    # check_regex <description> <haystack-file> <ere>
    if grep -Eq -- "$3" "$2"; then
        passes=$((passes + 1))
    else
        failures=$((failures + 1))
        printf 'FAIL: %s\n      no line matches: %s\n' "$1" "$3" >&2
    fi
}

reject_regex() {
    # reject_regex <description> <haystack-file> <ere>
    if grep -Eq -- "$3" "$2"; then
        failures=$((failures + 1))
        printf 'FAIL: %s\n      unexpected line matches: %s\n' "$1" "$3" >&2
    else
        passes=$((passes + 1))
    fi
}

# ---------------------------------------------------------------- bash (array)
# The guest tooling tests run from a Gradle project, sometimes without a
# readable repository HEAD. Supply the exact ref the renderer reads instead of
# relying on the checkout's metadata or a host Git executable.
mkdir -p "$WORK/branch-fixture/.git" || exit 1
printf '%s\n' 'ref: refs/heads/prompt-fixture' > "$WORK/branch-fixture/.git/HEAD" || exit 1
cat > "$WORK/array.sh" <<'SCRIPT'
export TERM=xterm-256color
PS2='> '
__systemd_osc_3008() { :; }
PROMPT_COMMAND=(__systemd_osc_3008)
. "$SHELL_DIR/orchestella-prompt.sh"
. "$SHELL_DIR/20-orchestella-terminal-integration.sh"
echo "MARK order:$(declare -p PROMPT_COMMAND)"
( exit 42 )
__orchestella_terminal_before_prompt
echo "MARK d_rc=$?"
__orchestella_prompt_render
echo "MARK ps1:$(printf '%s' "$PS1")"
__orchestella_terminal_after_prompt
echo "MARK after:$(printf '%s' "$PS1")"
echo "MARK ps2:$(printf '%s' "$PS2")"
# Re-source twice: nothing may accumulate.
. "$SHELL_DIR/orchestella-prompt.sh"
. "$SHELL_DIR/20-orchestella-terminal-integration.sh"
. "$SHELL_DIR/orchestella-prompt.sh"
. "$SHELL_DIR/20-orchestella-terminal-integration.sh"
echo "MARK again:$(declare -p PROMPT_COMMAND)"
echo "MARK ps2again:$(printf '%s' "$PS2")"
echo "MARK ps1again:$(printf '%s' "$PS1")"
SCRIPT

(
    cd "$WORK/branch-fixture" || exit 1
    SHELL_DIR=$SHELL_DIR "$BASH_BIN" --norc --noprofile -i < "$WORK/array.sh" > "$WORK/array.out" 2>&1
) || exit 1
sed -e 's/\x1b/<ESC>/g' "$WORK/array.out" > "$WORK/array.flat"

check "array PROMPT_COMMAND keeps the distribution hook" "$WORK/array.flat" '__systemd_osc_3008'
check "lifecycle hook is first" "$WORK/array.flat" '[0]="__orchestella_terminal_before_prompt"'
check "prompt renderer follows it" "$WORK/array.flat" '[1]="__orchestella_prompt_render"'
check "after-prompt hook is last" "$WORK/array.flat" '[3]="__orchestella_terminal_after_prompt"'
check "133;D carries the real status" "$WORK/array.flat" '133;D;42'
check "d_rc preserves the status" "$WORK/array.flat" 'd_rc=42'
check "single-line prompt keeps user@host in cyan" "$WORK/array.flat" '<ESC>[36m'
check "single-line prompt keeps path in theme blue" "$WORK/array.flat" '<ESC>[34m'
check "prompt keeps git branch in yellow" "$WORK/array.flat" '<ESC>[33m\](prompt-fixture)'
check "non-zero status renders the ✗ marker with the code" "$WORK/array.flat" '<ESC>[31m✗ 42<ESC>[0m'
check_regex "single-line prompt renders bold green $ or bold magenta #" "$WORK/array.flat" '<ESC>\[1;3[25]m\\\][#$]\\\[<ESC>\[0m\\\] '
reject "single-line prompt never renders retired newline arrow" "$WORK/array.flat" '❯'
check "PS1 is wrapped by 133;A" "$WORK/array.flat" '133;A;orchestella=1'
check "PS1 is closed by 133;B" "$WORK/array.flat" '133;B'
check "readiness probe is emitted" "$WORK/array.flat" '133;B;orchestella=prompt'
check "PS2 keeps the continuation markers" "$WORK/array.flat" '133;B;continuation=1'
check "PS2 keeps the default > prompt" "$WORK/array.flat" '> '
reject "re-sourcing does not duplicate the lifecycle hook" "$WORK/array.flat" '[4]='
check "re-sourced PS2 is unchanged" "$WORK/array.flat" 'ps2again:\[\e]133;B;continuation=1\a\]> \[\e]133;B;continuation=2\a\]'
# The bash path must not duplicate the POSIX renderer's inline readiness probe.
reject_regex "bash PS1 does not embed the readiness probe" "$WORK/array.flat" '^MARK ps1:.*orchestella=prompt'
reject "the hook never writes an error line" "$WORK/array.flat" 'unbound variable'

# --------------------------------------------------------- PS2 edge casistics
cat > "$WORK/ps2.sh" <<'SCRIPT'
export TERM=xterm-256color
. "$SHELL_DIR/20-orchestella-terminal-integration.sh"
PS2='.. '
__orchestella_terminal_after_prompt > /dev/null
echo "MARK custom:$(printf '%s' "$PS2")"
PS2=''
__orchestella_terminal_after_prompt > /dev/null
echo "MARK empty:$(printf '%s' "$PS2")"
unset PS2
__orchestella_terminal_after_prompt > /dev/null
echo "MARK unset:$(printf '%s' "$PS2")"
SCRIPT
SHELL_DIR=$SHELL_DIR "$BASH_BIN" --norc --noprofile -i < "$WORK/ps2.sh" > "$WORK/ps2.out" 2>&1
sed -e 's/\x1b/<ESC>/g' "$WORK/ps2.out" > "$WORK/ps2.flat"

check "custom PS2 text survives the wrap" "$WORK/ps2.flat" 'custom:\[\e]133;B;continuation=1\a\].. \[\e]133;B;continuation=2\a\]'
check "explicit empty PS2 stays empty (no injected >)" "$WORK/ps2.flat" 'empty:\[\e]133;B;continuation=1\a\]\[\e]133;B;continuation=2\a\]'
check "unset PS2 regains the > fallback" "$WORK/ps2.flat" 'unset:\[\e]133;B;continuation=1\a\]> \[\e]133;B;continuation=2\a\]'

# ------------------------------------------------------- nounset-safe PS2 hook
cat > "$WORK/nounset.sh" <<'SCRIPT'
set -u
export TERM=xterm-256color
. "$SHELL_DIR/20-orchestella-terminal-integration.sh"
__orchestella_terminal_before_prompt
__orchestella_terminal_after_prompt
echo "MARK nounset:ok"
echo "MARK nounset-ps2:$(printf '%s' "$PS2")"
SCRIPT
SHELL_DIR=$SHELL_DIR "$BASH_BIN" --norc --noprofile -i < "$WORK/nounset.sh" > "$WORK/nounset.out" 2>&1
sed -e 's/\x1b/<ESC>/g' "$WORK/nounset.out" > "$WORK/nounset.flat"

check "the hook survives set -u" "$WORK/nounset.flat" 'nounset:ok'
reject "no unbound-variable noise under set -u" "$WORK/nounset.flat" 'unbound variable'
check "PS2 is still wrapped under set -u" "$WORK/nounset.flat" 'nounset-ps2:\[\e]133;B;continuation=1\a\]> '

# --------------------------------------------------------------- disable flag
cat > "$WORK/disable.sh" <<'SCRIPT'
export TERM=xterm-256color
PS1='unchanged> '
PROMPT_COMMAND=(__systemd_osc_3008)
__systemd_osc_3008() { :; }
ORCHESTELLA_PROMPT_DISABLE=1
export ORCHESTELLA_PROMPT_DISABLE
. "$SHELL_DIR/orchestella-prompt.sh"
. "$SHELL_DIR/20-orchestella-terminal-integration.sh"
# Stop prompt-time wrapping so the assertion below sees the raw PS1 value.
PROMPT_COMMAND=()
echo "MARK ps1:$PS1"
__orchestella_terminal_after_prompt
echo "MARK after:$PS1"
SCRIPT
SHELL_DIR=$SHELL_DIR "$BASH_BIN" --norc --noprofile -i < "$WORK/disable.sh" > "$WORK/disable.out" 2>&1
sed -e 's/\x1b/<ESC>/g' "$WORK/disable.out" > "$WORK/disable.flat"

check "disable flag keeps the user PS1 text" "$WORK/disable.flat" 'unchanged> '
reject "disable flag never injects the Orchestella colored sigil" "$WORK/disable.flat" '[1;32m$'
check "disable flag still keeps the OSC 133 wrapper" "$WORK/disable.flat" '133;A;orchestella=1'
check "disable flag still emits the readiness probe" "$WORK/disable.flat" '133;B;orchestella=prompt'

# --------------------------------------------------- external prompt framework
cat > "$WORK/foreign.sh" <<'SCRIPT'
export TERM=xterm-256color
STARSHIP_SHELL=bash
PS1='starship> '
. "$SHELL_DIR/orchestella-prompt.sh"
echo "MARK ps1:$PS1"
echo "MARK pc:${PROMPT_COMMAND[*]:-none}"
SCRIPT
SHELL_DIR=$SHELL_DIR "$BASH_BIN" --norc --noprofile -i < "$WORK/foreign.sh" > "$WORK/foreign.out" 2>&1
sed -e 's/\x1b/<ESC>/g' "$WORK/foreign.out" > "$WORK/foreign.flat"

check "an external prompt framework keeps its PS1" "$WORK/foreign.flat" 'ps1:starship> '
reject "an external prompt framework is not replaced by Orchestella colors" "$WORK/foreign.flat" 'starship> .*<ESC>\[1;32m'
check "an external prompt framework gets no prompt hook" "$WORK/foreign.flat" 'pc:none'

# ----------------------------------------- ~/.bashrc-order late opt-out & promptvars safety
cat > "$WORK/late_optout.sh" <<'SCRIPT'
export TERM=xterm-256color
. "$SHELL_DIR/orchestella-prompt.sh"
# Simulate ~/.bashrc running AFTER /etc/profile.d already installed __orchestella_prompt_render.
ORCHESTELLA_PROMPT_DISABLE=1
export ORCHESTELLA_PROMPT_DISABLE
PS1='custom-bashrc> '
__orchestella_prompt_render
echo "MARK late_disable_ps1:$PS1"
unset ORCHESTELLA_PROMPT_DISABLE
STARSHIP_SHELL=bash
export STARSHIP_SHELL
PS1='late-starship> '
__orchestella_prompt_render
echo "MARK late_starship_ps1:$PS1"
SCRIPT
SHELL_DIR=$SHELL_DIR "$BASH_BIN" --norc --noprofile "$WORK/late_optout.sh" > "$WORK/late_optout.out" 2>&1
sed -e 's/\x1b/<ESC>/g' "$WORK/late_optout.out" > "$WORK/late_optout.flat"

check "late ~/.bashrc ORCHESTELLA_PROMPT_DISABLE=1 preserves user PS1" "$WORK/late_optout.flat" 'MARK late_disable_ps1:custom-bashrc> '
check "late ~/.bashrc STARSHIP_SHELL preserves external PS1" "$WORK/late_optout.flat" 'MARK late_starship_ps1:late-starship> '

cat > "$WORK/promptvars_safety.sh" <<'SCRIPT'
export TERM=xterm-256color
shopt -s promptvars
. "$SHELL_DIR/orchestella-prompt.sh"
PWN_MARKER="$WORK/pwned-marker"
rm -f "$PWN_MARKER"
EVIL_DIR="$WORK/dir-\$(touch $PWN_MARKER)-\`touch $PWN_MARKER\`-\$HOME-\\w"
mkdir -p "$EVIL_DIR/.git"
printf 'ref: refs/heads/feat/$(touch %s)\n' "$PWN_MARKER" > "$EVIL_DIR/.git/HEAD"
USER=dev HOSTNAME=host HOME=/tmp/none PWD="$EVIL_DIR"
__orchestella_prompt_is_root() { return 1; }
PS1="$(__orchestella_build_prompt 0 bash)"
RENDERED="${PS1@P}"
echo "MARK expanded:$RENDERED"
if [ -e "$PWN_MARKER" ]; then
    echo "MARK pwned:YES"
else
    echo "MARK pwned:NO"
fi
SCRIPT
WORK=$WORK SHELL_DIR=$SHELL_DIR "$BASH_BIN" --norc --noprofile "$WORK/promptvars_safety.sh" > "$WORK/promptvars_safety.out" 2>&1
sed -e 's/\x1b/<ESC>/g' "$WORK/promptvars_safety.out" > "$WORK/promptvars_safety.flat"

check "promptvars never executes command substitution in dir or branch" "$WORK/promptvars_safety.flat" 'MARK pwned:NO'
check "promptvars preserves literal backslash-w and dollar in expanded PS1" "$WORK/promptvars_safety.flat" '$HOME-\w'
check "promptvars preserves literal command substitution text in branch" "$WORK/promptvars_safety.flat" 'feat/$(touch '

# ----------------------------------------------- smart path folding & root/user
cat > "$WORK/folding.sh" <<'SCRIPT'
export TERM=xterm-256color
. "$SHELL_DIR/orchestella-prompt.sh" > /dev/null 2>&1
HOME=/root
PWD=/root
__orchestella_prompt_dir
echo "MARK home:$__orchestella_prompt_dir_value"
PWD=/root/dev/orchestella/runtime/engine-uml
__orchestella_prompt_dir
echo "MARK deep:$__orchestella_prompt_dir_value"
PWD=/root/workspace/very-long-parent-directory/super-long-leaf-name
__orchestella_prompt_dir
echo "MARK superlong:$__orchestella_prompt_dir_value"
PWD=/usr/local/share/doc/manual
__orchestella_prompt_dir
echo "MARK abs:$__orchestella_prompt_dir_value"
PWD=/usr/local/share/doc/orchestella-manual
__orchestella_prompt_dir
echo "MARK abslong:$__orchestella_prompt_dir_value"
SCRIPT
SHELL_DIR=$SHELL_DIR "$BASH_BIN" --norc --noprofile "$WORK/folding.sh" > "$WORK/folding.out" 2>&1
sed -e 's/\x1b/<ESC>/g' "$WORK/folding.out" > "$WORK/folding.flat"

cat > "$WORK/root_posix.sh" <<'SCRIPT'
export TERM=xterm-256color
. "$SHELL_DIR/orchestella-prompt.sh" > /dev/null 2>&1
USER=root HOSTNAME=orchestella HOME=/root PWD=/root
__orchestella_prompt_is_root() { return 0; }
printf 'MARK root_sh:%s\n' "$(__orchestella_build_prompt 0 sh)"
printf 'MARK root_err:%s\n' "$(__orchestella_build_prompt 2 sh)"
printf 'MARK root_bash:%s\n' "$(__orchestella_build_prompt 0 bash)"
USER=dev HOSTNAME=orchestella HOME=/tmp/orchestella-dev PWD=/tmp/orchestella-dev
__orchestella_prompt_is_root() { return 1; }
printf 'MARK user_sh:%s\n' "$(__orchestella_build_prompt 0 sh)"
printf 'MARK user_bash:%s\n' "$(__orchestella_build_prompt 0 bash)"
SCRIPT
SHELL_DIR=$SHELL_DIR "$BASH_BIN" --norc --noprofile "$WORK/root_posix.sh" > "$WORK/root_posix.out" 2>&1
sed -e 's/\x1b/<ESC>/g' "$WORK/root_posix.out" > "$WORK/root_posix.flat"

check "home dir displays as tilde" "$WORK/folding.flat" 'MARK home:~'
check "deep home path folds middle segments" "$WORK/folding.flat" 'MARK deep:~/…/runtime/engine-uml'
check "very long parent+leaf folds to leaf" "$WORK/folding.flat" 'MARK superlong:~/…/super-long-leaf-name'
check "deep absolute path folds middle segments" "$WORK/folding.flat" 'MARK abs:/…/doc/manual'
check "very long absolute path folds to leaf" "$WORK/folding.flat" 'MARK abslong:/…/orchestella-manual'
check "root prompt renders single-line root@orchestella:~# with bold magenta #" "$WORK/root_posix.flat" 'MARK root_sh:<ESC>[36mroot@orchestella<ESC>[0m:<ESC>[34m~<ESC>[0m<ESC>[1;35m#<ESC>[0m '
check "root prompt separates non-zero exit before #" "$WORK/root_posix.flat" '<ESC>[31m✗ 2<ESC>[0m <ESC>[1;35m#<ESC>[0m '
check "root bash prompt wraps escapes in readline brackets" "$WORK/root_posix.flat" 'MARK root_bash:\[<ESC>[36m\]root@orchestella\[<ESC>[0m\]:\[<ESC>[34m\]~\[<ESC>[0m\]\[<ESC>[1;35m\]#\[<ESC>[0m\] '
check "user prompt renders single-line dev@orchestella:~$ with bold green $" "$WORK/root_posix.flat" 'MARK user_sh:<ESC>[36mdev@orchestella<ESC>[0m:<ESC>[34m~<ESC>[0m<ESC>[1;32m$<ESC>[0m '
check "user bash prompt wraps escapes in readline brackets" "$WORK/root_posix.flat" 'MARK user_bash:\[<ESC>[36m\]dev@orchestella\[<ESC>[0m\]:\[<ESC>[34m\]~\[<ESC>[0m\]\[<ESC>[1;32m\]$\[<ESC>[0m\] '

# --------------------------------------------------------------- POSIX branch
cat > "$WORK/posix.sh" <<'SCRIPT'
export TERM=xterm-256color
ORCHESTELLA_PROMPT_DISABLE=0
. "$SHELL_DIR/orchestella-prompt.sh" > /dev/null 2>&1
__orchestella_build_prompt 0 sh
echo
__orchestella_build_prompt 7 sh
echo
TERM=dumb __orchestella_build_prompt 0 sh
echo
SCRIPT
SHELL_DIR=$SHELL_DIR "$BASH_BIN" --norc --noprofile "$WORK/posix.sh" > "$WORK/posix.out" 2>&1
sed -e 's/\x1b/<ESC>/g' "$WORK/posix.out" > "$WORK/posix.flat"

check "POSIX renderer emits the BusyBox readiness probe" "$WORK/posix.flat" '133;B;orchestella=prompt'
reject "POSIX renderer never opens an OSC 133;A block" "$WORK/posix.flat" '133;A'
check "POSIX renderer shows the exit status" "$WORK/posix.flat" '✗ 7'
check "POSIX renderer uses bold sigil" "$WORK/posix.flat" '<ESC>[1;3'
reject "POSIX renderer never uses retired newline arrow" "$WORK/posix.flat" '❯'

# ------------------------------------------------------- BusyBox ash width mode
cat > "$WORK/ash.sh" <<'SCRIPT'
export TERM=xterm-256color
. "$SHELL_DIR/orchestella-prompt.sh" > /dev/null 2>&1
USER=root HOSTNAME=qa-uml-alpine HOME=/root PWD=/root
__orchestella_prompt_is_root() { return 0; }
printf 'MARK ash_root:%s\n' "$(__orchestella_build_prompt 0 ash)"
SCRIPT
SHELL_DIR=$SHELL_DIR "$BASH_BIN" --norc --noprofile "$WORK/ash.sh" > "$WORK/ash.out" 2>&1
sed -e 's/\x1b/<ESC>/g' "$WORK/ash.out" > "$WORK/ash.flat"

check "BusyBox ash wraps SGR escapes in non-printing brackets" "$WORK/ash.flat" 'MARK ash_root:\[<ESC>[36m\]root@qa-uml-alpine\[<ESC>[0m\]:\[<ESC>[34m\]~\[<ESC>[0m\]\[<ESC>[1;35m\]#\[<ESC>[0m\] '
check "BusyBox ash wraps OSC readiness probe in non-printing brackets" "$WORK/ash.flat" '\[<ESC>]133;B;orchestella=prompt'
reject "BusyBox ash never opens an OSC 133;A block" "$WORK/ash.flat" '133;A'

# ---------------------------------------------------------- sh source-ability
cat > "$WORK/sh.sh" <<'SCRIPT'
export TERM=xterm-256color
. "$SHELL_DIR/orchestella-prompt.sh"
if __orchestella_build_prompt 0 sh > /dev/null 2>&1; then
    echo "MARK helper:ok"
else
    echo "MARK helper:fail"
fi
printf 'MARK ps1-set:%s\n' "$(test -n "$PS1" && echo yes || echo no)"
printf 'MARK posix-deferred:%s\n' "$(case "$PS1" in *'__orchestella_build_prompt'*) echo yes ;; *) echo bash-mode ;; esac)"
SCRIPT
if SHELL_DIR="$SHELL_DIR" "$SH_BIN" "$WORK/sh.sh" > "$WORK/sh.out" 2>&1; then
    check "POSIX sh sources the prompt and keeps the renderer" "$WORK/sh.out" 'helper:ok'
    check "POSIX sh installs a PS1" "$WORK/sh.out" 'ps1-set:yes'
else
    failures=$((failures + 1))
    printf 'FAIL: %s could not source orchestella-prompt.sh\n' "$SH_BIN" >&2
    cat "$WORK/sh.out" >&2
fi

# ------------------------------------------------------------------- results
printf '\n%s passed, %s failed\n' "$passes" "$failures"
if [ "$failures" -ne 0 ]; then
    exit 1
fi
echo "SHELL_PROMPT_INTEGRATION_OK"
