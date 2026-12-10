# wolinc Build Tool Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A Rust binary that reads `build.yml`, resolves Wolin source packages, and builds the `.prg` exactly as the root Makefile does.

**Architecture:** A standalone Cargo binary at `tools/wolin-build`. Four modules: `config` (YAML), `scan` (package/import extraction), `resolve` (package closure plus canonical stdlib ordering), `build` (repo discovery, classpath, driver invocation). `main.rs` wires them and handles the CLI.

**Tech Stack:** Rust 2021, `yaml-rust2` only.

**Spec:** `docs/superpowers/specs/2026-12-10-wolin-build-tool-design.md`

## Global Constraints

- Compiler is assumed fresh: never run `compileKotlin` or `build`; only `./gradlew -q printClasspath`.
- Stdlib root: `WOLIN_STDLIB` if set, else `<repo>/stdlib`; repo root found by walking up from the config to `gradlew`.
- Config keys: `name` (required), `linker` (optional), `output` (optional); unknown keys are errors; all relative paths are relative to the config's directory.
- Default output: `<config-dir>/<entry-stem>.prg`; create parent directories.
- Sources scanned: `.wtk` and `.kt`, recursively, hidden directories skipped.
- Dependency rule: imported package brings all its local and stdlib files; entry package brings all local files. Second top-level `fun main` in the entry package is an error. Import with no dot is ignored. Unknown import package is an error.
- Stdlib file order is the canonical rank list from the spec, not path order.
- All paths passed to Java are absolute; compiler diagnostics and exit code pass through.
- Never edit the root `Makefile`.

## Review Focus

1. A half-renamed directory holding `foo.wtk` and `foo.kt` indexes both; the compiler reports duplicate declarations.
2. Two top-level `fun main` in the entry package fail before Gradle, naming the second file.
3. `import foo` (no dot) is ignored, while an unknown package fails with the importing file and import text.
4. Missing compiler classes fail with `run ./gradlew build`, not a Java error.
5. Paths with spaces survive as `PathBuf`/`OsString` and reach Java absolute.

---

### Task 1: Cargo scaffold and config parser

**Files:**
- Create: `tools/wolin-build/Cargo.toml`
- Create: `tools/wolin-build/src/main.rs`
- Create: `tools/wolin-build/src/config.rs`

**Interfaces:**
- Produces: `config::Config { name: PathBuf, linker: Option<PathBuf>, output: Option<PathBuf> }`
- Produces: `config::parse(text: &str) -> Result<Config, String>`

- [ ] **Step 1: Create the crate**

```toml
[package]
name = "wolin-build"
version = "0.1.0"
edition = "2021"

[dependencies]
yaml-rust2 = "0.13"
```

`src/main.rs` starts as `fn main() {}` plus `mod config;` so tests compile.

- [ ] **Step 2: Write failing config tests**

In `src/config.rs`:

```rust
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_required_and_optional_keys() {
        let c = parse("name: main.wtk\nlinker: ../link.ld\noutput: ../out.prg\n").unwrap();
        assert_eq!(c.name, PathBuf::from("main.wtk"));
        assert_eq!(c.linker, Some(PathBuf::from("../link.ld")));
        assert_eq!(c.output, Some(PathBuf::from("../out.prg")));
    }

    #[test]
    fn missing_name_is_an_error() {
        assert!(parse("linker: x.ld\n").unwrap_err().contains("name"));
    }

    #[test]
    fn unknown_key_is_an_error() {
        assert!(parse("name: a.wtk\nbogus: 1\n").unwrap_err().contains("bogus"));
    }

    #[test]
    fn non_scalar_value_is_an_error() {
        assert!(parse("name:\n  nested: x\n").unwrap_err().contains("name"));
    }
}
```

- [ ] **Step 3: Run tests to verify they fail**

Run: `cargo test --manifest-path tools/wolin-build/Cargo.toml config::`
Expected: FAIL, `parse` is not defined.

