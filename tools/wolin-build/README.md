# wolin-build

Builds one Wolin program from a YAML config. It replaces the per-program
`java -cp ... pl.qus.wolin.driver.MainKt ...` invocation and the
hand-maintained stdlib file list.

The tool does not build the compiler. Build it once with `./gradlew build`
before using `wolin-build`.

## Build and run

```bash
cargo build --release --manifest-path tools/wolin-build/Cargo.toml
tools/wolin-build/target/release/wolin-build examples/pinball/build.yml
```

The output prints the written `.prg` path. The compiler also writes
`<output>.map` beside it.

## Config

```yaml
name: main.kt
linker: ../../stdlib/link/c64-pinball.ld   # optional
output: ../pinball.prg                     # optional
```

| Key | Required | Meaning |
|---|---|---|
| `name` | yes | Entry source file; the one declaring `main()`. Relative to the config file. |
| `linker` | no | Linker script passed with `-T`. Relative to the config file. Mutually exclusive with the OS profiles. |
| `os` | no | Boolean; passes `--os` (legacy REU multitasking OS linker script + `--stack-interp`). |
| `os_kernel` | no | Boolean; passes `--os-kernel` (resident kernel map `$0801-$4FFF`). |
| `os_proc` | no | Boolean; passes `--os-proc` (standalone `.wproc` at `$5000`). |
| `os_proc_hires` | no | Boolean; passes `--os-proc-hires` (hires-UI `.wproc` at `$5000`). |
| `os_gui_kernel` | no | Boolean; passes `--os-gui-kernel` (no-KERNAL hires GUI OS kernel `$0801-$5FFF`). |
| `os_gui_proc` | no | Boolean; passes `--os-gui-proc` (standalone GUI `.wproc` at `$6000`). |
| `stack_interp` | no | Boolean; passes `--stack-interp` (reentrant stack-allocated string interpolation buffers). |
| `output` | no | Output `.prg`. Relative to the config file; absolute paths pass through. Defaults to `<config-dir>/<entry-stem>.prg`. |

Unknown keys are errors. One config builds one program. Several configs may
live in one directory when several sources declare `main()`; each names its
own `name` and `output`.

## What it links

Starting at the entry file, the tool follows `import` declarations:

- An imported package brings in every local and stdlib file of that package.
- The entry file's package brings in every local file of that package.
- An import with no dot is ignored, as the compiler ignores it.
- An unknown package is an error.
- A second file declaring `main()` in the entry package is an error.

Sources are `.wtk` and `.kt` files found recursively under the config
directory, and under the stdlib. Hidden directories are skipped. Because Wolin
resolves same-package declarations without imports, package granularity is
required: stdlib files call each other across files in the same package.

Stdlib files are emitted in the canonical link order; the order affects global
layout and initialisation. Local files are sorted by path.

## Stdlib location

- `WOLIN_STDLIB`, when set, is the stdlib root: the directory containing
  `c64/`, `wolin/`, and `util/`.
- Otherwise `<repo>/stdlib` is used.
- The repo root is the first ancestor of the config directory containing
  `gradlew`.

## Compiler invocation

The tool runs, from the repo root:

```bash
./gradlew -q printClasspath
java -cp <classpath> pl.qus.wolin.driver.MainKt [-T <linker>] <inputs...> -o <output>
```

It verifies that `build/classes/kotlin/main/pl/qus/wolin/driver/MainKt.class`
exists and tells you to run `./gradlew build` if it does not. It never runs
`compileKotlin`.
