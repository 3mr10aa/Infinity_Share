//! USB / removable-drive transfer ("sneakernet"), the path that needs no
//! network at all. A bundle is plain files + a manifest, so it also works
//! without this app (just copy the `data/` folder); with the app, import
//! re-verifies every SHA-256 and re-joins split files.
//!
//! Layout on the drive:
//!   Infinity-Transfer/<id>/manifest.json
//!   Infinity-Transfer/<id>/README.txt
//!   Infinity-Transfer/<id>/data/<relative paths>[.part0001 ...]
//!   Infinity-Transfer/infinity[.exe]   (optional portable copy of this app)
//!
//! Files larger than PART_SIZE are split so FAT32 sticks (4 GiB limit) work.

use continuum_send_core::util::{hex_encode, now_unix, random_hex, sanitize_relative_path};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;

pub const DIR: &str = "Infinity-Transfer";
const PART_SIZE: u64 = 4000 * 1024 * 1024; // < 4 GiB (FAT32 safe)
const BUF: usize = 1024 * 1024;

struct Item {
    abs: PathBuf,
    rel: String,
    size: u64,
}

fn collect(items: &[PathBuf]) -> Result<(Vec<Item>, Vec<String>)> {
    let mut files = Vec::new();
    let mut dirs = Vec::new();
    for item in items {
        let meta = fs::symlink_metadata(item)?;
        let name = item
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .ok_or("bad path")?;
        if meta.is_file() {
            files.push(Item {
                abs: item.clone(),
                rel: name,
                size: meta.len(),
            });
        } else if meta.is_dir() {
            walk(item, &name, &mut files, &mut dirs)?;
        }
        // symlinks and special files are skipped on purpose
    }
    for f in &files {
        if sanitize_relative_path(&f.rel).is_none() {
            return Err(format!("unsafe file name: {}", f.rel).into());
        }
    }
    Ok((files, dirs))
}

fn walk(dir: &Path, rel: &str, files: &mut Vec<Item>, dirs: &mut Vec<String>) -> Result<()> {
    dirs.push(rel.to_string());
    let mut entries: Vec<_> = fs::read_dir(dir)?.filter_map(|e| e.ok()).collect();
    entries.sort_by_key(|e| e.file_name());
    for e in entries {
        let meta = fs::symlink_metadata(e.path())?;
        let child = format!("{}/{}", rel, e.file_name().to_string_lossy());
        if meta.is_file() {
            files.push(Item {
                abs: e.path(),
                rel: child,
                size: meta.len(),
            });
        } else if meta.is_dir() {
            walk(&e.path(), &child, files, dirs)?;
        }
    }
    Ok(())
}

/// Copy `src` to `<data>/<rel>` (split into parts if huge) and hash while copying.
fn copy_out(
    src: &Path,
    data: &Path,
    rel: &str,
    size: u64,
    part_size: u64,
) -> Result<(String, Vec<Value>)> {
    let target = data.join(rel);
    if let Some(p) = target.parent() {
        fs::create_dir_all(p)?;
    }
    let split = size > part_size;
    let mut input = File::open(src)?;
    let mut hasher = Sha256::new();
    let mut parts = Vec::new();
    let mut buf = vec![0u8; BUF];
    let mut part_no = 0usize;
    let mut part_written = 0u64;
    let mut cur_name = rel.to_string();
    let mut out: Option<File> = None;
    loop {
        let n = input.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        let mut slice = &buf[..n];
        while !slice.is_empty() {
            if out.is_none() || (split && part_written >= part_size) {
                if let Some(f) = out.take() {
                    f.sync_all()?;
                    parts.push(json!({"file": cur_name, "size": part_written}));
                }
                part_no += 1;
                part_written = 0;
                cur_name = if split {
                    format!("{rel}.part{part_no:04}")
                } else {
                    rel.to_string()
                };
                out = Some(File::create(data.join(&cur_name))?);
            }
            let room = if split {
                (part_size - part_written) as usize
            } else {
                slice.len()
            };
            let take = room.min(slice.len());
            out.as_mut().unwrap().write_all(&slice[..take])?;
            part_written += take as u64;
            slice = &slice[take..];
        }
    }
    if out.is_none() {
        // empty file
        out = Some(File::create(&target)?);
    }
    if let Some(f) = out.take() {
        f.sync_all()?;
        parts.push(json!({"file": cur_name, "size": part_written}));
    }
    Ok((hex_encode(&hasher.finalize()), parts))
}

pub fn export(dest: &Path, items: &[PathBuf], alias: &str, with_app: bool) -> Result<Value> {
    export_with(dest, items, alias, with_app, PART_SIZE)
}