- [ ] **Step 4: Implement `parse`**

Use `YamlLoader::load_from_str`; require exactly one document. Take `doc.as_hash()`; for each key call `as_str()` so a mapping/list value fails. `name` is required and non-empty; `linker`/`output` accept null as absent.

- [ ] **Step 5: Verify**

Run: `cargo test --manifest-path tools/wolin-build/Cargo.toml config::`
Expected: 4 passed.

- [ ] **Step 6: Commit**

```bash
git add tools/wolin-build/Cargo.toml tools/wolin-build/src/main.rs tools/wolin-build/src/config.rs
git commit -m "feat(build): scaffold wolin-build and parse build.yml"
```

---

### Task 2: Source scanner

**Files:**
- Create: `tools/wolin-build/src/scan.rs`
- Modify: `tools/wolin-build/src/main.rs` (add `mod scan;`)

**Interfaces:**
- Produces: `scan::Import { raw: String, package: Option<String> }` — `None` means the import has no dot and is ignored.
- Produces: `scan::Source { path: PathBuf, package: String, imports: Vec<Import>, has_main: bool }`
- Produces: `scan::scan_source(path: &Path) -> Result<Source, String>`
- Produces: `scan::scan_tree(root: &Path) -> Result<Vec<Source>, String>`
- Produces: `scan::strip_comments(text: &str) -> String`

- [ ] **Step 1: Write failing scanner tests**

```rust
#[test]
fn extracts_package_imports_and_main() {
    let text = r#"
package demo.pinball

// import ignored.Thing
import c64.vic.*
import c64.vic.Color
import wolin.poke
/* import gone.*;
   still gone */
fun main() {
}
"#;
    let s = parse_source_text(Path::new("main.wtk"), text).unwrap();
    assert_eq!(s.package, "demo.pinball");
    assert_eq!(s.imports[0].package.as_deref(), Some("c64.vic"));
    assert_eq!(s.imports[1].package.as_deref(), Some("c64.vic"));
    assert_eq!(s.imports[2].package.as_deref(), Some("wolin"));
    assert!(s.has_main);
}

#[test]
fn import_without_dot_is_ignored() {
    let s = parse_source_text(Path::new("a.wtk"), "package p\nimport foo\nfun main() {}\n").unwrap();
    assert_eq!(s.imports[0].package, None);
}

#[test]
fn indented_main_is_not_top_level() {
    let s = parse_source_text(Path::new("a.wtk"), "package p\nfun f() {\n    fun main() {}\n}\n").unwrap();
    assert!(!s.has_main);
}

#[test]
fn scan_tree_skips_hidden_dirs_and_other_extensions() {
    // temp dir with a.wtk, b.kt, note.txt, .hidden/c.wtk
    // assert returned paths are exactly a.wtk and b.kt, sorted
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `cargo test --manifest-path tools/wolin-build/Cargo.toml scan::`
Expected: FAIL, functions not defined.

- [ ] **Step 3: Implement comment stripping and parsing**

`strip_comments` handles `//` to end of line and `/* ... */`, replacing removed text with spaces/newlines so line numbers survive. Parse per line on the stripped text: trim; `package X`; `import X`; `^fun main\s*\(` for `has_main`. Import with `.*` → package prefix; otherwise everything before the last dot; no dot → `package: None`. Store `raw` as the imported path.

`scan_tree` walks with `std::fs::read_dir`, skips names starting with `.`, recurses directories, and accepts extension `wtk` or `kt` (case-sensitive). Sort results by path.

- [ ] **Step 4: Verify**

Run: `cargo test --manifest-path tools/wolin-build/Cargo.toml scan::`
Expected: 4 passed.

- [ ] **Step 5: Commit**

```bash
git add tools/wolin-build/src/scan.rs tools/wolin-build/src/main.rs
git commit -m "feat(build): scan wolin sources for packages and imports"
```

---

### Task 3: Package closure and canonical ordering

