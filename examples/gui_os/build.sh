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

echo "Generating WKM1 UTF-8 keyboard layouts (US, PL, DE)..."
python3 "$REPO_ROOT/tools/gen_keymap.py" --out-dir "$OUT_DIR"

build_drv() {
  SRC="$1"
  OUT="$2"
  echo "Building ${OUT}.prg (--os-gui-drv, 768 B resident slot \$5D00-\$5FFF)..."
  java -cp "$CP" pl.qus.wolin.driver.MainKt \
    --os-gui-drv \
    -o "$OUT_DIR/${OUT}.prg" \
    "$STD/c64/cia.kt" \
    "$STD/wolin/gui/syscalls.kt" \
    "$STD/wolin/gui/joystick.kt" \
    "$OUT_DIR/drivers/${SRC}.kt"
}

build_drv drv_1351 drv_1351
build_drv drv_joy2 drv_joy2
build_drv drv_amiga drv_amiga

echo "Building shared libraries (.wlib, REU Bank 6 slots 0..3, \$A000-\$BFFF)..."
echo "  Slot 0: guikit.wlib (DrawBatch + fmt + StrBuf)"
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-lib 0 \
  --wlib-export "$STD/wolin/gui/client/batch.kt" \
  --wlib-export "$STD/wolin/gui/client/fmt.kt" \
  --wlib-export "$STD/wolin/strbuf.kt" \
  -o "$OUT_DIR/guikit.wlib" \
  "$STD/c64/reu.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/batch.kt" \
  "$STD/wolin/gui/client/fmt.kt" \
  "$STD/wolin/strbuf.kt"

echo "  Slot 1: ieclib.wlib (iec_client + web_url)"
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-lib 1 \
  --wlib-export "$STD/wolin/gui/client/iec_client.kt" \
  --wlib-export "$STD/wolin/gui/client/web_url.kt" \
  -o "$OUT_DIR/ieclib.wlib" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/fmt.kt" \
  "$STD/wolin/gui/client/iec_client.kt" \
  "$STD/wolin/gui/client/web_url.kt"

echo "  Slot 2: cliplib.wlib (clipboard + line-edit)"
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-lib 2 \
  --wlib-export "$STD/wolin/gui/client/clipboard.kt" \
  -o "$OUT_DIR/cliplib.wlib" \
  "$STD/c64/reu.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/clipboard.kt"

echo "  Slot 3: declib.wlib (7-digit fixed-point decimal math)"
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-lib 3 \
  --wlib-export "$STD/wolin/fixdec.kt" \
  -o "$OUT_DIR/declib.wlib" \
  "$STD/wolin/fixdec.kt"

echo "Building gui_server.prg (--os-gui-proc, REU Bank 5, with overlays)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  -o "$OUT_DIR/gui_server.prg" \
  "$STD/c64/cia.kt" \
  "$STD/c64/vic.kt" \
  "$STD/c64/reu.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/vic_bank3.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/overlay.kt" \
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
  shift
  echo "Building ${NAME}.prg (--os-gui-proc + wlib GUIKIT/IECLIB/CLIPLIB)..."
  java -cp "$CP" pl.qus.wolin.driver.MainKt \
    --os-gui-proc \
    --wlib "$OUT_DIR/guikit.wlib.exports" \
    --wlib "$OUT_DIR/ieclib.wlib.exports" \
    --wlib "$OUT_DIR/cliplib.wlib.exports" \
    -o "$OUT_DIR/${NAME}.prg" \
    "$STD/c64/reu.kt" \
    "$STD/wolin/os/syscalls.kt" \
    "$STD/wolin/gui/syscalls.kt" \
    "$STD/wolin/gui/client/reu_buf.kt" \
    "$STD/wolin/gui/client/batch.kt" \
    "$STD/wolin/gui/client/fmt.kt" \
    "$STD/wolin/gui/client/clipboard.kt" \
    "$STD/wolin/gui/client/widget.kt" \
    "$STD/wolin/gui/client/controls.kt" \
    "$@" \
    "$OUT_DIR/${NAME}.kt"
}

