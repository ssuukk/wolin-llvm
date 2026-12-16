#!/usr/bin/env sh
# Build kernel.prg + app_a.prg/app_b.prg, pack them into disk.d64, and print
# the VICE command. Run from anywhere:
#
#   sh examples/multiprocess_os/build.sh
#
# Requires `wolinc` on PATH (or set WOLINC), `c1541` from VICE, and a built
# compiler (`./gradlew build`).
set -eu

cd "$(dirname "$0")"
ROOT=$(cd ../.. && pwd)
WOLINC=${WOLINC:-wolinc}
OS_SRCS="stdlib/c64/cia.kt stdlib/c64/reu.kt stdlib/c64/ultimate.kt \
stdlib/wolin/os/kernel.kt stdlib/wolin/os/sync.kt stdlib/wolin/os/mailbox.kt \
stdlib/wolin/os/loader.kt stdlib/wolin/os/syscall_impl.kt stdlib/wolin/os/syscalls.kt"

cd "$ROOT"
"$WOLINC" --os-kernel $OS_SRCS examples/multiprocess_os/kernel.kt \
    -o examples/multiprocess_os/kernel.prg
"$WOLINC" --os-proc stdlib/wolin/os/syscalls.kt examples/multiprocess_os/app_a.kt \
    -o examples/multiprocess_os/app_a.prg
"$WOLINC" --os-proc stdlib/wolin/os/syscalls.kt examples/multiprocess_os/app_b.kt \
    -o examples/multiprocess_os/app_b.prg

cd examples/multiprocess_os
rm -f disk.d64
c1541 -format "mp,01" d64 disk.d64
c1541 -attach disk.d64 -write app_a.prg APPA
c1541 -attach disk.d64 -write app_b.prg APPB

echo "Built kernel.prg, app_a.prg, app_b.prg, disk.d64"
echo "Run: x64sc -reu -reusize 512 -autostartprgmode 1 -8 disk.d64 -autostart kernel.prg"
