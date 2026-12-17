use std::path::PathBuf;

/// The keys `build.yml` may contain.
#[derive(Debug, PartialEq, Eq)]
pub struct Config {
    pub name: PathBuf,
    pub linker: Option<PathBuf>,
    pub output: Option<PathBuf>,
    pub os: bool,
    pub os_kernel: bool,
    pub os_proc: bool,
    pub os_proc_hires: bool,
    pub os_gui_kernel: bool,
    pub os_gui_proc: bool,
    pub stack_interp: bool,
}

pub fn parse(text: &str) -> Result<Config, String> {
    let docs = yaml_rust2::YamlLoader::load_from_str(text)
        .map_err(|e| format!("invalid YAML: {e}"))?;
    if docs.len() != 1 {
        return Err(format!(
            "config must be a single YAML document, found {}",
            docs.len()
        ));
    }
    let doc = &docs[0];
    let map = doc
        .as_hash()
        .ok_or_else(|| "config must be a mapping".to_string())?;

    let mut name = None;
    let mut linker = None;
    let mut output = None;
    let mut os = false;
    let mut os_kernel = false;
    let mut os_proc = false;
    let mut os_proc_hires = false;
    let mut os_gui_kernel = false;
    let mut os_gui_proc = false;
    let mut stack_interp = false;
    for (key, value) in map {
        let key = key
            .as_str()
            .ok_or_else(|| "config keys must be strings".to_string())?;
        match key {
            "name" | "linker" | "output" => {
                let value = match value {
                    yaml_rust2::Yaml::String(s) => Some(s.clone()),
                    yaml_rust2::Yaml::Null => None,
                    _ => return Err(format!("`{key}` must be a string")),
                };
                match key {
                    "name" => name = value,
                    "linker" => linker = value,
                    "output" => output = value,
                    _ => unreachable!(),
                }
            }
            "os" | "os_kernel" | "os_proc" | "os_proc_hires" | "os_gui_kernel"
            | "os_gui_proc" | "stack_interp" => {
                let b = match value {
                    yaml_rust2::Yaml::Boolean(b) => *b,
                    yaml_rust2::Yaml::Null => false,
                    _ => return Err(format!("`{key}` must be a boolean")),
                };
                match key {
                    "os" => os = b,
                    "os_kernel" => os_kernel = b,
                    "os_proc" => os_proc = b,
                    "os_proc_hires" => os_proc_hires = b,
                    "os_gui_kernel" => os_gui_kernel = b,
                    "os_gui_proc" => os_gui_proc = b,
                    _ => stack_interp = b,
                }
            }
            other => return Err(format!("unknown key `{other}`")),
        }
    }

    let profiles = [
        os,
        os_kernel,
        os_proc,
        os_proc_hires,
        os_gui_kernel,
        os_gui_proc,
    ]
    .iter()
    .filter(|&&b| b)
    .count()
        + usize::from(linker.is_some());
    if profiles > 1 {
        return Err(
            "`os`, `os_kernel`, `os_proc`, `os_proc_hires`, `os_gui_kernel`, `os_gui_proc`, and `linker` are mutually exclusive"
                .to_string(),
        );
    }

    let name = name
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "missing `name`".to_string())?;
    Ok(Config {
        name: PathBuf::from(name),
        linker: linker.map(PathBuf::from),
        output: output.map(PathBuf::from),
        os,
        os_kernel,
        os_proc,
        os_proc_hires,
        os_gui_kernel,
        os_gui_proc,
        stack_interp,
    })
}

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
    fn multiple_documents_are_an_error() {
        let e = parse("name: a.wtk\n---\nname: b.wtk\n").unwrap_err();
        assert!(e.contains("single") || e.contains("document"));
    }

    #[test]
    fn non_scalar_value_is_an_error() {
        assert!(parse("name:\n  nested: x\n").unwrap_err().contains("name"));
    }

    #[test]
    fn parses_os_and_stack_interp_booleans() {
        let c = parse("name: main.kt\nos: true\n").unwrap();
        assert!(c.os);
        assert!(!c.stack_interp);
        let c2 = parse("name: main.kt\nstack_interp: true\n").unwrap();
        assert!(!c2.os);
        assert!(c2.stack_interp);
        assert!(parse("name: main.kt\nos: true\nlinker: x.ld\n")
            .unwrap_err()
            .contains("mutually exclusive"));
    }
}