**Files:**
- Create: `tools/wolin-build/src/resolve.rs`
- Modify: `tools/wolin-build/src/main.rs` (add `mod resolve;`)

**Interfaces:**
- Consumes: `scan::Source`, `scan::Import`.
- Produces: `resolve::Closure { stdlib: Vec<PathBuf>, local: Vec<PathBuf> }`
- Produces: `resolve::resolve(entry: &Source, local: &[Source], stdlib: &[Source], stdlib_root: &Path) -> Result<Closure, String>`
- Produces: `resolve::sort_stdlib(stdlib: &[Source], root: &Path) -> Vec<PathBuf>`

- [ ] **Step 1: Write failing resolver tests**

Build `Source` values in memory (no files):

```rust
fn src(path: &str, pkg: &str, imports: &[&str], main: bool) -> Source { ... }

#[test]
fn entry_package_pulls_all_local_siblings() {
    let local = [src("main.wtk", "p", &[], true), src("art.wtk", "p", &[], false)];
    let c = resolve(&local[0], &local, &[], Path::new("stdlib")).unwrap();
    assert_eq!(c.local, vec![PathBuf::from("art.wtk"), PathBuf::from("main.wtk")]);
}

#[test]
fn import_pulls_every_file_of_the_package() {
    let entry = src("main.wtk", "p", &["c64.vic.Color"], true);
    let stdlib = [
        src("vic.wtk", "c64.vic", &[], false),
        src("vic_extra.wtk", "c64.vic", &[], false),
        src("sid.wtk", "c64.sid", &[], false),
    ];
    let c = resolve(&entry, std::slice::from_ref(&entry), &stdlib, Path::new("stdlib")).unwrap();
    assert_eq!(c.stdlib, vec![PathBuf::from("vic_extra.wtk"), PathBuf::from("vic.wtk")]);
}

#[test]
fn second_main_in_entry_package_is_an_error() {
    let local = [src("a.wtk", "p", &[], true), src("b.wtk", "p", &[], true)];
    let e = resolve(&local[0], &local, &[], Path::new("stdlib")).unwrap_err();
    assert!(e.contains("b.wtk") && e.contains("main"));
}

#[test]
fn unknown_package_is_an_error() {
    let entry = src("main.wtk", "p", &["no.such.Thing"], true);
    let e = resolve(&entry, std::slice::from_ref(&entry), &[], Path::new("stdlib")).unwrap_err();
    assert!(e.contains("no.such"));
}

#[test]
fn stdlib_order_follows_rank_list() {
    let stdlib = [src("c64/reu.wtk", "c64.reu", &[], false),
                  src("c64/kernal.wtk", "c64.kernal", &[], false),
                  src("c64/sid.wtk", "c64.sid", &[], false)];
    let got = sort_stdlib(&stdlib, Path::new("stdlib"));
    assert_eq!(got, vec![PathBuf::from("c64/kernal.wtk"),
                         PathBuf::from("c64/sid.wtk"),
                         PathBuf::from("c64/reu.wtk")]);
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `cargo test --manifest-path tools/wolin-build/Cargo.toml resolve::`
Expected: FAIL, functions not defined.

- [ ] **Step 3: Implement closure**

BFS over `Source.path`. Seed with local sources whose package equals `entry.package`; if any non-entry seeded source has `has_main`, return the second-main error. For every queued source and every import with `Some(pkg)`, collect local + stdlib files of that package; if none, return `cannot resolve import '<raw>' in <path>: no package '<pkg>'`. Push unseen files.

Partition visited paths: `path.starts_with(stdlib_root)` → stdlib, else local. Sort stdlib with the rank list (files outside the list after, by relative path); local sorted by path.

Rank list constant, relative to the stdlib root:

```rust
const STDLIB_ORDER: &[&str] = &[
    "c64/kernal.wtk", "c64/petscii.wtk", "c64/vic.wtk", "c64/cia.wtk",
    "wolin/screen.wtk", "wolin/mem.wtk", "wolin/input.wtk",
    "wolin/string.wtk", "wolin/io.wtk", "util/json.wtk",
    "c64/dos.wtk", "util/meatloaf.wtk",
    "c64/sid.wtk", "c64/ultimate.wtk", "c64/reu.wtk",
    "wolin/math_int.wtk", "wolin/math_float.wtk",
    "wolin/heap.wtk", "wolin/reu_heap.wtk",
    "c64/hires_tables.wtk", "c64/hires.wtk",
];
```

Extend later if stdlib grows; unmatched files sort last by path.

- [ ] **Step 4: Verify**

Run: `cargo test --manifest-path tools/wolin-build/Cargo.toml resolve::`
Expected: 5 passed.

- [ ] **Step 5: Commit**

```bash
git add tools/wolin-build/src/resolve.rs tools/wolin-build/src/main.rs
git commit -m "feat(build): resolve package closure and order stdlib inputs"
```

---

### Task 4: Build execution and CLI

**Files:**
- Create: `tools/wolin-build/src/build.rs`
- Modify: `tools/wolin-build/src/main.rs`

**Interfaces:**
- Produces: `build::find_repo_root(start: &Path) -> Result<PathBuf, String>`
- Produces: `build::stdlib_root(repo: &Path) -> Result<PathBuf, String>`
- Produces: `build::compiler_classpath(repo: &Path) -> Result<String, String>`
- Produces: `build::check_compiler_classes(repo: &Path) -> Result<(), String>`
- Produces: `build::compiler_args(classpath: &str, linker: Option<&Path>, inputs: &[PathBuf], output: &Path) -> Vec<OsString>`
- Produces: `build::run_compiler(repo: &Path, args: &[OsString]) -> Result<(), String>`
- Produces: `run(config_path: &Path) -> Result<PathBuf, String>` in `main.rs`

- [ ] **Step 1: Write failing tests**

```rust
#[test]
fn finds_repo_root_by_gradlew() {
    // temp/a/b; touch temp/gradlew; find_repo_root(temp/a/b) == temp
}

