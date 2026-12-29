use std::collections::{HashMap, HashSet, VecDeque};
use std::path::{Path, PathBuf};

use crate::scan::Source;

/// Inputs of one build, already ordered for the compiler.
#[derive(Debug, PartialEq, Eq)]
pub struct Closure {
    pub stdlib: Vec<PathBuf>,
    pub local: Vec<PathBuf>,
}

/// Stdlib link order. Files not listed sort after these, by path.
const STDLIB_ORDER: &[&str] = &[
    "c64/kernal.kt",
    "c64/petscii.kt",
    "c64/vic.kt",
    "c64/cia.kt",
    "wolin/screen.kt",
    "wolin/mem.kt",
    "wolin/input.kt",
    "util/screen_code.kt",
    "wolin/string.kt",
    "wolin/strbuf.kt",
    "c64/io/stream.kt",
    "c64/io/file.kt",
    "util/json.kt",
    "c64/io/meatloaf.kt",
    "c64/sid.kt",
    "c64/ultimate.kt",
    "c64/reu.kt",
    "wolin/math_int.kt",
    "wolin/fixdec.kt",
    "wolin/math_float.kt",
    "wolin/heap.kt",
    "wolin/rcstr.kt",
    "wolin/reu_heap.kt",
    "wolin/os/kernel.kt",
    "wolin/os/sync.kt",
    "wolin/os/mailbox.kt",
    "wolin/os/loader.kt",
    "wolin/os/syscall_impl.kt",
    "wolin/os/syscalls.kt",
    "c64/hires_tables.kt",
    "c64/hires.kt",
];

pub fn resolve(
    entry: &Source,
    local: &[Source],
    stdlib: &[Source],
    stdlib_root: &Path,
) -> Result<Closure, String> {
    let mut by_package: HashMap<&str, Vec<&Source>> = HashMap::new();
    for source in local.iter().chain(stdlib) {
        by_package
            .entry(source.package.as_str())
            .or_default()
            .push(source);
    }
    let stdlib_paths: HashSet<&Path> = stdlib.iter().map(|s| s.path.as_path()).collect();

    let mut visited: HashSet<PathBuf> = HashSet::new();
    let mut queue: VecDeque<&Source> = VecDeque::new();

    for source in local.iter().filter(|s| s.package == entry.package) {
        if source.has_main && source.path != entry.path {
            return Err(format!(
                "entry package `{}` also contains {} with main(); give each program its own package or directory",
                entry.package,
                source.path.display()
            ));
        }
        if visited.insert(source.path.clone()) {
            queue.push_back(source);
        }
    }

    while let Some(source) = queue.pop_front() {
        for import in &source.imports {
            let Some(package) = &import.package else {
                continue;
            };
            let Some(files) = by_package.get(package.as_str()) else {
                return Err(format!(
                    "cannot resolve import `{}` in {}: no package `{package}`",
                    import.raw,
                    source.path.display()
                ));
            };
            if files.is_empty() {
                return Err(format!(
                    "cannot resolve import `{}` in {}: no package `{package}`",
                    import.raw,
                    source.path.display()
                ));
            }
            for file in files {
                if visited.insert(file.path.clone()) {
                    queue.push_back(file);
                }
            }
        }
    }

    let mut stdlib_sources = Vec::new();
    let mut local_paths = Vec::new();
    for path in visited {
        if stdlib_paths.contains(path.as_path()) {
            let source = stdlib
                .iter()
                .find(|s| s.path == path)
                .expect("visited stdlib path is in the index");
            stdlib_sources.push(source);
        } else {
            local_paths.push(path);
        }
    }
    local_paths.sort();

    Ok(Closure {
        stdlib: sort_stdlib(&stdlib_sources, stdlib_root),
        local: local_paths,
    })
}

