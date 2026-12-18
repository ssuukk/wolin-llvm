#!/bin/sh
set -e

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT_DIR="$REPO_ROOT/examples/gui_os"
STD="$REPO_ROOT/stdlib"
BRIDGE="$REPO_ROOT/tools/c64-iec-bridge"

if [ ! -f "$BRIDGE/libc64_iec_bridge.a" ]; then
  echo "Building c64-iec-bridge archive..."
  sh "$BRIDGE/build.sh"
fi

CP="$("$REPO_ROOT/gradlew" -p "$REPO_ROOT" -q printClasspath)"

echo "Building kernel.prg (--os-gui-kernel + c64-iec-bridge)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-kernel \
  --rust-archive "$BRIDGE/libc64_iec_bridge.a" \
  --rust-map "$BRIDGE/c64-iec.map" \
  -o "$OUT_DIR/kernel.prg" \
  "$STD/c64/cia.kt" \
  "$STD/c64/vic.kt" \
  "$STD/c64/sid.kt" \
  "$STD/c64/reu.kt" \
  "$STD/c64/ultimate.kt" \
  "$STD/wolin/os/kernel.kt" \
  "$STD/wolin/os/sync.kt" \
  "$STD/wolin/os/mailbox.kt" \
  "$STD/wolin/os/loader.kt" \
  "$STD/wolin/os/syscall_impl.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/vic_bank3.kt" \
  "$STD/wolin/gui/cursor_sprites.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/events.kt" \
  "$STD/wolin/gui/input_driver.kt" \
  "$STD/wolin/gui/syscall_impl.kt" \
  "$STD/wolin/gui/iec_io.kt" \
  "$OUT_DIR/kernel.kt"

echo "Building gui_server.prg (--os-gui-proc, REU Bank 5)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  -o "$OUT_DIR/gui_server.prg" \
  "$STD/c64/cia.kt" \
  "$STD/c64/vic.kt" \
  "$STD/c64/reu.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/vic_bank3.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/font_data.kt" \
  "$STD/wolin/gui/font_render.kt" \
  "$STD/wolin/gui/surface.kt" \
  "$STD/wolin/gui/draw2d.kt" \
  "$STD/wolin/gui/compositor.kt" \
  "$STD/wolin/gui/menubar.kt" \
  "$STD/wolin/gui/window_manager.kt" \
  "$OUT_DIR/gui_server.kt"

build_app() {
  NAME="$1"
  echo "Building ${NAME}.prg (--os-gui-proc + wolin.gui client toolkit)..."
  java -cp "$CP" pl.qus.wolin.driver.MainKt \
    --os-gui-proc \
    -o "$OUT_DIR/${NAME}.prg" \
    "$STD/wolin/os/syscalls.kt" \
    "$STD/wolin/gui/syscalls.kt" \
    "$STD/wolin/gui/client/batch.kt" \
    "$STD/wolin/gui/client/widget.kt" \
    "$STD/wolin/gui/client/controls.kt" \
    "$OUT_DIR/${NAME}.kt"
}

build_app app_hello
build_app app_clock
build_app app_notes
build_app app_calc

echo "Building boot.prg (BASIC/KERNAL LOAD REU bootstrap)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  -o "$OUT_DIR/boot.prg" \
  "$STD/c64/reu.kt" \
  "$OUT_DIR/boot.kt"

echo "Packing 1 MiB REU image gui_os.reu (Bank 5=server, Banks 6..9=fallback apps)..."
python3 - "$OUT_DIR" <<'PY'
import sys, pathlib
out = pathlib.Path(sys.argv[1])
reu = bytearray(1024 * 1024)
for bank, name in [
    (5, "gui_server.prg"),
    (6, "app_hello.prg"),
    (7, "app_clock.prg"),
    (8, "app_notes.prg"),
    (9, "app_calc.prg"),
]:
    data = (out / name).read_bytes()[2:]  # strip 2-byte $6000 PRG load header
    off = (bank << 16) + 0x6000
    reu[off:off + len(data)] = data