build_app app_hello
build_app app_clock
build_app app_notes
# app_calc stays on the static 24 KiB image: with --wlib its resident image ends at
# __noinit_end=$ADFD, $DFD over the $A000 wlib RAM limit. Overlays would tighten the
# resident limit to $9000 while the soft-float/udword-division runtime alone is ~12.3 KiB.
# Fixed-point migration proposal: docs/superpowers/specs/2026-12-29-calc-fixed-point-design.md
echo "Building app_calc.prg (--os-gui-proc, full 24 KiB window for soft-float math)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  -o "$OUT_DIR/app_calc.prg" \
  "$STD/c64/reu.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/reu_buf.kt" \
  "$STD/wolin/gui/client/batch.kt" \
  "$STD/wolin/gui/client/fmt.kt" \
  "$STD/wolin/gui/client/clipboard.kt" \
  "$STD/wolin/gui/client/widget.kt" \
  "$STD/wolin/gui/client/controls.kt" \
  "$OUT_DIR/app_calc.kt"
echo "Building app_files.prg (--os-gui-proc + wlib + overlays + iec_dir)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  --wlib "$OUT_DIR/guikit.wlib.exports" \
  --wlib "$OUT_DIR/ieclib.wlib.exports" \
  --wlib "$OUT_DIR/cliplib.wlib.exports" \
  --file-section "$STD/wolin/gui/client/iec_dir.kt=.ovl1" \
  -o "$OUT_DIR/app_files.prg" \
  "$STD/c64/reu.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/reu_buf.kt" \
  "$STD/wolin/gui/client/overlay.kt" \
  "$STD/wolin/gui/client/batch.kt" \
  "$STD/wolin/gui/client/fmt.kt" \
  "$STD/wolin/gui/client/clipboard.kt" \
  "$STD/wolin/gui/client/iec_client.kt" \
  "$STD/wolin/gui/client/widget.kt" \
  "$STD/wolin/gui/client/controls.kt" \
  "$STD/wolin/gui/client/iec_dir.kt" \
  "$OUT_DIR/app_files.kt"
echo "Building app_launcher.prg (--os-gui-proc + wlib)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  --wlib "$OUT_DIR/guikit.wlib.exports" \
  --wlib "$OUT_DIR/ieclib.wlib.exports" \
  --wlib "$OUT_DIR/cliplib.wlib.exports" \
  -o "$OUT_DIR/app_launcher.prg" \
  "$STD/c64/reu.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/batch.kt" \
  "$STD/wolin/gui/client/fmt.kt" \
  "$STD/wolin/gui/client/clipboard.kt" \
  "$STD/wolin/gui/client/iec_client.kt" \
  "$STD/wolin/gui/client/widget.kt" \
  "$STD/wolin/gui/client/controls.kt" \
  "$STD/wolin/gui/client/app_launch.kt" \
  "$STD/wolin/gui/client/app_catalog.kt" \
  "$OUT_DIR/app_launcher.kt"
build_app app_tasks
build_app app_prefs "$STD/wolin/gui/client/iec_client.kt"
build_app app_timeprefs "$STD/wolin/gui/client/iec_client.kt"
build_app app_wifiprefs "$STD/wolin/gui/client/iec_client.kt" "$STD/wolin/strbuf.kt"

build_headless() {
  NAME="$1"
  echo "Building ${NAME}.prg (--os-gui-proc, headless + wlib GUIKIT/IECLIB)..."
  java -cp "$CP" pl.qus.wolin.driver.MainKt \
    --os-gui-proc \
    --wlib "$OUT_DIR/guikit.wlib.exports" \
    --wlib "$OUT_DIR/ieclib.wlib.exports" \
    -o "$OUT_DIR/${NAME}.prg" \
    "$STD/wolin/os/syscalls.kt" \
    "$STD/wolin/gui/syscalls.kt" \
    "$STD/wolin/gui/client/fmt.kt" \
    "$STD/wolin/gui/client/iec_client.kt" \
    "$OUT_DIR/${NAME}.kt"
}