pub fn sort_stdlib(stdlib: &[&Source], root: &Path) -> Vec<PathBuf> {
    let mut keyed: Vec<(usize, PathBuf, PathBuf)> = stdlib
        .iter()
        .map(|source| {
            let rel = source
                .path
                .strip_prefix(root)
                .unwrap_or(&source.path)
                .to_path_buf();
            let rank = STDLIB_ORDER
                .iter()
                .position(|known| rel == Path::new(known))
                .unwrap_or(STDLIB_ORDER.len());
            (rank, rel, source.path.clone())
        })
        .collect();
    keyed.sort();
    keyed.into_iter().map(|(_, _, path)| path).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::scan::Import;

    fn src(path: &str, package: &str, imports: &[&str], has_main: bool) -> Source {
        Source {
            path: PathBuf::from(path),
            package: package.to_string(),
            imports: imports
                .iter()
                .map(|raw| Import {
                    raw: raw.to_string(),
                    package: raw.rfind('.').map(|dot| raw[..dot].to_string()),
                })
                .collect(),
            has_main,
        }
    }

    #[test]
    fn entry_package_pulls_all_local_siblings() {
        let local = [
            src("main.kt", "p", &[], true),
            src("art.kt", "p", &[], false),
        ];
        let c = resolve(&local[0], &local, &[], Path::new("stdlib")).unwrap();
        assert_eq!(
            c.local,
            vec![PathBuf::from("art.kt"), PathBuf::from("main.kt")]
        );
        assert!(c.stdlib.is_empty());
    }

    #[test]
    fn import_pulls_every_file_of_the_package() {
        let entry = src("main.kt", "p", &["c64.vic.Color"], true);
        let stdlib = [
            src("stdlib/c64/vic.kt", "c64.vic", &[], false),
            src("stdlib/c64/vic_extra.kt", "c64.vic", &[], false),
            src("stdlib/c64/sid.kt", "c64.sid", &[], false),
        ];
        let c = resolve(
            &entry,
            std::slice::from_ref(&entry),
            &stdlib,
            Path::new("stdlib"),
        )
        .unwrap();
        assert_eq!(
            c.stdlib,
            vec![
                PathBuf::from("stdlib/c64/vic.kt"),
                PathBuf::from("stdlib/c64/vic_extra.kt")
            ]
        );
    }

    #[test]
    fn wildcard_import_pulls_package() {
        let entry = src("main.kt", "p", &["c64.vic.*"], true);
        let stdlib = [src("stdlib/c64/vic.kt", "c64.vic", &[], false)];
        let c = resolve(
            &entry,
            std::slice::from_ref(&entry),
            &stdlib,
            Path::new("stdlib"),
        )
        .unwrap();
        assert_eq!(c.stdlib, vec![PathBuf::from("stdlib/c64/vic.kt")]);
    }

    #[test]
    fn second_main_in_entry_package_is_an_error() {
        let local = [
            src("a.kt", "p", &[], true),
            src("b.kt", "p", &[], true),
        ];
        let e = resolve(&local[0], &local, &[], Path::new("stdlib")).unwrap_err();
        assert!(e.contains("b.kt") && e.contains("main"));
    }

    #[test]
    fn unknown_package_is_an_error() {
        let entry = src("main.kt", "p", &["no.such.Thing"], true);
        let e = resolve(
            &entry,
            std::slice::from_ref(&entry),
            &[],
            Path::new("stdlib"),
        )
        .unwrap_err();
        assert!(e.contains("no.such"));
    }

    #[test]
    fn stdlib_order_follows_rank_list() {
        let stdlib = [
            src("stdlib/c64/reu.kt", "c64.reu", &[], false),
            src("stdlib/c64/kernal.kt", "c64.kernal", &[], false),
            src("stdlib/c64/sid.kt", "c64.sid", &[], false),
        ];
        let got = sort_stdlib(&stdlib.iter().collect::<Vec<_>>(), Path::new("stdlib"));
        assert_eq!(
            got,
            vec![
                PathBuf::from("stdlib/c64/kernal.kt"),
                PathBuf::from("stdlib/c64/sid.kt"),
                PathBuf::from("stdlib/c64/reu.kt")
            ]
        );
    }
}
