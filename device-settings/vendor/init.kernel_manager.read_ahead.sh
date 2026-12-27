#!/vendor/bin/sh
#
# SPDX-FileCopyrightText: 2026 The PenguinOS Project
# SPDX-License-Identifier: Apache-2.0
#
# Sets the read-ahead ($1: KiB, or "keep") of the UFS LUNs and of the dm devices
# on top of them. /data is a dm device, so the LUNs alone would not change it.
# Like in init.kernel.post_boot-memory.sh, erofs images keep their own value.

case "$1" in
    ''|keep|*[!0-9]*)
        exit 0
        ;;
esac

erofs=$(mount | grep erofs)
for node in /sys/block/sd*/queue/read_ahead_kb /sys/block/dm-*/queue/read_ahead_kb; do
    dev=${node#/sys/block/}
    dev=${dev%%/*}
    case "$erofs" in
        *"/$dev "*)
            continue
            ;;
    esac
    echo "$1" > "$node"
done
log -p i -t kernel_manager_tweaks "read_ahead_kb=$1" 2>/dev/null