build_headless app_devscan
build_headless app_timesync
build_headless app_bootrun
echo "Building app_web.prg (--os-gui-proc + wlib + overlay + web_url + web_doc)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  --wlib "$OUT_DIR/guikit.wlib.exports" \
  --wlib "$OUT_DIR/ieclib.wlib.exports" \
  --wlib "$OUT_DIR/cliplib.wlib.exports" \
  -o "$OUT_DIR/app_web.prg" \
  "$STD/c64/reu.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/reu_buf.kt" \
  "$STD/wolin/gui/client/overlay.kt" \
  "$STD/wolin/gui/client/batch.kt" \
  "$STD/wolin/gui/client/fmt.kt" \
  "$STD/wolin/gui/client/clipboard.kt" \
  "$STD/wolin/gui/client/iec_client.kt" \
  "$STD/wolin/gui/client/widget.kt" \
  "$STD/wolin/gui/client/controls.kt" \
  "$STD/wolin/gui/client/web_url.kt" \
  "$STD/wolin/gui/client/web_doc.kt" \
  "$OUT_DIR/app_web.kt"
echo "Building app_write.prg (--os-gui-proc, full 24 KiB window + overlays + text_doc)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  --file-section "$STD/wolin/gui/client/clipboard.kt=.ovl4" \
  --file-section "$STD/wolin/gui/client/file_pick.kt=.ovl5" \
  --file-section "$STD/wolin/gui/client/iec_client.kt=.ovl5" \
  -o "$OUT_DIR/app_write.prg" \
  "$STD/c64/reu.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/reu_buf.kt" \
  "$STD/wolin/gui/client/overlay.kt" \
  "$STD/wolin/gui/client/batch.kt" \
  "$STD/wolin/gui/client/fmt.kt" \
  "$STD/wolin/gui/client/clipboard.kt" \
  "$STD/wolin/gui/client/iec_client.kt" \
  "$STD/wolin/gui/client/widget.kt" \
  "$STD/wolin/gui/client/controls.kt" \
  "$STD/wolin/gui/client/file_pick.kt" \
  "$STD/wolin/gui/client/text_doc.kt" \
  "$OUT_DIR/app_write.kt"
echo "Building app_picker.prg (--os-gui-proc + wlib + iec_dir + file_req)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  --wlib "$OUT_DIR/guikit.wlib.exports" \
  --wlib "$OUT_DIR/ieclib.wlib.exports" \
  --wlib "$OUT_DIR/cliplib.wlib.exports" \
  -o "$OUT_DIR/app_picker.prg" \
  "$STD/c64/reu.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/reu_buf.kt" \
  "$STD/wolin/gui/client/overlay.kt" \
  "$STD/wolin/gui/client/batch.kt" \
  "$STD/wolin/gui/client/fmt.kt" \
  "$STD/wolin/gui/client/clipboard.kt" \
  "$STD/wolin/gui/client/iec_client.kt" \
  "$STD/wolin/gui/client/widget.kt" \
  "$STD/wolin/gui/client/controls.kt" \
  "$STD/wolin/gui/client/iec_dir.kt" \
  "$STD/wolin/gui/client/file_pick.kt" \
  "$STD/wolin/gui/client/file_req.kt" \
  "$OUT_DIR/app_picker.kt"