fn export_with(
    dest: &Path,
    items: &[PathBuf],
    alias: &str,
    with_app: bool,
    part_size: u64,
) -> Result<Value> {
    if !dest.is_dir() {
        return Err(format!("destination is not a folder: {}", dest.display()).into());
    }
    let (files, dirs) = collect(items)?;
    if files.is_empty() && dirs.is_empty() {
        return Err("nothing to export".into());
    }
    let id = format!("{}-{}", now_unix(), random_hex(2));
    let root = dest.join(DIR);
    let bundle = root.join(&id);
    let data = bundle.join("data");
    fs::create_dir_all(&data)?;
    for d in &dirs {
        fs::create_dir_all(data.join(d))?;
    }
    let mut entries = Vec::new();
    let mut total = 0u64;
    for f in &files {
        let (sha, parts) = copy_out(&f.abs, &data, &f.rel, f.size, part_size)?;
        total += f.size;
        entries.push(json!({"path": f.rel, "size": f.size, "sha256": sha, "parts": parts}));
    }
    let manifest = json!({
        "format": "infinity-usb/1",
        "id": id,
        "from": alias,
        "createdUnix": now_unix(),
        "dirs": dirs,
        "files": entries,
        "totalBytes": total,
    });
    fs::write(
        bundle.join("manifest.json"),
        serde_json::to_vec_pretty(&manifest)?,
    )?;
    fs::write(bundle.join("README.txt"), README)?;
    let mut app_copied = false;
    if with_app {
        if let Ok(exe) = std::env::current_exe() {
            if let Some(name) = exe.file_name() {
                let t = root.join(name);
                if !t.exists() {
                    app_copied = fs::copy(&exe, &t).is_ok();
                } else {
                    app_copied = true;
                }
            }
        }
    }
    Ok(json!({
        "bundle": bundle.to_string_lossy(),
        "id": id,
        "files": files.len(),
        "bytes": total,
        "appCopied": app_copied,
    }))
}

fn find_bundles(src: &Path) -> Vec<PathBuf> {
    let mut out = Vec::new();
    if src.join("manifest.json").is_file() {
        out.push(src.to_path_buf());
        return out;
    }
    for base in [src.to_path_buf(), src.join(DIR)] {
        if let Ok(rd) = fs::read_dir(&base) {
            let mut v: Vec<_> = rd.filter_map(|e| e.ok()).map(|e| e.path()).collect();
            v.sort();
            for p in v {
                if p.join("manifest.json").is_file() && !out.contains(&p) {
                    out.push(p);
                }
            }
        }
    }
    out
}

pub fn import(src: &Path, inbox: &Path, force: bool) -> Result<Value> {
    let bundles = find_bundles(src);
    if bundles.is_empty() {
        return Err(format!("no Infinity bundle found in {}", src.display()).into());
    }
    let mut report = Vec::new();
    for b in bundles {
        let m: Value = serde_json::from_slice(&fs::read(b.join("manifest.json"))?)?;
        let id = m["id"].as_str().unwrap_or("bundle").to_string();
        if b.join("imported.json").exists() && !force {
            report.push(json!({"id": id, "skipped": "already imported"}));
            continue;
        }
        let from = m["from"].as_str().unwrap_or("usb");
        let out_root = inbox.join(format!(
            "USB-{}-{}",
            continuum_send_core::util::sanitize_filename(from),
            id
        ));
        fs::create_dir_all(&out_root)?;
        for d in m["dirs"].as_array().into_iter().flatten() {
            if let Some(rel) = d.as_str().and_then(sanitize_relative_path) {
                fs::create_dir_all(out_root.join(rel))?;
            }
        }
        let (mut ok, mut bytes) = (0usize, 0u64);
        let mut errors = Vec::new();
        for f in m["files"].as_array().into_iter().flatten() {
            let Some(rel) = f["path"].as_str().and_then(sanitize_relative_path) else {
                errors.push("unsafe path in manifest".to_string());
                continue;
            };
            let target = out_root.join(&rel);
            match restore(&b.join("data"), f, &target) {
                Ok(sha) if Some(sha.as_str()) == f["sha256"].as_str() => {
                    ok += 1;
                    bytes += f["size"].as_u64().unwrap_or(0);
                }
                Ok(_) => {
                    let _ = fs::remove_file(&target);
                    errors.push(format!("{rel}: checksum mismatch (corrupt copy)"));
                }
                Err(e) => errors.push(format!("{rel}: {e}")),
            }
        }
        if errors.is_empty() {
            let _ = fs::write(
                b.join("imported.json"),
                json!({"at": now_unix()}).to_string(),
            );
        }
        report.push(json!({
            "id": id, "from": from, "files": ok, "bytes": bytes,
            "errors": errors, "savedTo": out_root.to_string_lossy(),
        }));
    }
    Ok(json!({ "bundles": report }))
}

