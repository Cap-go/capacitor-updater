//! Bundle cryptography: RSA public-key recovery of session keys and
//! checksums (PKCS#1 v1.5 type 1, as produced by the Capgo CLI with
//! `privateEncrypt`), AES-128-CBC bundle decryption and SHA-256 checksums.

pub mod aes_cbc;
pub mod checksum;
pub mod rsa;

use crate::error::{CoreError, CoreResult};
use crate::text::{base64_decode, hex_decode, hex_encode, is_hex};

pub use self::rsa::RsaPublicKey;

/// `<iv base64>:<RSA-encrypted AES key base64>`, both parts non-empty.
pub fn is_valid_session_key(session_key: Option<&str>) -> bool {
    let Some(session_key) = session_key else {
        return false;
    };
    let mut parts = session_key.split(':');
    matches!(
        (parts.next(), parts.next(), parts.next()),
        (Some(iv), Some(key), None) if !iv.is_empty() && !key.is_empty()
    )
}

/// First 20 characters of the base64 key body; identifies the key in stats.
pub fn key_id(public_key: &str) -> String {
    let compact: String = public_key.chars().filter(|c| !c.is_whitespace()).collect();
    let cleaned = compact
        .replace("-----BEGINRSAPUBLICKEY-----", "")
        .replace("-----ENDRSAPUBLICKEY-----", "");
    cleaned.chars().take(20).collect()
}

/// Plaintext and ciphertext SHA-256 digests recovered from a signed V4 bundle checksum.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BundleChecksum {
    /// SHA-256 of the decrypted bundle or file (lowercase hex).
    pub plain: String,
    /// SHA-256 of the encrypted bytes as served (lowercase hex). `None` without a public key.
    pub ciphertext: Option<String>,
}

/// Size of the signed V4 checksum payload: SHA-256(plaintext) || SHA-256(ciphertext).
pub const SIGNED_CHECKSUM_PAYLOAD_BYTES: usize = 64;
pub const CIPHERTEXT_CHECKSUM_MISMATCH: &str =
    "Checksum verification failed: encrypted bytes do not match the signed checksum";
pub const MISSING_CIPHERTEXT_CHECKSUM: &str =
    "Encrypted bundle has no signed ciphertext checksum. Re-upload the bundle with a current Capgo CLI.";

pub fn is_sha256_hex(value: &str) -> bool {
    value.len() == 64 && value.bytes().all(|b| b.is_ascii_hexdigit())
}

/// Verifies the SHA-256 of encrypted bundle bytes against the signed ciphertext checksum
/// BEFORE running AES-CBC decryption.
pub fn verify_ciphertext_checksum(path: &std::path::Path, expected_hex: &str) -> CoreResult<()> {
    if !is_sha256_hex(expected_hex) {
        return Err(CoreError::new(
            "missing_ciphertext_checksum",
            MISSING_CIPHERTEXT_CHECKSUM,
        ));
    }
    let actual = checksum::sha256_file(path)?;
    if !expected_hex.eq_ignore_ascii_case(&actual) {
        return Err(CoreError::new("checksum_fail", CIPHERTEXT_CHECKSUM_MISMATCH));
    }
    Ok(())
}

/// Verifies an already-computed ciphertext SHA-256 digest against the signed ciphertext checksum.
pub fn verify_ciphertext_digest(actual_hex: &str, expected_hex: &str) -> CoreResult<()> {
    if !is_sha256_hex(expected_hex) {
        return Err(CoreError::new(
            "missing_ciphertext_checksum",
            MISSING_CIPHERTEXT_CHECKSUM,
        ));
    }
    if !expected_hex.eq_ignore_ascii_case(actual_hex) {
        return Err(CoreError::new("checksum_fail", CIPHERTEXT_CHECKSUM_MISMATCH));
    }
    Ok(())
}