echo "Building app_sheet.prg (--os-gui-proc + wlib GUIKIT/IECLIB/CLIPLIB/DECLIB + overlays)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  --os-gui-proc \
  --wlib "$OUT_DIR/guikit.wlib.exports" \
  --wlib "$OUT_DIR/ieclib.wlib.exports" \
  --wlib "$OUT_DIR/cliplib.wlib.exports" \
  --wlib "$OUT_DIR/declib.wlib.exports" \
  --file-section "$OUT_DIR/sheet_formula.kt=.ovl1" \
  --file-section "$OUT_DIR/sheet_io.kt=.ovl2" \
  --file-section "$OUT_DIR/sheet_parse.kt=.ovl4" \
  -o "$OUT_DIR/app_sheet.prg" \
  "$STD/c64/reu.kt" \
  "$STD/wolin/os/syscalls.kt" \
  "$STD/wolin/gui/syscalls.kt" \
  "$STD/wolin/gui/client/reu_buf.kt" \
  "$STD/wolin/gui/client/overlay.kt" \
  "$STD/wolin/gui/client/batch.kt" \
  "$STD/wolin/gui/client/fmt.kt" \
  "$STD/wolin/gui/client/clipboard.kt" \
  "$STD/wolin/gui/client/iec_client.kt" \
  "$STD/wolin/gui/client/widget.kt" \
  "$STD/wolin/gui/client/controls.kt" \
  "$STD/wolin/gui/client/file_pick.kt" \
  "$STD/wolin/fixdec.kt" \
  "$OUT_DIR/sheet_model.kt" \
  "$OUT_DIR/sheet_parse.kt" \
  "$OUT_DIR/sheet_formula.kt" \
  "$OUT_DIR/sheet_io.kt" \
  "$OUT_DIR/app_sheet.kt"

echo "Building boot.prg (BASIC/KERNAL LOAD REU bootstrap)..."
java -cp "$CP" pl.qus.wolin.driver.MainKt \
  -o "$OUT_DIR/boot.prg" \
  "$STD/c64/reu.kt" \
  "$OUT_DIR/boot.kt"

python3 - "$OUT_DIR/boot.prg.map" "$OUT_DIR/gui_server.prg" "$OUT_DIR/kernel.prg" <<'PY'
import re, sys, pathlib
map_text = pathlib.Path(sys.argv[1]).read_text()
m = re.search(r"^\s*([0-9a-fA-F]+)\s+[0-9a-fA-F]+\s+0\s+1\s+__bss_end\s*=", map_text, re.M)
assert m, "could not find __bss_end in boot.prg.map"
boot_end = int(m.group(1), 16)
stage_base = 0x3000
load_base = 0x6000
trampoline_base = 0xC000
kernel_copy_max = 0x5800
server_len = len(pathlib.Path(sys.argv[2]).read_bytes()) - 2
kernel_len = len(pathlib.Path(sys.argv[3]).read_bytes()) - 2
if boot_end > stage_base:
    raise SystemExit(f"ERROR: boot.prg __bss_end=${boot_end:04X} overlaps WPROC_STAGE_BASE=${stage_base:04X}")
if stage_base + server_len > trampoline_base:
    raise SystemExit(f"ERROR: gui_server.prg (${server_len:04X} B at ${stage_base:04X}..${stage_base+server_len:04X}) exceeds ${trampoline_base:04X}")
if kernel_len > kernel_copy_max or load_base + kernel_len > trampoline_base:
    raise SystemExit(f"ERROR: kernel.prg (${kernel_len:04X} B) exceeds trampoline copy limit ${kernel_copy_max:04X}")
print(f"Verified boot layout: boot.prg end=${boot_end:04X} < stage=${stage_base:04X}, gui_server -> ${stage_base:04X}..${stage_base+server_len:04X} < $C000, kernel -> ${load_base:04X}..${load_base+kernel_len:04X}")
PY

echo "Packing 1 MiB REU image gui_os.reu (Bank 0:\$8000=sysfont, \$9A00=KEYMAP_US, \$9D00=M1351, Bank 5=server, Bank 6=wlibs, Bank 7=Sheet, Bank 9=Launcher, Banks 10..14=Files/Tasks/Web/Write/Prefs, Bank 15=Hello)..."
python3 - "$OUT_DIR" <<'PY'
import sys, pathlib
out = pathlib.Path(sys.argv[1])
reu = bytearray(1024 * 1024)
font = (out / "sysfont.bin").read_bytes()
reu[0x8000:0x8000 + len(font)] = font
keymap = (out / "keymap_us.bin").read_bytes()
reu[0x9A00:0x9A00 + len(keymap)] = keymap
drv = (out / "drv_1351.prg").read_bytes()[2:]  # strip 2-byte $5D00 PRG load header
reu[0x9D00:0x9D00 + len(drv)] = drv
for slot, name in [
    (0, "guikit.wlib"),
    (1, "ieclib.wlib"),
    (2, "cliplib.wlib"),
    (3, "declib.wlib"),
]:
    wlib = (out / name).read_bytes()[2:]  # strip 2-byte $A000 PRG load header
    off = (6 << 16) + (slot << 13)
    reu[off:off + len(wlib)] = wlib
