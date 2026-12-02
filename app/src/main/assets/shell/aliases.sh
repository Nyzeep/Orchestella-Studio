#!/bin/sh
# Orchestella high-frequency shell aliases.
# Compatible with POSIX sh, BusyBox ash, Debian dash, and GNU bash.
#
# BusyBox ls(1) only accepts --color when it was built with FEATURE_LS_COLOR, and
# a rejected long option prints one error per listing. Probe once here and fall
# back to the plain forms, so the alias set is identical everywhere and only the
# colour flag is conditional.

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
