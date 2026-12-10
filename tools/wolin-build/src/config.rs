use std::path::PathBuf;

/// The keys `build.yml` may contain.
#[derive(Debug, PartialEq, Eq)]
pub struct Config {
    pub name: PathBuf,
    pub linker: Option<PathBuf>,
    pub output: Option<PathBuf>,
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
    for (key, value) in map {
        let key = key
            .as_str()
            .ok_or_else(|| "config keys must be strings".to_string())?;
        let value = match value {
            yaml_rust2::Yaml::String(s) => Some(s.clone()),
            yaml_rust2::Yaml::Null => None,
            _ => return Err(format!("`{key}` must be a string")),
        };
        match key {
            "name" => name = value,
            "linker" => linker = value,
            "output" => output = value,
            other => return Err(format!("unknown key `{other}`")),
        }
    }

    let name = name
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "missing `name`".to_string())?;
    Ok(Config {
        name: PathBuf::from(name),
        linker: linker.map(PathBuf::from),
        output: output.map(PathBuf::from),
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
}