for bank, name in [
    (5, "gui_server.prg"),
    (7, "app_sheet.prg"),
    (9, "app_launcher.prg"),
    (10, "app_files.prg"),
    (11, "app_tasks.prg"),
    (12, "app_web.prg"),
    (13, "app_write.prg"),
    (14, "app_prefs.prg"),
    (15, "app_hello.prg"),
]:
    data = (out / name).read_bytes()[2:]  # strip 2-byte $6000 PRG load header
    flags = data[3]
    load_end = data[6] | (data[7] << 8)
    res_len = load_end - 0x6000
    ext_len = (data[14] | (data[15] << 8)) if (flags & 0x10) else 0
    off = (bank << 16) + 0x6000
    reu[off:off + res_len] = data[:res_len]
    if ext_len > 0:
        ext_off = (bank << 16) + 0xC000
        reu[ext_off:ext_off + ext_len] = data[res_len:res_len + ext_len]
(out / "gui_os.reu").write_bytes(reu)
print(f"Wrote {out / 'gui_os.reu'} ({len(reu)} bytes)")
PY

C1541="$(command -v c1541 || true)"
if [ -z "$C1541" ] && [ -x "$HOME/.local/bin/c1541" ]; then
  C1541="$HOME/.local/bin/c1541"
fi
if [ -n "$C1541" ]; then
  echo "Building D64 disk image disk.d64 (14 apps incl. SHEET + keymaps + mouse drivers; WEB/core OS/wlibs live in gui_os.reu, all apps on meatloaf.d81)..."
  rm -f "$OUT_DIR/disk.d64"
  "$C1541" -format "wolin gui,01" d64 "$OUT_DIR/disk.d64" \
    -attach "$OUT_DIR/disk.d64" \
    -write "$OUT_DIR/app_files.prg" "files,p" \
    -write "$OUT_DIR/app_launcher.prg" "launcher,p" \
    -write "$OUT_DIR/app_hello.prg" "hello,p" \
    -write "$OUT_DIR/app_clock.prg" "clock,p" \
    -write "$OUT_DIR/app_notes.prg" "notes,p" \
    -write "$OUT_DIR/app_calc.prg" "calc,p" \
    -write "$OUT_DIR/app_tasks.prg" "tasks,p" \
    -write "$OUT_DIR/app_prefs.prg" "prefs,p" \
    -write "$OUT_DIR/app_timeprefs.prg" "timeprefs,p" \
    -write "$OUT_DIR/app_wifiprefs.prg" "wifiprefs,p" \
    -write "$OUT_DIR/app_write.prg" "write,p" \
    -write "$OUT_DIR/app_sheet.prg" "sheet,p" \
    -write "$OUT_DIR/app_picker.prg" "picker,p" \
    -write "$OUT_DIR/app_bootrun.prg" "start,p" \
    -write "$OUT_DIR/app_devscan.prg" "devscan,p" \
    -write "$OUT_DIR/app_timesync.prg" "timesync,p" \
    -write "$OUT_DIR/STARTUP" "startup,s" \
    -write "$OUT_DIR/keymap_us.prg" "keymap_us,p" \
    -write "$OUT_DIR/keymap_pl.prg" "keymap_pl,p" \
    -write "$OUT_DIR/keymap_de.prg" "keymap_de,p" \
    -write "$OUT_DIR/drv_1351.prg" "m1351,p" \
    -write "$OUT_DIR/drv_joy2.prg" "mjoy2,p" \
    -write "$OUT_DIR/drv_amiga.prg" "mamiga,p" >/dev/null
  echo "Wrote $OUT_DIR/disk.d64"
