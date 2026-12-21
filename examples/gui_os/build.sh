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

echo "Generating REU WFN1 system font (sysfont.bin / sysfont.prg)..."
python3 "$REPO_ROOT/tools/gen_sysfont.py" --bin "$OUT_DIR/sysfont.bin"
python3 - "$OUT_DIR/sysfont.bin" "$OUT_DIR/sysfont.prg" <<'PY'
import sys, pathlib
raw = pathlib.Path(sys.argv[1]).read_bytes()
pathlib.Path(sys.argv[2]).write_bytes(b"\x00\x60" + raw)
PY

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
  "$STD/wolin/gui/font_reu.kt" \
  "$STD/wolin/gui/font_render.kt" \
  "$STD/wolin/gui/surface.kt" \
  "$STD/wolin/gui/draw2d.kt" \
  "$STD/wolin/gui/compositor.kt" \
  "$STD/wolin/gui/desktop.kt" \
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
echo "Building app_files.prg (--os-gui-proc + wolin.gui client toolkit + iec_dir)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  -o "$OUT_DIR/app_files.prg" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/batch.kt" \
  "$STD/wolin/gui/client/widget.kt" \
  "$STD/wolin/gui/client/controls.kt" \
  "$STD/wolin/gui/client/iec_dir.kt" \
  "$OUT_DIR/app_files.kt"
build_app app_tasks
echo "Building app_web.prg (--os-gui-proc + wolin.gui batch + web_url + web_doc)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  -o "$OUT_DIR/app_web.prg" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/batch.kt" \
  "$STD/wolin/gui/client/web_url.kt" \
  "$STD/wolin/gui/client/web_doc.kt" \
  "$OUT_DIR/app_web.kt"
echo "Building app_write.prg (--os-gui-proc + wolin.gui batch + text_doc)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  -o "$OUT_DIR/app_write.prg" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/batch.kt" \
  "$STD/wolin/gui/client/text_doc.kt" \
  "$OUT_DIR/app_write.kt"

echo "Building boot.prg (BASIC/KERNAL LOAD REU bootstrap)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  -o "$OUT_DIR/boot.prg" \
  "$STD/c64/reu.kt" \
  "$OUT_DIR/boot.kt"

