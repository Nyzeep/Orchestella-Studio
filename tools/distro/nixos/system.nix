# SPDX-License-Identifier: GPL-3.0-or-later
# Offline system specialisation of the exact 26.11 container closure.
# No channel evaluation, package download or modification of the first generation.
let
    base = builtins.storePath "/nix/store/zvfha8f575qhvhrbiq7gdaqxc55cpv5x-nixos-system-nixos-lxc-26.11.3468.a70507a5bf7d";
in derivation {
    name = "nixos-system-oe-26.11";
    system = "aarch64-linux";
    builder = "${base}/sw/bin/bash";
    inherit base;
    args = [ "-euc" ''
        export PATH="$base/sw/bin"
        cp -r "$base" "$out"
        chmod u+w "$out" "$out/bin"
        etc=$(readlink "$base/etc")
        unlink "$out/etc"
        cp -r "$etc" "$out/etc"
        chmod u+w "$out/etc" "$out/etc/systemd"
        units=$(readlink "$etc/systemd/system")
        cp -r "$units" "$out/units"
        chmod u+w "$out/units"
        ln -sfnT "$out/units" "$out/etc/systemd/system"
        cat > "$out/units/oe-generation.service" <<EOF
        [Unit]
        Description=Second generation user service
        DefaultDependencies=no
        [Service]
        Type=oneshot
        RemainAfterExit=yes
        User=oecheck
        Group=users
        WorkingDirectory=~
        ExecStart=$base/sw/bin/bash -ec 'umask 077; $base/sw/bin/id -u > service-uid'
        EOF
        for script in init activate dry-activate bin/switch-to-configuration; do
          sed -i -e "s|$base|$out|g" -e "s|$etc|$out/etc|g" "$out/$script"
        done
        grep -F "$out/etc" "$out/activate" >/dev/null
        grep -F "$out" "$out/init" >/dev/null
    '' ];
}
