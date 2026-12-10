#!/usr/bin/env bash
#
# flip-ext.sh — toggle the Wolin stdlib extension between .wtk and .kt.
#
# Why: wolinc does not care about the suffix (it strips ".wtk"/".ktk" for the
# mangled prefix), but editors and IDEs give real Kotlin highlighting only to
# *.kt. So: flip to .kt while editing, flip back to .wtk for a tracked-in-git
# build that the Makefile and the integration tests understand.
#
#   ./stdlib/flip-ext.sh                 # toggle: .wtk -> .kt, or .kt -> .wtk
#   ./stdlib/flip-ext.sh --to-kt         # force .wtk -> .kt
#   ./stdlib/flip-ext.sh --to-wtk        # force .kt -> .wtk
#   ./stdlib/flip-ext.sh --status        # how many of each, and where
#   ./stdlib/flip-ext.sh -n              # dry run: show, change nothing
#   ./stdlib/flip-ext.sh --refs          # also rewrite path references
#   ./stdlib/flip-ext.sh --dir <path>    # operate on another stdlib root
#
# --refs rewrites the places that spell the stdlib paths out:
#   Makefile, src/main, src/test, examples, reference, README.md, TODO.md
# Every file it changes is first copied to <file>.bak-YYYYmmdd-HHMMSS.
# Historical notes under docs/superpowers are never touched.
#
# Safety: a rename that would overwrite an existing file is skipped and
# reported, never forced. Files tracked by git are moved with `git mv` so
# history follows them; everything else gets a plain `mv`.

set -uo pipefail

PROG=${0##*/}
SELF_DIR=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT=$(cd -- "$SELF_DIR/.." && pwd)

MODE=auto          # auto | to-kt | to-wtk | status
DRY=0
SYNC_REFS=0
TARGET_DIR=$SELF_DIR
STAMP=$(date +%Y%m%d-%H%M%S)

usage() {
    sed -n '3,26p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
    case $1 in
        -h|--help)      usage; exit 0 ;;
        -n|--dry-run)   DRY=1 ;;
        --refs|--sync-refs) SYNC_REFS=1 ;;
        --status)       MODE=status ;;
        --to-kt)        MODE=to-kt ;;
        --to-wtk)       MODE=to-wtk ;;
        --dir)
            [ $# -ge 2 ] || { echo "$PROG: --dir needs a path" >&2; exit 2; }
            TARGET_DIR=$2
            shift
            ;;
        *)
            echo "$PROG: unknown option: $1" >&2
            echo "try: $PROG --help" >&2
            exit 2
            ;;
    esac
    shift
done

[ -d "$TARGET_DIR" ] || { echo "$PROG: not a directory: $TARGET_DIR" >&2; exit 2; }
TARGET_DIR=$(cd -- "$TARGET_DIR" && pwd)

# Collect files with an extension, NUL-safe (paths may contain spaces).
list_ext() {
    find "$TARGET_DIR" -type f -name "*.$1" -print0 | sort -z
}

count_ext() {
    find "$TARGET_DIR" -type f -name "*.$1" -print | wc -l
}

WTK_COUNT=$(count_ext wtk)
KT_COUNT=$(count_ext kt)

if [ "$MODE" = status ]; then
    echo "stdlib root : $TARGET_DIR"
    echo ".wtk files  : $WTK_COUNT"
    echo ".kt  files  : $KT_COUNT"
    [ "$WTK_COUNT" -gt 0 ] && list_ext wtk | tr '\0' '\n' | sed "s|$TARGET_DIR/|  wtk: |"
    [ "$KT_COUNT" -gt 0 ]  && list_ext kt  | tr '\0' '\n' | sed "s|$TARGET_DIR/|  kt : |"
    if [ "$WTK_COUNT" -gt 0 ] && [ "$KT_COUNT" -gt 0 ]; then
        echo "note        : mixed state — plain flip will convert the .wtk half only"
    fi
    exit 0
fi

# Resolve the direction of the flip.
FROM=wtk
TO=kt
case $MODE in
    to-kt)  FROM=wtk; TO=kt ;;
    to-wtk) FROM=kt;  TO=wtk ;;
    auto)
        if [ "$WTK_COUNT" -gt 0 ]; then
            FROM=wtk; TO=kt
        elif [ "$KT_COUNT" -gt 0 ]; then
            FROM=kt; TO=wtk
        else
            echo "$PROG: nothing to flip — no .wtk or .kt files under $TARGET_DIR" >&2
            exit 1
        fi
        ;;
esac

SRC_COUNT=$(count_ext "$FROM")
if [ "$SRC_COUNT" -eq 0 ]; then
    echo "$PROG: no .$FROM files under $TARGET_DIR — nothing to do" >&2
    exit 1
fi

echo "stdlib root : $TARGET_DIR"
echo "direction   : .$FROM -> .$TO   ($SRC_COUNT file(s))"
[ "$DRY" = 1 ] && echo "mode        : DRY RUN — nothing will be renamed"
echo