echo "Packing 1 MiB REU image gui_os.reu (Bank 0:\$8000=sysfont+icons, Bank 5=server, Banks 10..13=Files/Tasks/Web/Write)..."
python3 - "$OUT_DIR" <<'PY'
import sys, pathlib
out = pathlib.Path(sys.argv[1])
reu = bytearray(1024 * 1024)
font = (out / "sysfont.bin").read_bytes()
reu[0x8000:0x8000 + len(font)] = font
for bank, name in [
    (5, "gui_server.prg"),
    (10, "app_files.prg"),
    (11, "app_tasks.prg"),
    (12, "app_web.prg"),
    (13, "app_write.prg"),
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
  echo "Building D64 disk image disk.d64 (FILES, HELLO, CLOCK, NOTES, CALC, TASKS)..."
  rm -f "$OUT_DIR/disk.d64"
  "$C1541" -format "wolin gui,01" d64 "$OUT_DIR/disk.d64" \
    -attach "$OUT_DIR/disk.d64" \
    -write "$OUT_DIR/app_files.prg" "files,p" \
    -write "$OUT_DIR/app_hello.prg" "hello,p" \
    -write "$OUT_DIR/app_clock.prg" "clock,p" \
    -write "$OUT_DIR/app_notes.prg" "notes,p" \
    -write "$OUT_DIR/app_calc.prg" "calc,p" \
    -write "$OUT_DIR/app_tasks.prg" "tasks,p" \
    -write "$OUT_DIR/app_web.prg" "web,p" \
    -write "$OUT_DIR/app_write.prg" "write,p" >/dev/null
  echo "Wrote $OUT_DIR/disk.d64"
fi

if [ -n "$C1541" ]; then
  echo "Building D64 disk image meatloaf.d64 (BOOT, KERNEL, SYSFONT, GUI_SERVER, apps)..."
  rm -f "$OUT_DIR/meatloaf.d64"
  "$C1541" -format "wolin gui,01" d64 "$OUT_DIR/meatloaf.d64" \
    -attach "$OUT_DIR/meatloaf.d64" \
    -write "$OUT_DIR/boot.prg" "boot,p" \
    -write "$OUT_DIR/kernel.prg" "kernel,p" \
    -write "$OUT_DIR/sysfont.prg" "sysfont,p" \
    -write "$OUT_DIR/gui_server.prg" "gui_server,p" \
    -write "$OUT_DIR/app_hello.prg" "hello,p" \
    -write "$OUT_DIR/app_clock.prg" "clock,p" \
    -write "$OUT_DIR/app_notes.prg" "notes,p" \
    -write "$OUT_DIR/app_calc.prg" "calc,p" \
    -write "$OUT_DIR/app_files.prg" "files,p" \
    -write "$OUT_DIR/app_tasks.prg" "tasks,p" \
    -write "$OUT_DIR/app_web.prg" "web,p" \
    -write "$OUT_DIR/app_write.prg" "write,p" >/dev/null
  echo "Wrote $OUT_DIR/meatloaf.d64"
fi

# Standalone C64 / Meatloaf deploy folder: all files in one place, loaded by
# BASIC/KERNAL LOAD from device 8 through boot.prg. No REU image or D64 needed.
DEPLOY_DIR="$OUT_DIR/meatloaf"
rm -rf "$DEPLOY_DIR"
mkdir -p "$DEPLOY_DIR"
cp "$OUT_DIR/boot.prg" "$DEPLOY_DIR/BOOT"
cp "$OUT_DIR/kernel.prg" "$DEPLOY_DIR/KERNEL"
cp "$OUT_DIR/sysfont.prg" "$DEPLOY_DIR/SYSFONT"
cp "$OUT_DIR/gui_server.prg" "$DEPLOY_DIR/GUI_SERVER"
cp "$OUT_DIR/app_hello.prg" "$DEPLOY_DIR/HELLO"
cp "$OUT_DIR/app_clock.prg" "$DEPLOY_DIR/CLOCK"
cp "$OUT_DIR/app_notes.prg" "$DEPLOY_DIR/NOTES"
cp "$OUT_DIR/app_calc.prg" "$DEPLOY_DIR/CALC"
cp "$OUT_DIR/app_files.prg" "$DEPLOY_DIR/FILES"
cp "$OUT_DIR/app_tasks.prg" "$DEPLOY_DIR/TASKS"
cp "$OUT_DIR/app_web.prg" "$DEPLOY_DIR/WEB"
cp "$OUT_DIR/app_write.prg" "$DEPLOY_DIR/WRITE"
echo "Wrote $DEPLOY_DIR (BOOT, KERNEL, SYSFONT, GUI_SERVER, FILES, HELLO, CLOCK, NOTES, CALC, TASKS, WEB, WRITE)"

echo ""
echo "Standalone from device 8 (Meatloaf / 1541): copy meatloaf/* to one directory and from BASIC run:"
echo "  LOAD\"BOOT\",8"
echo "  RUN"
echo ""
echo "Done! Run in VICE (loading apps from disk.d64 without KERNAL ROM):"
echo "  x64sc -speed 400 -reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu -drive8type 1541 -drive8truedrive -8 examples/gui_os/disk.d64 -controlport1device 3 -autostartprgmode 1 -autostart examples/gui_os/kernel.prg"
echo "Or instant REU-only boot (no disk wait):"
echo "  x64sc -speed 400 -reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu -drive8type 0 -controlport1device 3 -autostartprgmode 1 -autostart examples/gui_os/kernel.prg"
