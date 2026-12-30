use qrcode::{QrCode, Color};

pub fn pairing(ips: &[String], hash: &str, secret: &str) -> Result<String, qrcode::types::QrError> {
    if ips.is_empty() {
        return Ok(String::new());
    }
    let payload = format!("SH4:{}:{hash}:{secret}", ips.join(","));
    let qr = QrCode::new(payload.as_bytes())?;
    Ok(qr.to_colors().into_iter().map(|color| if color == Color::Dark { '1' } else { '0' }).collect())
}
