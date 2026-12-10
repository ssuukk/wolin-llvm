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
    "c64/kernal.wtk",
    "c64/petscii.wtk",
    "c64/vic.wtk",
    "c64/cia.wtk",
    "wolin/screen.wtk",
    "wolin/mem.wtk",
    "wolin/input.wtk",
    "wolin/string.wtk",
    "wolin/io.wtk",
    "util/json.wtk",
    "c64/dos.wtk",
    "util/meatloaf.wtk",
    "c64/sid.wtk",
    "c64/ultimate.wtk",
    "c64/reu.wtk",
    "wolin/math_int.wtk",
    "wolin/math_float.wtk",
    "wolin/heap.wtk",
    "wolin/reu_heap.wtk",
    "c64/hires_tables.wtk",
    "c64/hires.wtk",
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
            src("main.wtk", "p", &[], true),
            src("art.wtk", "p", &[], false),
        ];
        let c = resolve(&local[0], &local, &[], Path::new("stdlib")).unwrap();
        assert_eq!(
            c.local,
            vec![PathBuf::from("art.wtk"), PathBuf::from("main.wtk")]
        );
        assert!(c.stdlib.is_empty());
    }

    #[test]
    fn import_pulls_every_file_of_the_package() {
        let entry = src("main.wtk", "p", &["c64.vic.Color"], true);
        let stdlib = [
            src("stdlib/c64/vic.wtk", "c64.vic", &[], false),
            src("stdlib/c64/vic_extra.wtk", "c64.vic", &[], false),
            src("stdlib/c64/sid.wtk", "c64.sid", &[], false),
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
                PathBuf::from("stdlib/c64/vic.wtk"),
                PathBuf::from("stdlib/c64/vic_extra.wtk")
            ]
        );
    }

    #[test]
    fn wildcard_import_pulls_package() {
        let entry = src("main.wtk", "p", &["c64.vic.*"], true);
        let stdlib = [src("stdlib/c64/vic.wtk", "c64.vic", &[], false)];
        let c = resolve(
            &entry,
            std::slice::from_ref(&entry),
            &stdlib,
            Path::new("stdlib"),
        )
        .unwrap();
        assert_eq!(c.stdlib, vec![PathBuf::from("stdlib/c64/vic.wtk")]);
    }

    #[test]
    fn second_main_in_entry_package_is_an_error() {
        let local = [
            src("a.wtk", "p", &[], true),
            src("b.wtk", "p", &[], true),
        ];
        let e = resolve(&local[0], &local, &[], Path::new("stdlib")).unwrap_err();
        assert!(e.contains("b.wtk") && e.contains("main"));
    }

    #[test]
    fn unknown_package_is_an_error() {
        let entry = src("main.wtk", "p", &["no.such.Thing"], true);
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
            src("stdlib/c64/reu.wtk", "c64.reu", &[], false),
            src("stdlib/c64/kernal.wtk", "c64.kernal", &[], false),
            src("stdlib/c64/sid.wtk", "c64.sid", &[], false),
        ];
        let got = sort_stdlib(&stdlib.iter().collect::<Vec<_>>(), Path::new("stdlib"));
        assert_eq!(
            got,
            vec![
                PathBuf::from("stdlib/c64/kernal.wtk"),
                PathBuf::from("stdlib/c64/sid.wtk"),
                PathBuf::from("stdlib/c64/reu.wtk")
            ]
        );
    }
}
