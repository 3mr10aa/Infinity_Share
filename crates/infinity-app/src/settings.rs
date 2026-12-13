//! Persisted user settings (settings.json in the data dir).
//! Theme/language are UI concerns; alias/inbox/localsend are applied to
//! the running node immediately and re-applied on the next start.

use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Settings {
    /// "dark" | "light" | "system"
    pub theme: String,
    pub language: String,
    pub alias: Option<String>,
    pub inbox: Option<String>,
    pub localsend: bool,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            theme: "dark".into(),
            language: "ar".into(),
            alias: None,
            inbox: None,
            localsend: false,
        }
    }
}

impl Settings {
    pub fn load(data_dir: &Path) -> Self {
        let path = data_dir.join("settings.json");
        let mut s: Self = fs::read(&path)
            .ok()
            .and_then(|b| serde_json::from_slice(&b).ok())
            .unwrap_or_default();
        s.sanitize();
        s
    }

    pub fn save(&self, data_dir: &Path) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
        fs::create_dir_all(data_dir)?;
        let tmp = data_dir.join("settings.json.tmp");
        fs::write(&tmp, serde_json::to_vec_pretty(self)?)?;
        fs::rename(&tmp, data_dir.join("settings.json"))?;
        Ok(())
    }

    pub fn sanitize(&mut self) {
        if !matches!(self.theme.as_str(), "dark" | "light" | "system") {
            self.theme = "dark".into();
        }
        if !matches!(
            self.language.as_str(),
            "ar" | "en" | "fr" | "es" | "tr" | "zh"
        ) {
            self.language = "ar".into();
        }
        if let Some(a) = &self.alias {
            let a = a.trim().to_string();
            self.alias = if a.is_empty() || a.chars().count() > 64 {
                None
            } else {
                Some(a)
            };
        }
        if let Some(i) = &self.inbox {
            if i.trim().is_empty() {
                self.inbox = None;
            }
        }
    }

    pub fn inbox_path(&self) -> Option<PathBuf> {
        self.inbox.as_ref().map(PathBuf::from)
    }
}
