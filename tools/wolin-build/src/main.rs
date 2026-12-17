mod build;
mod config;
mod resolve;
mod scan;

use std::path::{Path, PathBuf};

const USAGE: &str = "usage: wolin-build <build.yml>";

fn main() {
    let mut args = std::env::args_os().skip(1);
    let Some(config_path) = args.next() else {
        eprintln!("{USAGE}");
        std::process::exit(1);
    };
    if config_path == "-h" || config_path == "--help" {
        println!("{USAGE}");
        return;
    }
    if args.next().is_some() {
        eprintln!("{USAGE}");
        std::process::exit(1);
    }

    match run(Path::new(&config_path)) {
        Ok(output) => println!("wolin-build: wrote {}", output.display()),
        Err(error) => {
            eprintln!("wolin-build: error: {error}");
            std::process::exit(1);
        }
    }
}

fn config_base(config_path: &Path) -> Result<PathBuf, String> {
    let base = config_path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    base.canonicalize()
        .map_err(|e| format!("cannot resolve {}: {e}", base.display()))
}

fn normalize_output(output: &Path) -> Result<PathBuf, String> {
    let parent = output
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    std::fs::create_dir_all(parent)
        .map_err(|e| format!("cannot create {}: {e}", parent.display()))?;
    let name = output
        .file_name()
        .ok_or_else(|| format!("output has no file name: {}", output.display()))?;
    Ok(parent
        .canonicalize()
        .map_err(|e| format!("cannot resolve {}: {e}", parent.display()))?
        .join(name))
}

fn run(config_path: &Path) -> Result<PathBuf, String> {
    let text = std::fs::read_to_string(config_path)
        .map_err(|e| format!("cannot read {}: {e}", config_path.display()))?;
    let config = config::parse(&text)?;

    let base = config_base(config_path)?;
    let entry = base.join(&config.name);
    let linker = match &config.linker {
        Some(path) => Some(
            base.join(path)
                .canonicalize()
                .map_err(|e| format!("cannot use linker {}: {e}", path.display()))?,
        ),
        None => None,
    };
    if !entry.is_file() {
        return Err(format!("entry source not found: {}", entry.display()));
    }
    let output = match &config.output {
        Some(path) => base.join(path),
        None => {
            let stem = entry
                .file_stem()
                .ok_or_else(|| format!("entry source has no file name: {}", entry.display()))?;
            let mut output = base.join(stem);
            output.set_extension("prg");
            output
        }
    };
    let output = normalize_output(&output)?;

    let repo = build::find_repo_root(&base)?;
    let stdlib_root = build::stdlib_root(&repo)?;

    let stdlib = scan::scan_tree(&stdlib_root)?;
    let mut local = scan::scan_tree(&base)?;
    if !local.iter().any(|source| source.path == entry) {
        local.push(scan::scan_source(&entry)?);
    }

    let entry_source = local
        .iter()
        .find(|source| source.path == entry)
        .expect("entry source was scanned or added");
    let closure = resolve::resolve(entry_source, &local, &stdlib, &stdlib_root)?;
    let mut inputs = closure.stdlib;
    inputs.extend(closure.local);

    build::check_compiler_classes(&repo)?;
    let classpath = build::compiler_classpath(&repo)?;
    let args = build::compiler_args(
        &classpath,
        linker.as_deref(),
        config.os,
        config.os_kernel,
        config.os_proc,
        config.os_proc_hires,
        config.os_gui_kernel,
        config.os_gui_proc,
        config.stack_interp,
        &inputs,
        &output,
    );
    build::run_compiler(&repo, &args)?;
    Ok(output)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bare_config_filename_uses_current_dir() {
        let base = config_base(Path::new("build.yml")).unwrap();
        assert_eq!(base, std::env::current_dir().unwrap().canonicalize().unwrap());
    }

    #[test]
    fn normalize_output_rejects_path_without_file_name() {
        let e = normalize_output(Path::new("/")).unwrap_err();
        assert!(e.contains("output"));
    }
}
