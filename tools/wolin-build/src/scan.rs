use std::path::{Path, PathBuf};

/// One `import` line. `package` is `None` for an import with no dot, which the
/// compiler ignores.
#[derive(Debug, PartialEq, Eq)]
pub struct Import {
    pub raw: String,
    pub package: Option<String>,
}

#[derive(Debug, PartialEq, Eq)]
pub struct Source {
    pub path: PathBuf,
    pub package: String,
    pub imports: Vec<Import>,
    pub has_main: bool,
}

pub fn scan_source(path: &Path) -> Result<Source, String> {
    let text = std::fs::read_to_string(path)
        .map_err(|e| format!("cannot read {}: {e}", path.display()))?;
    parse_source_text(path, &text)
}

pub fn scan_tree(root: &Path) -> Result<Vec<Source>, String> {
    let mut paths = Vec::new();
    collect_sources(root, &mut paths)?;
    paths.sort();
    paths.iter().map(|p| scan_source(p)).collect()
}

pub fn strip_comments(text: &str) -> String {
    #[derive(Clone, Copy)]
    enum State {
        Normal,
        Line,
        Block,
        Str,
        Char,
    }

    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut state = State::Normal;
    let mut i = 0;
    while i < bytes.len() {
        match state {
            State::Normal => {
                if bytes[i] == b'/' && bytes.get(i + 1) == Some(&b'/') {
                    state = State::Line;
                    out.push(b' ');
                    i += 2;
                } else if bytes[i] == b'/' && bytes.get(i + 1) == Some(&b'*') {
                    state = State::Block;
                    out.push(b' ');
                    i += 2;
                } else if bytes[i] == b'"' {
                    state = State::Str;
                    out.push(bytes[i]);
                    i += 1;
                } else if bytes[i] == b'\'' {
                    state = State::Char;
                    out.push(bytes[i]);
                    i += 1;
                } else {
                    out.push(bytes[i]);
                    i += 1;
                }
            }
            State::Line => {
                if bytes[i] == b'\n' {
                    state = State::Normal;
                    out.push(b'\n');
                } else if bytes[i] != b'\r' {
                    out.push(b' ');
                }
                i += 1;
            }
            State::Block => {
                if bytes[i] == b'*' && bytes.get(i + 1) == Some(&b'/') {
                    state = State::Normal;
                    out.push(b' ');
                    i += 2;
                } else {
                    out.push(if bytes[i] == b'\n' { b'\n' } else { b' ' });
                    i += 1;
                }
            }
            State::Str | State::Char => {
                let quote = if matches!(state, State::Str) { b'"' } else { b'\'' };
                if bytes[i] == b'\\' {
                    out.push(bytes[i]);
                    if let Some(&next) = bytes.get(i + 1) {
                        out.push(next);
                        i += 2;
                    } else {
                        i += 1;
                    }
                } else if bytes[i] == quote {
                    state = State::Normal;
                    out.push(bytes[i]);
                    i += 1;
                } else {
                    out.push(bytes[i]);
                    i += 1;
                }
            }
        }
    }
    String::from_utf8(out).expect("comment stripping preserves UTF-8")
}

fn collect_sources(dir: &Path, out: &mut Vec<PathBuf>) -> Result<(), String> {
    let entries = std::fs::read_dir(dir)
        .map_err(|e| format!("cannot read {}: {e}", dir.display()))?;
    for entry in entries {
        let entry = entry.map_err(|e| format!("cannot read {}: {e}", dir.display()))?;
        let path = entry.path();
        let name = entry.file_name();
        if name.to_string_lossy().starts_with('.') {
            continue;
        }
        let kind = entry
            .file_type()
            .map_err(|e| format!("cannot stat {}: {e}", path.display()))?;
        if kind.is_dir() {
            collect_sources(&path, out)?;
        } else if kind.is_file() {
            let ext = path.extension().and_then(|e| e.to_str());
            if matches!(ext, Some("wtk" | "kt")) {
                out.push(path);
            }
        }
    }
    Ok(())
}

fn parse_source_text(path: &Path, text: &str) -> Result<Source, String> {
    let stripped = strip_comments(text);
    let mut package = String::new();
    let mut imports = Vec::new();
    let mut has_main = false;

    for line in stripped.lines() {
        let trimmed = line.trim_start();
        if let Some(rest) = trimmed.strip_prefix("package ") {
            package = rest
                .split_whitespace()
                .next()
                .unwrap_or("")
                .to_string();
        } else if let Some(rest) = trimmed.strip_prefix("import ") {
            let raw = rest.trim();
            if raw.is_empty() {
                continue;
            }
            let package = if let Some(prefix) = raw.strip_suffix(".*") {
                Some(prefix.to_string())
            } else {
                raw.rfind('.').map(|dot| raw[..dot].to_string())
            };
            imports.push(Import {
                raw: raw.to_string(),
                package,
            });
        }

        if let Some(rest) = line.strip_prefix("fun main") {
            if rest.trim_start().starts_with('(') {
                has_main = true;
            }
        }
    }

    Ok(Source {
        path: path.to_path_buf(),
        package,
        imports,
        has_main,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "wolin-build-scan-{name}-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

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
        let s = parse_source_text(Path::new("a.wtk"), "package p\nimport foo\nfun main() {}\n")
            .unwrap();
        assert_eq!(s.imports[0].package, None);
    }

    #[test]
    fn indented_main_is_not_top_level() {
        let s = parse_source_text(
            Path::new("a.wtk"),
            "package p\nfun f() {\n    fun main() {}\n}\n",
        )
        .unwrap();
        assert!(!s.has_main);
    }

    #[test]
    fn comments_in_strings_are_not_comment_starts() {
        let stripped = strip_comments("val u = \"http://x\" // tail\n");
        assert!(stripped.contains("http://x"));
        assert!(!stripped.contains("tail"));
    }

    #[test]
    fn both_extensions_with_same_stem_are_indexed() {
        let dir = temp_dir("both");
        fs::write(dir.join("x.wtk"), "package a\n").unwrap();
        fs::write(dir.join("x.kt"), "package a\n").unwrap();
        let found = scan_tree(&dir).unwrap();
        assert_eq!(found.len(), 2);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn scan_tree_skips_hidden_dirs_and_other_extensions() {
        let dir = temp_dir("tree");
        fs::write(dir.join("a.wtk"), "package a\n").unwrap();
        fs::write(dir.join("b.kt"), "package b\n").unwrap();
        fs::write(dir.join("note.txt"), "package nope\n").unwrap();
        fs::create_dir_all(dir.join(".hidden")).unwrap();
        fs::write(dir.join(".hidden/c.wtk"), "package c\n").unwrap();

        let found: Vec<PathBuf> = scan_tree(&dir).unwrap().into_iter().map(|s| s.path).collect();
        assert_eq!(found, vec![dir.join("a.wtk"), dir.join("b.kt")]);
        fs::remove_dir_all(dir).unwrap();
    }
}
