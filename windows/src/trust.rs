use anyhow::{ensure, Result};
use rand::Rng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{fs, path::{Path, PathBuf}, sync::{Arc, Mutex}};
use rustls::{ServerConfig, pki_types::{CertificateDer, PrivatePkcs8KeyDer}};

pub type SharedTrust = Arc<Mutex<Trust>>;

#[derive(Serialize, Deserialize)]
struct Identity {
    cert: Vec<u8>,
    key: Vec<u8>,
}

pub fn random_token() -> String {
    format!("{:032X}", rand::thread_rng().gen::<u128>())
}

fn digest(value: &[u8]) -> String {
    format!("{:X}", Sha256::digest(value))
}

fn replace_file(path: &Path, bytes: &[u8]) -> Result<()> {
    let temp = path.with_extension("tmp");
    fs::write(&temp, bytes)?;
    fs::rename(&temp, path)?;
    Ok(())
}

pub fn identity(dir: &Path) -> Result<(Arc<ServerConfig>, String)> {
    fs::create_dir_all(dir)?;
    let path = dir.join("identity.json");
    let id: Identity = match fs::read(&path) {
        Ok(bytes) => serde_json::from_slice(&bytes)?,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            let cert = rcgen::generate_simple_self_signed(vec!["streamhelper.local".into()])?;
            let id = Identity { cert: cert.cert.der().to_vec(), key: cert.key_pair.serialize_der() };
            replace_file(&path, &serde_json::to_vec(&id)?)?;
            id
        }
        Err(e) => return Err(e.into()),
    };
    let hash = digest(&id.cert);
    let config = ServerConfig::builder().with_no_client_auth().with_single_cert(
        vec![CertificateDer::from(id.cert)], PrivatePkcs8KeyDer::from(id.key).into())?;
    Ok((Arc::new(config), hash))
}

pub struct Trust {
    path: PathBuf,
    token_hash: Option<String>,
}

impl Trust {
    pub fn open(dir: &Path) -> Result<Self> {
        fs::create_dir_all(dir)?;
        let path = dir.join("trusted-phone");
        let token_hash = match fs::read_to_string(&path) {
            Ok(s) => {
                ensure!(s.len()==64 && s.bytes().all(|b| b.is_ascii_hexdigit()), "Повреждены данные доверенного телефона");
                Some(s)
            },
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
            Err(e) => return Err(e.into()),
        };
        Ok(Self { path, token_hash })
    }

    pub fn remembered(&self) -> bool {
        self.token_hash.is_some()
    }

    pub fn authenticate(&self, token: &[u8]) -> bool {
        self.token_hash.as_ref().is_some_and(|hash| *hash == digest(token))
    }

    pub fn pair(&mut self) -> Result<String> {
        let token = random_token();
        let hash = digest(token.as_bytes());
        replace_file(&self.path, hash.as_bytes())?;
        self.token_hash = Some(hash);
        Ok(token)
    }

    pub fn forget(&mut self) -> Result<()> {
        match fs::remove_file(&self.path) {
            Ok(()) => {},
            Err(e) if e.kind()==std::io::ErrorKind::NotFound => {},
            Err(e) => return Err(e.into()),
        }
        self.token_hash = None;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn identity_and_token_survive_restart_and_revoke() -> Result<()> {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let dir = std::env::temp_dir().join(format!("streamhelper-{}", random_token()));
        let (_, hash) = identity(&dir)?;
        let mut trust = Trust::open(&dir)?;
        assert!(!trust.remembered());
        let first = trust.pair()?;
        assert!(trust.authenticate(first.as_bytes()));
        let (_, again) = identity(&dir)?;
        assert_eq!(hash,again);
        let mut trust = Trust::open(&dir)?;
        assert!(trust.authenticate(first.as_bytes()));
        let second = trust.pair()?;
        assert!(!trust.authenticate(first.as_bytes()));
        assert!(trust.authenticate(second.as_bytes()));
        trust.forget()?;
        assert!(!Trust::open(&dir)?.remembered());
        fs::remove_dir_all(dir)?;
        Ok(())
    }
}
