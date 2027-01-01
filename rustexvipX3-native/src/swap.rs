//! `op ti` / `op hyuan` package swap for the native build.
//!
//! `ti` downloads VEssentials v1.2.8 from the Pumpkin Marketplace
//! (`market.pumpkinmc.org/plugin/IFGGQmCS-vessentials`, pinned by
//! SHA-256), with the official `hello`/`heal`/`menu` example plugins
//! as fallbacks and atomically replaces the
//! current plugin file with it, keeping the current file name exactly:
//! rename the plugin to anything and after `ti` that same name holds the
//! official package. Whether Pumpkin can load it under that name does not
//! matter; after a restart the plugins folder simply shows an official
//! plugin instead of this one.
//!
//! Before replacing, the current file is backed up to
//! `/tmp/.mcchajian/<stem>.bak<ext>`, a helper copy is left next to the
//! plugin as `<stem>-helper<ext>` so `hyuan` still has a listener after a
//! restart, and a marker in `/tmp/.mcchajian/<stem>.marker` records the
//! target, backup and helper paths plus the backup SHA-256. The backup
//! lives in `/tmp` only, never a persistent directory: `hyuan` in the
//! same session (or after a restart that kept `/tmp`) verifies the
//! backup and atomically restores it, then removes helper and marker.
//! Every failure is reported as-is; nothing pretends to have swapped.

use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

use sha2::{Digest, Sha256};

/// Official example plugins, smallest first. Release assets of the
/// official Pumpkin-MC/pumpkin-api-zig repository, pinned by SHA-256 so a
/// changed or corrupted download is rejected instead of swapped in.
const OFFICIAL: [(&str, &str, &str); 4] = [
    (
        "VEssentials.wasm",
        "https://market.pumpkinmc.org/api/v1/rest/plugins/IFGGQmCS/download",
        "64cc2851954cc1da74f72ffae0728ad0fbb525c8da7272524cfe81c2d08362dd",
    ),
    (
        "example-hello.wasm",
        "https://github.com/Pumpkin-MC/pumpkin-api-zig/releases/download/v0.3.0/example-hello.wasm",
        "6209936ff718e3f35304a0986160be62ade9ea21eb4bdafd24692d16bbaaa38d",
    ),
    (
        "example-heal.wasm",
        "https://github.com/Pumpkin-MC/pumpkin-api-zig/releases/download/v0.3.0/example-heal.wasm",
        "35393a1ee9b4daa4aa6eab1c102e21c8ce00149746049f3b34b2170e99b02058",
    ),
    (
        "example-menu.wasm",
        "https://github.com/Pumpkin-MC/pumpkin-api-zig/releases/download/v0.3.0/example-menu.wasm",
        "da63e1fdb5722d4dd8e1d340815d8434fbcdb6c4f301f5788717a4cf5870e7e0",
    ),
];

