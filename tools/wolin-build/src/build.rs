use std::ffi::OsString;
use std::path::{Path, PathBuf};

pub fn find_repo_root(start: &Path) -> Result<PathBuf, String> {
    for dir in start.ancestors() {
        if dir.join("gradlew").is_file() {
            return Ok(dir.to_path_buf());
        }
    }
    Err(format!("no gradlew found above {}", start.display()))
}

pub fn stdlib_root(repo: &Path) -> Result<PathBuf, String> {
    let candidate = match std::env::var_os("WOLIN_STDLIB") {
        Some(value) => PathBuf::from(value),
        None => repo.join("stdlib"),
    };
    let root = candidate
        .canonicalize()
        .map_err(|e| format!("cannot use stdlib {}: {e}", candidate.display()))?;
    if !root.is_dir() {
        return Err(format!("stdlib is not a directory: {}", root.display()));
    }
    Ok(root)
}

pub fn compiler_classpath(repo: &Path) -> Result<String, String> {
    let output = std::process::Command::new("./gradlew")
        .args(["-q", "printClasspath"])
        .current_dir(repo)
        .output()
        .map_err(|e| format!("cannot run ./gradlew printClasspath: {e}"))?;
    if !output.status.success() {
        return Err(format!(
            "./gradlew printClasspath failed: {}{}",
            String::from_utf8_lossy(&output.stdout).trim(),
            String::from_utf8_lossy(&output.stderr).trim()
        ));
    }
    last_nonempty_line(&String::from_utf8_lossy(&output.stdout))
        .ok_or_else(|| "./gradlew printClasspath printed no classpath".to_string())
}

pub fn check_compiler_classes(repo: &Path) -> Result<(), String> {
    let main = repo.join("build/classes/kotlin/main/pl/qus/wolin/driver/MainKt.class");
    if main.is_file() {
        Ok(())
    } else {
        Err(format!(
            "compiler not built (missing {}); run `./gradlew build`",
            main.display()
        ))
    }
}

pub fn compiler_args(
    classpath: &str,
    linker: Option<&Path>,
    os: bool,
    os_kernel: bool,
    os_proc: bool,
    os_proc_hires: bool,
    os_gui_kernel: bool,
    os_gui_proc: bool,
    stack_interp: bool,
    inputs: &[PathBuf],
    output: &Path,
) -> Vec<OsString> {
    let mut args: Vec<OsString> = vec![
        "-cp".into(),
        classpath.into(),
        "pl.qus.wolin.driver.MainKt".into(),
    ];
    if os {
        args.push("--os".into());
    } else if os_kernel {
        args.push("--os-kernel".into());
    } else if os_proc {
        args.push("--os-proc".into());
    } else if os_proc_hires {
        args.push("--os-proc-hires".into());
    } else if os_gui_kernel {
        args.push("--os-gui-kernel".into());
    } else if os_gui_proc {
        args.push("--os-gui-proc".into());
    } else if let Some(linker) = linker {
        args.push("-T".into());
        args.push(linker.into());
    }
    let any_os = os || os_kernel || os_proc || os_proc_hires || os_gui_kernel || os_gui_proc;
    if stack_interp && !any_os {
        args.push("--stack-interp".into());
    }
    args.extend(inputs.iter().map(Into::into));
    args.push("-o".into());
    args.push(output.into());
    args
}

pub fn run_compiler(repo: &Path, args: &[OsString]) -> Result<(), String> {
    let status = std::process::Command::new("java")
        .args(args)
        .current_dir(repo)
        .status()
        .map_err(|e| format!("cannot run java: {e}"))?;
    if status.success() {
        Ok(())
    } else {
        Err(format!("compiler failed ({status})"))
    }
}

fn last_nonempty_line(text: &str) -> Option<String> {
    text.lines()
        .rev()
        .find(|line| !line.trim().is_empty())
        .map(|line| line.trim().to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "wolin-build-build-{name}-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn finds_repo_root_by_gradlew() {
        let root = temp_dir("root");
        fs::write(root.join("gradlew"), "").unwrap();
        let nested = root.join("a/b");
        fs::create_dir_all(&nested).unwrap();
        assert_eq!(find_repo_root(&nested).unwrap(), root);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn missing_gradlew_is_an_error() {
        let dir = temp_dir("nogradle");
        let e = find_repo_root(&dir).unwrap_err();
        assert!(e.contains("gradlew"));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn compiler_args_are_exact_and_absolute() {
        let args = compiler_args(
            "/cp",
            Some(Path::new("/l.ld")),
            false,
            false,
            false,
            false,
            false,
            false,
            false,
            &[PathBuf::from("/a dir/main.wtk")],
            Path::new("/out dir/out.prg"),
        );
        let got: Vec<String> = args
            .iter()
            .map(|a| a.to_string_lossy().into_owned())
            .collect();
        assert_eq!(
            got,
            vec![
                "-cp",
                "/cp",
                "pl.qus.wolin.driver.MainKt",
                "-T",
                "/l.ld",
                "/a dir/main.wtk",
                "-o",
                "/out dir/out.prg"
            ]
        );
    }

    #[test]
    fn missing_compiler_classes_is_clear() {
        let dir = temp_dir("noclasses");
        let e = check_compiler_classes(&dir).unwrap_err();
        assert!(e.contains("./gradlew build"));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn last_nonempty_classpath_line_wins() {
        assert_eq!(
            last_nonempty_line("warning\n/a:/b\n\n"),
            Some("/a:/b".into())
        );
    }
}