(out / "gui_os.reu").write_bytes(reu)
print(f"Wrote {out / 'gui_os.reu'} ({len(reu)} bytes)")
PY

C1541="$(command -v c1541 || true)"
if [ -z "$C1541" ] && [ -x "$HOME/.local/bin/c1541" ]; then
  C1541="$HOME/.local/bin/c1541"
fi
if [ -n "$C1541" ]; then
  echo "Building D64 disk image disk.d64 (HELLO, CLOCK, NOTES, CALC)..."
  rm -f "$OUT_DIR/disk.d64"
  "$C1541" -format "wolin gui,01" d64 "$OUT_DIR/disk.d64" \
    -attach "$OUT_DIR/disk.d64" \
    -write "$OUT_DIR/app_hello.prg" "hello,p" \
    -write "$OUT_DIR/app_clock.prg" "clock,p" \
    -write "$OUT_DIR/app_notes.prg" "notes,p" \
    -write "$OUT_DIR/app_calc.prg" "calc,p" >/dev/null
  echo "Wrote $OUT_DIR/disk.d64"
fi

if [ -n "$C1541" ]; then
  echo "Building D64 disk image meatloaf.d64 (BOOT, KERNEL, GUI_SERVER, apps)..."
  rm -f "$OUT_DIR/meatloaf.d64"
  "$C1541" -format "wolin gui,01" d64 "$OUT_DIR/meatloaf.d64" \
    -attach "$OUT_DIR/meatloaf.d64" \
    -write "$OUT_DIR/boot.prg" "boot,p" \
    -write "$OUT_DIR/kernel.prg" "kernel,p" \
    -write "$OUT_DIR/gui_server.prg" "gui_server,p" \
    -write "$OUT_DIR/app_hello.prg" "hello,p" \
    -write "$OUT_DIR/app_clock.prg" "clock,p" \
    -write "$OUT_DIR/app_notes.prg" "notes,p" \
    -write "$OUT_DIR/app_calc.prg" "calc,p" >/dev/null
  echo "Wrote $OUT_DIR/meatloaf.d64"
fi

# Standalone C64 / Meatloaf deploy folder: all files in one place, loaded by
# BASIC/KERNAL LOAD from device 8 through boot.prg. No REU image or D64 needed.
DEPLOY_DIR="$OUT_DIR/meatloaf"
rm -rf "$DEPLOY_DIR"
mkdir -p "$DEPLOY_DIR"
cp "$OUT_DIR/boot.prg" "$DEPLOY_DIR/BOOT"
cp "$OUT_DIR/kernel.prg" "$DEPLOY_DIR/KERNEL"
cp "$OUT_DIR/gui_server.prg" "$DEPLOY_DIR/GUI_SERVER"
cp "$OUT_DIR/app_hello.prg" "$DEPLOY_DIR/HELLO"
cp "$OUT_DIR/app_clock.prg" "$DEPLOY_DIR/CLOCK"
cp "$OUT_DIR/app_notes.prg" "$DEPLOY_DIR/NOTES"
cp "$OUT_DIR/app_calc.prg" "$DEPLOY_DIR/CALC"
echo "Wrote $DEPLOY_DIR (BOOT, KERNEL, GUI_SERVER, HELLO, CLOCK, NOTES, CALC)"

echo ""
echo "Standalone from device 8 (Meatloaf / 1541): copy meatloaf/* to one directory and from BASIC run:"
echo "  LOAD\"BOOT\",8"
echo "  RUN"
echo ""
echo "Done! Run in VICE (loading apps from disk.d64 without KERNAL ROM):"
echo "  x64sc -speed 400 -reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu -drive8type 1541 -drive8truedrive -8 examples/gui_os/disk.d64 -controlport1device 3 -autostartprgmode 1 -autostart examples/gui_os/kernel.prg"
echo "Or instant REU-only boot (no disk wait):"
echo "  x64sc -speed 400 -reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu -drive8type 0 -controlport1device 3 -autostartprgmode 1 -autostart examples/gui_os/kernel.prg"