# Rename one file. Uses `git mv` when the file is tracked, so the rename is
# staged and history follows the path.
RENAMED=0
SKIPPED=0
FAILED=0
RENAMES=()   # from-path, kept for the --refs pass

move_one() {
    local src=$1
    local dst=${src%."$FROM"}.$TO
    local rel=${src#"$TARGET_DIR"/}

    if [ -e "$dst" ]; then
        printf 'SKIP  %-40s (target exists: %s)\n' "$rel" "${dst##*/}"
        SKIPPED=$((SKIPPED + 1))
        return
    fi

    if [ "$DRY" = 1 ]; then
        printf 'would %-40s -> %s\n' "$rel" "${dst##*/}"
        RENAMED=$((RENAMED + 1))
        RENAMES+=("$src")
        return
    fi

    if git -C "$REPO_ROOT" ls-files --error-unmatch -- "$src" >/dev/null 2>&1; then
        if git -C "$REPO_ROOT" mv -- "$src" "$dst"; then
            printf 'git mv %-40s -> %s\n' "$rel" "${dst##*/}"
            RENAMED=$((RENAMED + 1))
            RENAMES+=("$src")
        else
            printf 'FAIL  %-40s (git mv failed)\n' "$rel"
            FAILED=$((FAILED + 1))
        fi
    else
        if mv -- "$src" "$dst"; then
            printf 'mv     %-40s -> %s\n' "$rel" "${dst##*/}"
            RENAMED=$((RENAMED + 1))
            RENAMES+=("$src")
        else
            printf 'FAIL  %-40s (mv failed)\n' "$rel"
            FAILED=$((FAILED + 1))
        fi
    fi
}

while IFS= read -r -d '' f; do
    move_one "$f"
done < <(list_ext "$FROM")

echo
echo "renamed: $RENAMED   skipped: $SKIPPED   failed: $FAILED"

# ---------------------------------------------------------------------------
# Optional: rewrite the path references so the tree stays buildable.
# Only real source/build files are considered; docs/superpowers is history.
# ---------------------------------------------------------------------------
sync_refs() {
    if [ ${#RENAMES[@]} -eq 0 ]; then
        echo "refs        : nothing renamed, nothing to rewrite"
        return
    fi

    # Build patterns from repo-relative paths: that is how the Makefile,
    # the tests and the examples spell the stdlib. An absolute path would
    # never match and the rewrite would silently do nothing.
    local sed_args=() pats=()
    local old new pat
    for old in "${RENAMES[@]}"; do
        pat=${old#"$REPO_ROOT"/}
        new=${pat%."$FROM"}.$TO
        pats+=("$pat")
        # '|' is the s/// delimiter, so only '.' needs escaping here.
        sed_args+=(-e "s|${pat//./\\.}|$new|g")
    done

    local files=()
    [ -f "$REPO_ROOT/Makefile" ] && files+=("$REPO_ROOT/Makefile")
    [ -f "$REPO_ROOT/README.md" ] && files+=("$REPO_ROOT/README.md")
    [ -f "$REPO_ROOT/TODO.md" ] && files+=("$REPO_ROOT/TODO.md")
    local d
    for d in src/main src/test examples reference; do
        [ -d "$REPO_ROOT/$d" ] || continue
        while IFS= read -r -d '' f; do
            files+=("$f")
        done < <(find "$REPO_ROOT/$d" -type f \
                     \( -name '*.kt' -o -name '*.kts' -o -name '*.wtk' -o -name '*.md' \) -print0)
    done

    local changed=0 f hits
    for f in "${files[@]}"; do
        # Only touch files that actually mention one of the renamed paths.
        hits=0
        for pat in "${pats[@]}"; do
            grep -qF -- "$pat" "$f" && { hits=1; break; }
        done
        [ "$hits" = 1 ] || continue

        if [ "$DRY" = 1 ]; then
            printf 'would patch %s\n' "${f#"$REPO_ROOT"/}"
            changed=$((changed + 1))
            continue
        fi

        cp -- "$f" "$f.bak-$STAMP"
        sed -i "${sed_args[@]}" "$f" || { echo "FAIL  patch $f" >&2; continue; }
        printf 'patched     %s  (backup: %s)\n' "${f#"$REPO_ROOT"/}" "${f##*/}.bak-$STAMP"
        changed=$((changed + 1))
    done
    echo "refs        : $changed file(s) patched"
}

if [ "$SYNC_REFS" = 1 ]; then
    sync_refs
else
    echo "refs        : left alone (pass --refs to rewrite Makefile/tests/examples paths)"
fi

echo
if [ "$TO" = kt ]; then
    echo "Now in .kt state: editing/highlighting works, but 'make' and the"
    echo "integration tests still spell out .wtk paths — rerun with --refs,"
    echo "or flip back with '$PROG --to-wtk' before building."
else
    echo "Now in .wtk state: 'make' and the tests are consistent again."
    echo "Remember to rerun with --refs if you had patched them for .kt."
fi

[ "$FAILED" -gt 0 ] && exit 1
[ "$SKIPPED" -gt 0 ] && exit 1
exit 0
