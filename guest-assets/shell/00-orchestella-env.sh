#!/bin/sh
# Orchestella UML/QEMU shell environment entry point.
#
# Installed for native-systemd UML distributions as
# /etc/profile.d/00-orchestella-env.sh and for Alpine as the file sourced from
# /etc/orchestella/ashrc.
#
# Load order matters: this file must run BEFORE
# 20-orchestella-terminal-integration.sh, because the prompt hook has to exist
# before the OSC 133 wrapper starts bracketing PS1.
#
# Everything here is POSIX sh / BusyBox ash safe and fork-light: it runs once
# per login shell, and only the colour probe plus the optional proxy relay test
# may fork. It never fails the login shell: every external probe is guarded.

# Ensure system management binary directories are in PATH.
case ":${PATH:-}:" in
    *:/usr/local/sbin:*) ;;
    *) export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin${PATH:+:$PATH}" ;;
esac

# Standardized LS_COLORS palette shared by every Orchestella distribution.
export LS_COLORS="rs=0:di=01;34:ln=01;36:mh=00:pi=40;33:so=01;35:do=01;35:bd=40;33;01:cd=40;33;01:or=40;31;01:mi=00:su=37;41:sg=30;43:ca=30;41:tw=30;42:ow=34;42:st=37;44:ex=01;32:*.tar=01;31:*.tgz=01;31:*.arc=01;31:*.arj=01;31:*.taz=01;31:*.lha=01;31:*.lz4=01;31:*.lzh=01;31:*.lzma=01;31:*.tlz=01;31:*.txz=01;31:*.tzo=01;31:*.t7z=01;31:*.zip=01;33:*.z=01;31:*.dz=01;31:*.gz=01;31:*.lrz=01;31:*.lz=01;31:*.lzo=01;31:*.xz=01;31:*.zst=01;31:*.tzst=01;31:*.bz2=01;31:*.bz=01;31:*.tbz=01;31:*.tbz2=01;31:*.tz=01;31:*.deb=01;31:*.rpm=01;31:*.jar=01;33:*.war=01;33:*.7z=01;33:*.rar=01;33:*.c=00;36:*.h=00;36:*.cpp=00;36:*.hpp=00;36:*.cc=00;36:*.cxx=00;36:*.rs=01;33:*.py=00;33:*.go=00;34:*.java=00;35:*.kt=01;35:*.kts=01;35:*.js=00;32:*.ts=01;32:*.jsx=00;32:*.tsx=01;32:*.sh=01;32:*.bash=01;32:*.json=00;33:*.xml=00;33:*.yaml=00;33:*.yml=00;33:*.toml=00;33:*.md=00;37:*.txt=00;37"
export LSCOLORS="Gxfxcxdxbxegedabagacad"

# Outbound network proxy relay. The probe is skipped entirely when nc is
# absent so a minimal image never pays for a failing fork.
if command -v nc >/dev/null 2>&1 && nc -z -w 1 127.0.0.1 8080 2>/dev/null; then
    export http_proxy="${http_proxy:-http://127.0.0.1:8080}"
    export https_proxy="${https_proxy:-http://127.0.0.1:8080}"
    export HTTP_PROXY="${HTTP_PROXY:-http://127.0.0.1:8080}"
    export HTTPS_PROXY="${HTTPS_PROXY:-http://127.0.0.1:8080}"
    export all_proxy="${all_proxy:-socks5://127.0.0.1:1080}"
    export ALL_PROXY="${ALL_PROXY:-socks5://127.0.0.1:1080}"
fi

# High-frequency aliases. aliases.sh probes ls(1) colour support itself, so a
# BusyBox image compiled without FEATURE_LS_COLOR keeps plain aliases instead
# of printing "'--color' is not a valid option" on every listing.
_or_aliases_loaded=0
for _or_aliases in /etc/orchestella/shell/aliases.sh /etc/droidlayer/shell/aliases.sh; do
    if [ -f "$_or_aliases" ]; then
        # shellcheck disable=SC1090
        . "$_or_aliases"
        _or_aliases_loaded=1
        break
    fi
done
if [ "$_or_aliases_loaded" -eq 0 ]; then
    if ls --color=auto / >/dev/null 2>&1; then
        alias ll='ls -lah --color=auto'
        alias la='ls -A --color=auto'
        alias l='ls -CF --color=auto'
        alias grep='grep --color=auto'
    else
        alias ll='ls -lah'
        alias la='ls -A'
        alias l='ls -CF'
    fi
    alias df='df -h'
    alias free='free -m'
fi

# Resolve this file's directory once, for checkouts that source the asset
# directly instead of the installed /etc copy. Only an absolute $0 is trusted:
# sourcing a same-named file from the current directory would turn an unrelated
# working tree into a login-time code path.
_or_asset_dir=''
case "${0:-}" in
    /*) _or_asset_dir=$(dirname "$0" 2>/dev/null) ;;
esac

# Modern single-line theme-aware prompt. The hook itself honours ORCHESTELLA_PROMPT_DISABLE.
for _or_prompt in \
        /etc/orchestella/shell/orchestella-prompt.sh \
        /etc/droidlayer/shell/droidlayer-prompt.sh \
        "${_or_asset_dir:-/nonexistent}/orchestella-prompt.sh" \
        "${_or_asset_dir:-/nonexistent}/droidlayer-prompt.sh"; do
    if [ -f "$_or_prompt" ]; then
        # shellcheck disable=SC1090
        . "$_or_prompt"
        break
    fi
done

# Mark the real Bash prompt/command boundaries after the prompt hook is installed.
if [ -n "${BASH_VERSION:-}" ] && [ -f /etc/orchestella/shell/20-orchestella-terminal-integration.sh ]; then
    # shellcheck disable=SC1091
    . /etc/orchestella/shell/20-orchestella-terminal-integration.sh
fi

# Graphics acceleration environment (kept last: it may rewrite LD_LIBRARY_PATH).
for _or_gfx in \
        /etc/profile.d/10-orchestella-graphics.sh \
        /etc/profile.d/10-droidlayer-graphics.sh \
        /etc/orchestella/shell/10-orchestella-graphics.sh \
        /etc/droidlayer/shell/10-droidlayer-graphics.sh \
        "${_or_asset_dir:-/nonexistent}/10-orchestella-graphics.sh" \
        "${_or_asset_dir:-/nonexistent}/10-droidlayer-graphics.sh"; do
    if [ -f "$_or_gfx" ]; then
        # shellcheck disable=SC1090
        . "$_or_gfx"
        break
    fi
done
