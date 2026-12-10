# wolinc build tool (`wolin-build`) — design

Date: 2026-12-10

## Intent

The root `Makefile` does not build the compiler. It builds Wolin programs from
`.wtk` sources by invoking Gradle and then the `wolinc` driver with an explicit
file list. That list is duplicated per example and must be edited by hand when
an example needs another stdlib file.

Replace that job for program builds with a standalone Rust tool. A program
directory carries a YAML config; the tool resolves imports, gets the compiler
classpath, and runs the driver. Example target:

```
tools/wolin-build/target/release/wolin-build examples/pinball/build.yml
```

writes `examples/pinball.prg` and `examples/pinball.prg.map` (pinball sets
`output: ../pinball.prg` to keep the Makefile's path).

The tool assumes a fresh compiler build. It never runs `compileKotlin`; that
stays the job of `./gradlew build`.

## Goals

- Read a small YAML config: entry source file, optional linker script,
  optional output path.
- Resolve the source closure from the entry file: local files in the config's
  directory plus the stdlib.
- Run the compiler as the Makefile does: obtain the runtime classpath from
  `./gradlew -q printClasspath`, then
  `java -cp <classpath> pl.qus.wolin.driver.MainKt ... -o <output>`.
- Locate the stdlib through `WOLIN_STDLIB`, defaulting to `<repo>/stdlib`.
- Give actionable errors for a missing config key, entry file, linker script,
  stdlib, Gradle wrapper, missing compiler classes, or unresolved package.
- Document usage in `tools/wolin-build/README.md`.

## Non-goals

- Building the compiler (`compileKotlin`, `build`). Assumed fresh.
- Watching files, incremental rebuild records, or parallel builds.
- A `clean` task. The compiler overwrites the `.prg` and `.map`.
- Building every config in one invocation.
- Changing or deleting the root `Makefile`.
- Rust archives, symbol maps, `--hires`, `--all-ram`: `-T <script>` covers the
  memory-map variants, and no program config needs the other flags.

## Config format

Any `*.yml` / `*.yaml` path works; `build.yml` is the one-config-per-directory
convention.

```yaml
name: main.wtk
linker: ../../stdlib/link/c64-pinball.ld   # optional
output: ../pinball.prg                     # optional
```

- `name` (required, string): path to the entry source, relative to the config
  file's directory. This is the file declaring `main()`; the directory may hold
  other `main()` files in other packages.
- `linker` (optional, string): linker script, relative to the config file's
  directory. Passed as `-T`.
- `output` (optional, string): `.prg` path, relative to the config file's
  directory; absolute values pass through. Default:
  `<config-dir>/<entry-stem>.prg`. Parent directories are created.
- Unknown keys are an error, to catch typos.

Multiple configs may share a directory; each names its own entry and output.

## Approaches considered

1. **Package closure (chosen).** An imported package brings in every file of
   that package; the entry file's package brings in every local file of that
   package. This matches Wolin's resolution, where an import names a package
   plus a symbol and same-package declarations are visible without imports.
   Stdlib files call across files in one package without imports
   (`io.wtk` calls `peek`, `poke`, `strLen` from other `wolin` files), so
   coarser granularity is required for correctness.
2. **Symbol closure.** Include only the file declaring each imported symbol and
   scan same-package identifier references. More precise, but needs a
   Wolin-aware tokenizer and can silently omit a file when the scan misses a
   reference.
3. **Fixed stdlib list.** Copy the Makefile list and add import closure. Least
   analysis and keeps the duplication this tool exists to remove.

Package closure is simple and safe: an extra package file is dead code that
the linker drops. Measured: pinball built with every `wolin` file stays at
26,094 bytes, the Makefile build's size. Compile time grows slightly; that is
accepted.

## Dependency algorithm

1. Resolve `WOLIN_STDLIB` if set, else `<repo>/stdlib`; canonicalize both. The
   repo root is found by walking up from the config file to the directory
   holding `gradlew`.
2. Scan sources recursively under the config directory (local universe) and
   under the stdlib root (stdlib universe). Sources are files ending in
   `.wtk` or `.kt`; hidden directories are skipped. The `name` file is always
   included even if its extension differs.
3. For each source, extract the `package` declaration and `import`
   declarations. Strip `//` and `/* ... */` comments first. Imports are
   line-oriented: `import a.b.C` and `import a.b.*`.
4. Index package -> files for each universe. A missing `package` declaration
   means package `""`, mirroring the compiler.
5. Seed the queue with every local file whose package equals the entry file's
   package. Local-only seeding prevents a local program package named `wolin`
   from dragging in the whole stdlib. If another seeded file declares a
   top-level `fun main`, fail: the entry package contains a second program;
   give it another package or directory.
6. For every file, for every import:
   - wildcard: package is the prefix before `.*`;
   - named, one or more dots: package is all segments but the last;
   - named, no dot: the compiler ignores it, so the tool ignores it too;
   - unknown package: fail with the importing file and the import text. No
     retry with the full import path; `ImportResolver` splits
     `package.symbol`.
   - add all local and stdlib files of that package, and recurse.
7. Emit inputs deterministically: stdlib files first, then local files, each
   group sorted. Stdlib files are sorted by a **canonical rank list** in the
   tool, matching the Makefile's `STDLIB` order plus the optional libraries:

   ```
   c64/kernal c64/petscii c64/vic c64/cia
   wolin/screen wolin/mem wolin/input wolin/string wolin/io
   util/json c64/dos util/meatloaf
   c64/sid c64/ultimate c64/reu
   wolin/math_int wolin/math_float wolin/heap wolin/reu_heap
   c64/hires_tables c64/hires
   ```

   Files not in the list sort after it by path. This gives the same input
   order as the Makefile for pinball (`STDLIB` + sid, ultimate, reu,
   math_int). The order affects global layout and initialisation.

   The rank list orders files; it does not decide inclusion. Inclusion stays
   dependency-driven.

   `.prg` bytes are not a stable acceptance signal: repeated identical
   compiler invocations produce different bytes with the same 26,094-byte
   size, because the LLVM-MOS LTO backend lays code out nondeterministically.
   Verification checks a successful build, the expected size, and the
   resolved input list instead.

Both extensions are indexed; if a directory holds `foo.wtk` and `foo.kt`, both
join the closure and the compiler reports the duplicate declarations.

Only import edges and package membership are used; no source token analysis
beyond package, import, and top-level `fun main` detection.

## Build execution

From the repo root:

1. `./gradlew -q printClasspath` — capture stdout, take the last non-empty
   line as the classpath.
2. Check `build/classes/kotlin/main/pl/qus/wolin/driver/MainKt.class` exists.
   If not, fail with “compiler not built; run `./gradlew build`”.
3. `java -cp <classpath> pl.qus.wolin.driver.MainKt [-T <absolute linker>]
   <absolute inputs...> -o <absolute output>` — inherit stdio; propagate the
   exit code.

All paths passed to Java are absolute. The compiler resolves `incbin` relative
to each source file, so the working directory does not affect assets. The
compiler writes `<output>.map` itself.

## Errors

Exit 1 with a single `wolin-build: error: ...` line for:

- unreadable or malformed YAML, missing `name`, unknown key;
- entry file or linker script missing;
- no `gradlew` above the config, stdlib root missing, no sources;
- a second `fun main` in the entry package;
- import naming an unknown package;
- compiler classes missing;
- `gradlew` or `java` failing to start.

Compiler diagnostics pass through unchanged; its exit code is propagated.

## Files

- `tools/wolin-build/Cargo.toml`
- `tools/wolin-build/src/main.rs` — CLI, config, scanning, build orchestration;
  split into modules only if it grows past one readable file.
- `tools/wolin-build/README.md` — build, install, config reference, env vars,
  pinball example.
- `examples/pinball/build.yml`

Dependency: `yaml-rust2` (maintained YAML parser). No other crates.

`target/` is added to the root `.gitignore`.

## Verification

- `cargo build --release --manifest-path tools/wolin-build/Cargo.toml`.
- Build pinball with the tool; confirm exit 0, a 26,094-byte `.prg`, and the
  `.map`. Repeated invocations are expected to differ at byte level; do not
  gate on a hash.
- Build `examples/constants` with a temporary config; confirm output naming and
  that a config in `examples/` does not pull `pinball` sources.
- Move `WOLIN_STDLIB` to a wrong path and confirm the error; point it at a copy
  and confirm the build still works.
- Run from another working directory to confirm absolute paths.
- Check `examples/pinball.prg.map` exists.
- Point `name` at a missing file, add an unknown import, add a second `main` in
  the entry package; confirm each error message.