fi

if [ -n "$C1541" ]; then
  echo "Building D81 disk image meatloaf.d81 (BOOT, KERNEL, SYSFONT, wlibs, GUI_SERVER, drivers, keymaps, apps)..."
  rm -f "$OUT_DIR/meatloaf.d81"
  "$C1541" -format "wolin gui,01" d81 "$OUT_DIR/meatloaf.d81" \
    -attach "$OUT_DIR/meatloaf.d81" \
    -write "$OUT_DIR/boot.prg" "boot,p" \
    -write "$OUT_DIR/kernel.prg" "kernel,p" \
    -write "$OUT_DIR/sysfont.prg" "sysfont,p" \
    -write "$OUT_DIR/guikit.wlib" "guikit,p" \
    -write "$OUT_DIR/ieclib.wlib" "ieclib,p" \
    -write "$OUT_DIR/cliplib.wlib" "cliplib,p" \
    -write "$OUT_DIR/declib.wlib" "declib,p" \
    -write "$OUT_DIR/gui_server.prg" "gui_server,p" \
    -write "$OUT_DIR/keymap_us.prg" "keymap_us,p" \
    -write "$OUT_DIR/keymap_pl.prg" "keymap_pl,p" \
    -write "$OUT_DIR/keymap_de.prg" "keymap_de,p" \
    -write "$OUT_DIR/drv_1351.prg" "m1351,p" \
    -write "$OUT_DIR/drv_joy2.prg" "mjoy2,p" \
    -write "$OUT_DIR/drv_amiga.prg" "mamiga,p" \
    -write "$OUT_DIR/app_hello.prg" "hello,p" \
    -write "$OUT_DIR/app_clock.prg" "clock,p" \
    -write "$OUT_DIR/app_notes.prg" "notes,p" \
    -write "$OUT_DIR/app_calc.prg" "calc,p" \
    -write "$OUT_DIR/app_files.prg" "files,p" \
    -write "$OUT_DIR/app_launcher.prg" "launcher,p" \
    -write "$OUT_DIR/app_tasks.prg" "tasks,p" \
    -write "$OUT_DIR/app_prefs.prg" "prefs,p" \
    -write "$OUT_DIR/app_timeprefs.prg" "timeprefs,p" \
    -write "$OUT_DIR/app_wifiprefs.prg" "wifiprefs,p" \
    -write "$OUT_DIR/app_web.prg" "web,p" \
    -write "$OUT_DIR/app_write.prg" "write,p" \
    -write "$OUT_DIR/app_sheet.prg" "sheet,p" \
    -write "$OUT_DIR/app_picker.prg" "picker,p" \
    -write "$OUT_DIR/app_bootrun.prg" "start,p" \
    -write "$OUT_DIR/app_devscan.prg" "devscan,p" \
    -write "$OUT_DIR/app_timesync.prg" "timesync,p" \
    -write "$OUT_DIR/STARTUP" "startup,s" >/dev/null
  echo "Wrote $OUT_DIR/meatloaf.d81"
fi

