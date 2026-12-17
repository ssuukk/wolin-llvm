#!/bin/sh
set -e

BRIDGE_DIR="$(cd "$(dirname "$0")" && pwd)"
BUILD_DIR="$BRIDGE_DIR/build"
mkdir -p "$BUILD_DIR"

# Locate newest rust-mos rustc and llvm-mos SDK mos-c64-clang / llvm-ar.
RUST_MOS_ROOT="${RUST_MOS_ROOT:-$HOME/.local/share/rust-mos}"
if [ -z "$MOS_RUSTC" ]; then
    MOS_RUSTC="$(ls -d "$RUST_MOS_ROOT"/v*/bin/rustc 2>/dev/null | sort -V | tail -n 1)"
fi
if [ -z "$MOS_CC" ]; then
    MOS_CC="$(ls -d "$RUST_MOS_ROOT"/sdk-*/bin/mos-c64-clang 2>/dev/null | sort -V | tail -n 1)"
fi
if [ -z "$MOS_RUSTC" ] || [ ! -x "$MOS_RUSTC" ]; then
    echo "error: mos rustc not found under $RUST_MOS_ROOT (set MOS_RUSTC)" >&2
    exit 1
fi
if [ -z "$MOS_CC" ] || [ ! -x "$MOS_CC" ]; then
    echo "error: mos-c64-clang not found under $RUST_MOS_ROOT (set MOS_CC)" >&2
    exit 1
fi
LLVM_AR="$(dirname "$MOS_CC")/llvm-ar"

echo "Compiling lib.rs with $MOS_RUSTC..."
"$MOS_RUSTC" \
    --target mos-c64-none \
    --crate-type staticlib \
    -C opt-level=z \
    --emit=obj \
    -o "$BUILD_DIR/iec_rust.o" \
    "$BRIDGE_DIR/src/lib.rs"

echo "Assembling 6502 IEC + JiffyDOS cores with $MOS_CC..."
"$MOS_CC" -c "$BRIDGE_DIR/src/iec.s" -I "$BRIDGE_DIR/src" -Wa,--defsym,JIFFYDOS=1 -o "$BUILD_DIR/iec.o"
"$MOS_CC" -c "$BRIDGE_DIR/src/jiffy.s" -I "$BRIDGE_DIR/src" -o "$BUILD_DIR/jiffy.o"
"$MOS_CC" -c "$BRIDGE_DIR/src/irq_glue.s" -o "$BUILD_DIR/irq_glue.o"

ARCHIVE="$BRIDGE_DIR/libc64_iec_bridge.a"
rm -f "$ARCHIVE"
"$LLVM_AR" rcs "$ARCHIVE" \
    "$BUILD_DIR/iec_rust.o" \
    "$BUILD_DIR/iec.o" \
    "$BUILD_DIR/jiffy.o" \
    "$BUILD_DIR/irq_glue.o"

echo "Built $ARCHIVE ($(wc -c < "$ARCHIVE") bytes)"