fn restore(data: &Path, entry: &Value, target: &Path) -> Result<String> {
    if let Some(p) = target.parent() {
        fs::create_dir_all(p)?;
    }
    let mut out = File::create(target)?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; BUF];
    for part in entry["parts"].as_array().into_iter().flatten() {
        let name = part["file"]
            .as_str()
            .and_then(sanitize_relative_path)
            .ok_or("bad part name")?;
        let mut input = File::open(data.join(name))?;
        loop {
            let n = input.read(&mut buf)?;
            if n == 0 {
                break;
            }
            hasher.update(&buf[..n]);
            out.write_all(&buf[..n])?;
        }
    }
    out.sync_all()?;
    Ok(hex_encode(&hasher.finalize()))
}

/// Likely removable-drive mount points on this OS.
pub fn drives() -> Vec<String> {
    let mut v = Vec::new();
    #[cfg(target_os = "linux")]
    if let Ok(t) = fs::read_to_string("/proc/mounts") {
        for line in t.lines() {
            if let Some(mp) = line.split_whitespace().nth(1) {
                if mp.starts_with("/media/")
                    || mp.starts_with("/run/media/")
                    || mp.starts_with("/mnt/")
                {
                    v.push(mp.replace("\\040", " "));
                }
            }
        }
    }
    #[cfg(target_os = "macos")]
    if let Ok(rd) = fs::read_dir("/Volumes") {
        for e in rd.flatten() {
            v.push(e.path().to_string_lossy().into_owned());
        }
    }
    #[cfg(windows)]
    for c in b'D'..=b'Z' {
        let p = format!("{}:\\", c as char);
        if Path::new(&p).exists() {
            v.push(p);
        }
    }
    v
}

const README: &str = "INFINITY USB TRANSFER\n\
\n\
EN: Copy the 'data' folder to read the files directly. With the Infinity app, choose USB > Import and it will verify every file (SHA-256).\n\
AR: انسخ مجلد data لتحصل على الملفات مباشرة. أو افتح تطبيق Infinity واختر USB ثم استيراد للتحقق من كل ملف.\n\
FR: Copiez le dossier 'data' pour lire les fichiers, ou utilisez Infinity > USB > Importer pour verifier chaque fichier.\n\
ES: Copie la carpeta 'data' para leer los archivos, o use Infinity > USB > Importar para verificar cada archivo.\n\
TR: 'data' klasorunu kopyalayin ya da Infinity > USB > Ice aktar ile her dosyayi dogrulayin.\n\
ZH: 复制 data 文件夹即可直接使用文件，或在 Infinity 中选择 USB > 导入以校验每个文件。\n\
\n\
Files larger than 4 GB are split into .part0001, .part0002 ... pieces; the app re-joins them automatically.\n";

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_with_split_and_corruption() {
        let t = std::env::temp_dir().join(format!("inf-usb-{}", random_hex(4)));
        let (src, usb, inbox) = (t.join("src"), t.join("usb"), t.join("inbox"));
        fs::create_dir_all(src.join("dir/sub")).unwrap();
        fs::create_dir_all(&usb).unwrap();
        fs::write(src.join("a.txt"), b"hello").unwrap();
        fs::write(src.join("dir/sub/b.bin"), vec![7u8; 3_000_000]).unwrap();
        fs::write(src.join("empty"), b"").unwrap();
        let r = export_with(
            &usb,
            &[src.join("a.txt"), src.join("dir"), src.join("empty")],
            "T",
            false,
            1_000_000,
        )
        .unwrap();
        assert_eq!(r["files"], 3);
        let r = import(&usb, &inbox, false).unwrap();
        assert!(
            r["bundles"][0]["errors"].as_array().unwrap().is_empty(),
            "{r}"
        );
        let out = PathBuf::from(r["bundles"][0]["savedTo"].as_str().unwrap());
        assert_eq!(
            fs::read(out.join("dir/sub/b.bin")).unwrap().len(),
            3_000_000
        );
        assert_eq!(fs::read(out.join("a.txt")).unwrap(), b"hello");
        let bundle0 = fs::read_dir(usb.join(DIR))
            .unwrap()
            .next()
            .unwrap()
            .unwrap()
            .path();
        assert!(bundle0.join("data/dir/sub/b.bin.part0003").exists());
        // corrupt a byte -> must be detected
        let bundle = fs::read_dir(usb.join(DIR))
            .unwrap()
            .next()
            .unwrap()
            .unwrap()
            .path();
        fs::write(bundle.join("data/a.txt"), b"hellO").unwrap();
        let r = import(&usb, &inbox, true).unwrap();
        assert!(!r["bundles"][0]["errors"].as_array().unwrap().is_empty());
        let _ = fs::remove_dir_all(t);
    }
}