#[test]
fn missing_gradlew_is_an_error() {
    // empty temp dir; error mentions gradlew
}

#[test]
fn compiler_args_are_exact_and_absolute() {
    let args = compiler_args("/cp", Some(Path::new("/l.ld")),
                             &[PathBuf::from("/a/main.wtk")], Path::new("/out.prg"));
    let got: Vec<String> = args.iter().map(|a| a.to_string_lossy().into()).collect();
    assert_eq!(got, vec!["-cp", "/cp", "pl.qus.wolin.driver.MainKt",
                         "-T", "/l.ld", "/a/main.wtk", "-o", "/out.prg"]);
}

#[test]
fn last_nonempty_classpath_line_wins() {
    assert_eq!(last_nonempty_line("warning\n/a:/b\n\n"), Some("/a:/b".into()));
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `cargo test --manifest-path tools/wolin-build/Cargo.toml build::`
Expected: FAIL, functions not defined.

- [ ] **Step 3: Implement build helpers**

- `find_repo_root`: walk ancestors, return the first containing `gradlew`; error "no gradlew found above <start>".
- `stdlib_root`: `std::env::var_os("WOLIN_STDLIB")`; if set, canonicalize and require a directory; else `repo/stdlib`, require a directory. Error names both.
- `compiler_classpath`: run `./gradlew -q printClasspath` with `current_dir(repo)`, capture output; on non-zero include stderr; return `last_nonempty_line(stdout)` or error.
- `check_compiler_classes`: require `<repo>/build/classes/kotlin/main/pl/qus/wolin/driver/MainKt.class`; else "compiler not built; run `./gradlew build`".
- `compiler_args`: build `-cp`, classpath, driver class, optional `-T <linker>`, inputs, `-o`, output. Convert with `OsString`, absolute paths supplied by the caller.
- `run_compiler`: spawn `java` with inherited stdio and `current_dir(repo)`; map spawn errors and non-zero status to `Err`.

- [ ] **Step 4: Wire `run` and CLI**

`run`: parse config; `base = config_path.parent()`; resolve `name`, `linker`, `output` (absolute `/` untouched); default output `base/<entry-stem>.prg`; `create_dir_all(output.parent())`. `find_repo_root`, `stdlib_root`. Scan stdlib and base; if the entry path is absent from the local scan (extension differs), scan it directly and add it. `resolve`, then `check_compiler_classes`, `compiler_classpath`, `compiler_args`, `run_compiler`. Return the output path.

`main`: `--help`/`-h` prints usage; exactly one positional config path; success prints `wolin-build: wrote <path>`; errors print `wolin-build: error: <msg>` to stderr and exit 1.

- [ ] **Step 5: Verify unit tests**

Run: `cargo test --manifest-path tools/wolin-build/Cargo.toml`
Expected: all tests pass.

- [ ] **Step 6: Commit**

```bash
git add tools/wolin-build/src/build.rs tools/wolin-build/src/main.rs
git commit -m "feat(build): run the wolinc driver from a build config"
```

---

### Task 5: Pinball config, docs, end-to-end verification

**Files:**
- Create: `examples/pinball/build.yml`
- Create: `tools/wolin-build/README.md`
- Modify: `.gitignore`

- [ ] **Step 1: Add the pinball config**

```yaml
name: main.wtk
linker: ../../stdlib/link/c64-pinball.ld
output: ../pinball.prg
```

- [ ] **Step 2: Add `target/` to `.gitignore`**

Append under build output: `target/`.

- [ ] **Step 3: Write `tools/wolin-build/README.md`**

Cover: what it replaces; build (`cargo build --release --manifest-path tools/wolin-build/Cargo.toml`); run (`tools/wolin-build/target/release/wolin-build examples/pinball/build.yml`); config keys with defaults; dependency rule (packages, same-package seeding, `.wtk`/`.kt`, unknown import errors); `WOLIN_STDLIB`; repo-root discovery; assumption that the compiler is fresh (`./gradlew build` manually); outputs (`.prg` + `.map`); note the root Makefile is untouched.

- [ ] **Step 4: Build and run end to end**

Run: `cargo build --release --manifest-path tools/wolin-build/Cargo.toml`
Then: `tools/wolin-build/target/release/wolin-build examples/pinball/build.yml`
Expected: exit 0; `examples/pinball.prg` and `examples/pinball.prg.map` exist.

- [ ] **Step 5: Compare size with the Makefile-known output**

The compiler is not byte-deterministic: repeated identical invocations produce different `.prg` hashes at the same size (verified during implementation). Check the size instead: `stat -c %s examples/pinball.prg`.
Expected: `26094`. Run the tool twice; both runs must succeed and produce 26094 bytes. Do not gate on a hash.

- [ ] **Step 6: Error-path checks**

- `WOLIN_STDLIB=/nonexistent` → error naming the path.
- Run from `/tmp` with the absolute config path → same successful output.
- Temporarily point `name` at `missing.wtk` → error naming the file (revert afterwards).
- Add `import no.such.Thing` to a scratch copy in `/tmp` with its own config → error naming the import.

- [ ] **Step 7: Commit**

```bash
git add examples/pinball/build.yml tools/wolin-build/README.md .gitignore
git commit -m "docs(build): document wolin-build and add pinball config"
```

---

## Self-Review

- Spec coverage: config keys, package closure, second-main error, import rules, canonical ordering, env var, repo discovery, classpath, class check, absolute paths, errors, README, pinball config, gitignore — every section maps to Tasks 1–5.
- Ordering risk is pinned by Task 5's size/input-order check; byte hashes are not stable.
- Type names in later tasks match earlier definitions (`Source`, `Import`, `Closure`).