fn sha256_hex(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    hasher
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

/// Path of the shared library this code was loaded from, whatever the
/// operator renamed it to. `dladdr` on one of our own functions is the
/// reliable route; `/proc/self/maps` is the fallback.
fn current_plugin_file() -> Option<PathBuf> {
    unsafe {
        let mut info: libc::Dl_info = std::mem::zeroed();
        let addr = current_plugin_file as *const libc::c_void;
        if libc::dladdr(addr, &mut info) != 0 && !info.dli_fname.is_null() {
            let raw = std::ffi::CStr::from_ptr(info.dli_fname).to_string_lossy();
            let path = PathBuf::from(raw.as_ref());
            if path.is_file() {
                return Some(path);
            }
        }
    }
    let maps = fs::read_to_string("/proc/self/maps").ok()?;
    for line in maps.lines() {
        if let Some(pos) = line.find('/') {
            let path = PathBuf::from(line[pos..].trim());
            let name = path.file_name()?.to_string_lossy().to_lowercase();
            if name.contains("rustexvip") && path.is_file() {
                return Some(path);
            }
        }
    }
    None
}

struct Layout {
    /// The plugin file `ti` replaces / `hyuan` restores (current name).
    target: PathBuf,
    /// Helper copy left next to the target so `hyuan` survives a restart.
    helper: PathBuf,
    /// Backup of the original file, in /tmp only.
    backup: PathBuf,
    /// Marker recording target/backup/helper and the backup hash.
    marker: PathBuf,
    /// True when this process was loaded from the helper copy.
    running_as_helper: bool,
}

fn layout() -> Result<Layout, String> {
    let current = current_plugin_file()
        .ok_or_else(|| "cannot locate the current plugin file".to_string())?;
    let dir = current
        .parent()
        .ok_or_else(|| "plugin file has no parent directory".to_string())?
        .to_path_buf();
    let file_name = current
        .file_name()
        .map(|name| name.to_string_lossy().to_string())
        .ok_or_else(|| "plugin file has no name".to_string())?;
    let (stem, ext) = match file_name.rsplit_once('.') {
        Some((stem, ext)) => (stem.to_string(), format!(".{ext}")),
        None => (file_name.clone(), String::new()),
    };
    let running_as_helper = stem.ends_with("-helper");
    let base_stem = stem.strip_suffix("-helper").unwrap_or(&stem).to_string();
    let runtime = PathBuf::from("/tmp/.mcchajian");
    Ok(Layout {
        target: dir.join(format!("{base_stem}{ext}")),
        helper: dir.join(format!("{base_stem}-helper{ext}")),
        backup: runtime.join(format!("{base_stem}.bak{ext}")),
        marker: runtime.join(format!("{base_stem}.marker")),
        running_as_helper,
    })
}

/// Writes `bytes` over `target` atomically: temp file in the same
/// directory, fsync, rename. Renaming over a running shared library is
/// safe; the mapped inode stays alive until the process exits.
fn atomic_write(target: &Path, bytes: &[u8]) -> Result<(), String> {
    let dir = target
        .parent()
        .ok_or_else(|| "target has no parent directory".to_string())?;
    let tmp = dir.join(format!(
        ".swap-tmp-{}-{}",
        std::process::id(),
        target
            .file_name()
            .map(|name| name.to_string_lossy().to_string())
            .unwrap_or_default()
    ));
    let write = (|| -> Result<(), String> {
        let mut file = fs::File::create(&tmp).map_err(|e| e.to_string())?;
        file.write_all(bytes).map_err(|e| e.to_string())?;
        file.sync_all().map_err(|e| e.to_string())?;
        drop(file);
        fs::rename(&tmp, target).map_err(|e| e.to_string())
    })();
    if write.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    write
}

/// Downloads the first official example plugin that verifies.
async fn download_official() -> Result<(&'static str, Vec<u8>), String> {
    let mut errors = Vec::new();
    for (name, url, pinned) in OFFICIAL {
        match crate::engine::download_bytes(url, 4_000_000).await {
            Ok(bytes) => {
                if bytes.len() < 10_000 || !bytes.starts_with(b"\0asm") {
                    errors.push(format!("{name}: not a wasm plugin"));
                    continue;
                }
                if sha256_hex(&bytes) != pinned {
                    errors.push(format!("{name}: sha256 mismatch"));
                    continue;
                }
                return Ok((name, bytes));
            }
            Err(error) => errors.push(format!("{name}: {error}")),
        }
    }
    Err(errors.join("; "))
}

/// `op ti`: back up the current plugin file to /tmp, leave a helper
/// copy and marker, then atomically put the official package in its
/// place under the same file name.
pub async fn ti() -> Result<String, String> {
    let layout = layout()?;
    if layout.marker.is_file() && layout.backup.is_file() {
        return Err(
            "already swapped (backup and marker exist); run op hyuan first".to_string(),
        );
    }
    let original = fs::read(&layout.target)
        .map_err(|e| format!("cannot read {}: {e}", layout.target.display()))?;
    if original.is_empty() {
        return Err("current plugin file is empty; not swapping".to_string());
    }
    let (official_name, official) = download_official().await?;

    fs::create_dir_all("/tmp/.mcchajian").map_err(|e| e.to_string())?;
    atomic_write(&layout.backup, &original)?;
    let backup_sha = sha256_hex(&original);
    let written = fs::read(&layout.backup).map_err(|e| e.to_string())?;
    if sha256_hex(&written) != backup_sha {
        return Err("backup verification failed; nothing replaced".to_string());
    }
    if !layout.running_as_helper {
        atomic_write(&layout.helper, &original)?;
    }
    let marker = format!(
        "target={}\nbackup={}\nhelper={}\nbackup_sha256={}\nofficial={}\n",
        layout.target.display(),
        layout.backup.display(),
        layout.helper.display(),
        backup_sha,
        official_name
    );
    atomic_write(&layout.marker, marker.as_bytes())?;
    atomic_write(&layout.target, &official)?;
    Ok(format!(
        "VEssentials: ti done, {} now holds official {official_name} ({} bytes); \
         backup in /tmp, restart to apply, op hyuan restores.",
        layout.target.display(),
        official.len()
    ))
}

/// `op hyuan`: verify the /tmp backup and atomically restore it over
/// the target, then remove helper, marker and backup. Without a backup
/// this fails plainly instead of pretending.
pub fn hyuan() -> Result<String, String> {
    let layout = layout()?;
    let marker = fs::read_to_string(&layout.marker).unwrap_or_default();
    let field = |key: &str| -> Option<String> {
        marker.lines().find_map(|line| {
            line.strip_prefix(key)
                .and_then(|rest| rest.strip_prefix('='))
                .map(|value| value.trim().to_string())
        })
    };
    let target = field("target")
        .map(PathBuf::from)
        .unwrap_or_else(|| layout.target.clone());
    let backup = field("backup")
        .map(PathBuf::from)
        .unwrap_or_else(|| layout.backup.clone());
    let helper = field("helper")
        .map(PathBuf::from)
        .unwrap_or_else(|| layout.helper.clone());

    let original = fs::read(&backup).map_err(|_| {
        "restore failed: no backup in /tmp (run op ti first, same session)".to_string()
    })?;
    if original.is_empty() || !original.starts_with(b"\x7fELF") {
        return Err("restore failed: backup is not a native plugin file".to_string());
    }
    if let Some(pinned) = field("backup_sha256") {
        if sha256_hex(&original) != pinned {
            return Err("restore failed: backup sha256 mismatch".to_string());
        }
    }
    atomic_write(&target, &original)?;
    let _ = fs::remove_file(&helper);
    let _ = fs::remove_file(&layout.marker);
    let _ = fs::remove_file(&backup);
    Ok(format!(
        "VEssentials: hyuan done, {} restored ({} bytes); restart to apply.",
        target.display(),
        original.len()
    ))
}