/// Decrypts a V4 RSA-signed bundle checksum (even-length hex, 256-byte RSA-2048 block,
/// 64-byte payload: SHA-256(plaintext) || SHA-256(ciphertext)).
///
/// With no public key configured the checksum is returned unchanged as `plain` with
/// `ciphertext: None`. Legacy base64 checksums, odd-length hex, and 32-byte payloads are rejected.
pub fn decrypt_bundle_checksum(checksum: &str, public_key: &str) -> CoreResult<BundleChecksum> {
    if public_key.is_empty() {
        return Ok(BundleChecksum {
            plain: checksum.to_string(),
            ciphertext: None,
        });
    }
    if checksum.len() % 2 != 0 || !is_hex(checksum) {
        return Err(CoreError::new(
            "invalid_checksum",
            "Checksum must be even-length hex when encryption is enabled",
        ));
    }
    let encrypted = hex_decode(checksum)
        .filter(|bytes| !bytes.is_empty())
        .ok_or_else(|| CoreError::new("invalid_checksum", "Cannot decode checksum as hex"))?;

    if encrypted.len() != 256 {
        return Err(CoreError::new(
            "checksum_not_encrypted",
            format!(
                "Checksum is not RSA encrypted (size: {} bytes, expected 256 for RSA-2048). Upload the bundle with encryption when a public key is configured.",
                encrypted.len()
            ),
        ));
    }
    let key = cached_public_key(public_key)?;
    let decrypted = key.public_decrypt(&encrypted)?;
    if decrypted.len() != SIGNED_CHECKSUM_PAYLOAD_BYTES {
        return Err(CoreError::new("invalid_checksum", MISSING_CIPHERTEXT_CHECKSUM));
    }
    Ok(BundleChecksum {
        plain: hex_encode(&decrypted[..32]),
        ciphertext: Some(hex_encode(&decrypted[32..])),
    })
}

/// Convenience wrapper returning only the plaintext SHA-256 hex digest from a V4 signed checksum.
pub fn decrypt_checksum(checksum: &str, public_key: &str) -> CoreResult<String> {
    Ok(decrypt_bundle_checksum(checksum, public_key)?.plain)
}

/// The configured public key parsed once (manifests decrypt one checksum per file).
fn cached_public_key(pem: &str) -> CoreResult<std::sync::Arc<RsaPublicKey>> {
    static CACHE: std::sync::Mutex<Option<(String, std::sync::Arc<RsaPublicKey>)>> = std::sync::Mutex::new(None);
    let mut cache = CACHE.lock().unwrap_or_else(|poison| poison.into_inner());
    if let Some((cached_pem, key)) = cache.as_ref() {
        if cached_pem == pem {
            return Ok(key.clone());
        }
    }
    let key = std::sync::Arc::new(RsaPublicKey::from_pem(pem)?);
    *cache = Some((pem.to_string(), key.clone()));
    Ok(key)
}

/// Parsed `<iv>:<encrypted key>` session key.
pub struct SessionKey {
    pub iv: [u8; 16],
    pub key: [u8; 16],
}

/// The AES key of an encrypted bundle, `None` when the bundle is not encrypted.
pub fn bundle_session_key(public_key: &str, session_key: &str) -> CoreResult<Option<SessionKey>> {
    if public_key.is_empty() || !is_valid_session_key(Some(session_key)) {
        return Ok(None);
    }
    decrypt_session_key(public_key, session_key).map(Some)
}

fn decrypt_session_key(public_key: &str, session_key: &str) -> CoreResult<SessionKey> {
    let (iv_b64, key_b64) = session_key
        .split_once(':')
        .ok_or_else(|| CoreError::new("invalid_session_key", "Session key must be <iv>:<key>"))?;
    let iv: [u8; 16] = base64_decode(iv_b64)
        .and_then(|iv| iv.try_into().ok())
        .ok_or_else(|| CoreError::new("invalid_iv", "IV must be 16 bytes of base64"))?;
    let encrypted_key =
        base64_decode(key_b64).ok_or_else(|| CoreError::new("invalid_session_key", "Session key is not base64"))?;
    let rsa_key = cached_public_key(public_key)?;
    let key = rsa_key.public_decrypt(&encrypted_key).map_err(|error| {
        CoreError::new(
            "session_key_decrypt_failed",
            format!("Failed to decrypt session key: {}", error.message),
        )
    })?;
    let key: [u8; 16] = key.try_into().map_err(|key: Vec<u8>| {
        CoreError::new(
            "invalid_session_key",
            format!("Decrypted session key must be 16 bytes, got {}", key.len()),
        )
    })?;
    Ok(SessionKey { iv, key })
}