# Standalone C64 / Meatloaf deploy folder: all files in one place, loaded by
# BASIC/KERNAL LOAD from device 8 through boot.prg. No REU image or D64 needed.
DEPLOY_DIR="$OUT_DIR/meatloaf"
rm -rf "$DEPLOY_DIR"
mkdir -p "$DEPLOY_DIR"
cp "$OUT_DIR/boot.prg" "$DEPLOY_DIR/BOOT"
cp "$OUT_DIR/kernel.prg" "$DEPLOY_DIR/KERNEL"
cp "$OUT_DIR/sysfont.prg" "$DEPLOY_DIR/SYSFONT"
cp "$OUT_DIR/guikit.wlib" "$DEPLOY_DIR/GUIKIT"
cp "$OUT_DIR/ieclib.wlib" "$DEPLOY_DIR/IECLIB"
cp "$OUT_DIR/cliplib.wlib" "$DEPLOY_DIR/CLIPLIB"
cp "$OUT_DIR/declib.wlib" "$DEPLOY_DIR/DECLIB"
cp "$OUT_DIR/gui_server.prg" "$DEPLOY_DIR/GUI_SERVER"
cp "$OUT_DIR/keymap_us.prg" "$DEPLOY_DIR/KEYMAP_US"
cp "$OUT_DIR/keymap_pl.prg" "$DEPLOY_DIR/KEYMAP_PL"
cp "$OUT_DIR/keymap_de.prg" "$DEPLOY_DIR/KEYMAP_DE"
cp "$OUT_DIR/drv_1351.prg" "$DEPLOY_DIR/M1351"
cp "$OUT_DIR/drv_joy2.prg" "$DEPLOY_DIR/MJOY2"
cp "$OUT_DIR/drv_amiga.prg" "$DEPLOY_DIR/MAMIGA"
cp "$OUT_DIR/app_hello.prg" "$DEPLOY_DIR/HELLO"
cp "$OUT_DIR/app_clock.prg" "$DEPLOY_DIR/CLOCK"
cp "$OUT_DIR/app_notes.prg" "$DEPLOY_DIR/NOTES"
cp "$OUT_DIR/app_calc.prg" "$DEPLOY_DIR/CALC"
cp "$OUT_DIR/app_files.prg" "$DEPLOY_DIR/FILES"
cp "$OUT_DIR/app_launcher.prg" "$DEPLOY_DIR/LAUNCHER"
cp "$OUT_DIR/app_tasks.prg" "$DEPLOY_DIR/TASKS"
cp "$OUT_DIR/app_prefs.prg" "$DEPLOY_DIR/PREFS"
cp "$OUT_DIR/app_timeprefs.prg" "$DEPLOY_DIR/TIMEPREFS"
cp "$OUT_DIR/app_wifiprefs.prg" "$DEPLOY_DIR/WIFIPREFS"
cp "$OUT_DIR/app_web.prg" "$DEPLOY_DIR/WEB"
cp "$OUT_DIR/app_write.prg" "$DEPLOY_DIR/WRITE"
cp "$OUT_DIR/app_sheet.prg" "$DEPLOY_DIR/SHEET"
cp "$OUT_DIR/app_picker.prg" "$DEPLOY_DIR/PICKER"
cp "$OUT_DIR/app_bootrun.prg" "$DEPLOY_DIR/START"
cp "$OUT_DIR/app_devscan.prg" "$DEPLOY_DIR/DEVSCAN"
cp "$OUT_DIR/app_timesync.prg" "$DEPLOY_DIR/TIMESYNC"
cp "$OUT_DIR/STARTUP" "$DEPLOY_DIR/STARTUP"
echo "Wrote $DEPLOY_DIR (BOOT, KERNEL, SYSFONT, GUIKIT, IECLIB, CLIPLIB, DECLIB, GUI_SERVER, KEYMAP_*, M1351/MJOY2/MAMIGA, apps, START, DEVSCAN, TIMESYNC, STARTUP)"

echo ""
echo "Standalone from device 8 (Meatloaf / 1541): copy meatloaf/* to one directory and from BASIC run:"
echo "  LOAD\"BOOT\",8"
echo "  RUN"
echo ""
echo "Done! Run in VICE (loading apps from disk.d64 without KERNAL ROM):"
echo "  x64sc -speed 400 -reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu -drive8type 1541 -drive8truedrive -8 examples/gui_os/disk.d64 -controlport1device 3 -autostartprgmode 1 -autostart examples/gui_os/kernel.prg"
echo "Or instant REU-only boot (no disk wait):"
echo "  x64sc -speed 400 -reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu -drive8type 0 -controlport1device 3 -autostartprgmode 1 -autostart examples/gui_os/kernel.prg"
