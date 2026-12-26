use super::*;
use rustls::{
    DigitallySignedStruct, DistinguishedName, Error, SignatureScheme,
    client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
    crypto,
    pki_types::{CertificateDer, PrivatePkcs8KeyDer, ServerName, UnixTime},
    server::danger::{ClientCertVerified, ClientCertVerifier},
};
use std::ptr::{null, null_mut};
use windows_sys::Win32::{Foundation::LocalFree, Security::Cryptography::*, System::Registry::*};
use windows_sys::core::w;

pub fn host_id() -> Result<String> {
    let mut buf = [0u16; 128];
    let mut len = 256u32;
    let rc = unsafe {
        RegGetValueW(
            HKEY_LOCAL_MACHINE,
            w!("SOFTWARE\\Microsoft\\Cryptography"),
            w!("MachineGuid"),
            RRF_RT_REG_SZ,
            null_mut(),
            buf.as_mut_ptr().cast(),
            &mut len,
        )
    };
    ensure!(rc == 0, "无法读取本机标识");
    Ok(sha(format!(
        "{:?}|{}|{}",
        buf,
        std::env::var("USERDOMAIN").unwrap_or_default(),
        std::env::var("USERNAME")?
    )))
}
pub fn protect(data: &[u8], entropy: &str, seal: bool) -> Result<Vec<u8>> {
    let blob = |b: &[u8]| CRYPT_INTEGER_BLOB {
        cbData: b.len() as u32,
        pbData: b.as_ptr().cast_mut(),
    };
    let mut out = CRYPT_INTEGER_BLOB::default();
    unsafe {
        let b = blob(data);
        let salt = blob(entropy.as_bytes());
        let ok = if seal {
            CryptProtectData(
                &b,
                null(),
                &salt,
                null(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut out,
            )
        } else {
            CryptUnprotectData(
                &b,
                null_mut(),
                &salt,
                null(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut out,
            )
        };
        ensure!(ok != 0, "Windows 身份保护失败，原有数据已保留");
        let bytes = std::slice::from_raw_parts(out.pbData, out.cbData as usize).to_vec();
        LocalFree(out.pbData.cast());
        Ok(bytes)
    }
}

#[derive(Debug)]
struct Check;
type TlsResult<T> = std::result::Result<T, Error>;
fn validate(cert: &CertificateDer, chain: &[CertificateDer]) -> TlsResult<()> {
    let bad = || Error::General("设备证书无效".into());
    let (tail, x) = x509_parser::parse_x509_certificate(cert.as_ref()).map_err(|_| bad())?;
    if !chain.is_empty()
        || !tail.is_empty()
        || !x.validity().is_valid()
        || x.subject() != x.issuer()
        || !matches!(
            x.public_key().parsed(),
            Ok(x509_parser::public_key::PublicKey::EC(_))
        )
    {
        return Err(bad());
    }
    x.verify_signature(None).map_err(|_| bad())
}
// Android protocol v3 uses a P-256 identity and TLS 1.2 / 1.3.
#[allow(deprecated)]
fn provider() -> crypto::CryptoProvider {
    crypto::ring::default_provider()
}
fn algorithms() -> crypto::WebPkiSupportedAlgorithms {
    provider().signature_verification_algorithms
}
macro_rules! checks {
    () => {
        fn verify_tls12_signature(
            &self,
            m: &[u8],
            c: &CertificateDer<'_>,
            s: &DigitallySignedStruct,
        ) -> TlsResult<HandshakeSignatureValid> {
            crypto::verify_tls12_signature(m, c, s, &algorithms())
        }
        fn verify_tls13_signature(
            &self,
            m: &[u8],
            c: &CertificateDer<'_>,
            s: &DigitallySignedStruct,
        ) -> TlsResult<HandshakeSignatureValid> {
            crypto::verify_tls13_signature(m, c, s, &algorithms())
        }
        fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
            algorithms().supported_schemes()
        }
    };
}
impl ServerCertVerifier for Check {
    fn verify_server_cert(
        &self,
        c: &CertificateDer<'_>,
        chain: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> TlsResult<ServerCertVerified> {
        validate(c, chain)?;
        Ok(ServerCertVerified::assertion())
    }
    checks!();
}
impl ClientCertVerifier for Check {
    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }
    fn verify_client_cert(
        &self,
        c: &CertificateDer<'_>,
        chain: &[CertificateDer<'_>],
        _: UnixTime,
    ) -> TlsResult<ClientCertVerified> {
        validate(c, chain)?;
        Ok(ClientCertVerified::assertion())
    }
    checks!();
}
pub struct Identity {
    pub pin: String,
    pub server: Arc<rustls::ServerConfig>,
    pub client: Arc<rustls::ClientConfig>,
}
impl Identity {
    pub fn load(dir: &Path, host: &str) -> Result<Self> {
        let file = dir.join(format!("{host}.key"));
        let (cert, key): (Vec<u8>, Vec<u8>) = if file.try_exists()? {
            serde_json::from_slice(&protect(&fs::read(file)?, host, false)?)?
        } else {
            let c = rcgen::generate_simple_self_signed(vec!["fastdrop.local".into()])?;
            let pair = (c.cert.der().to_vec(), c.signing_key.serialize_der());
            let bytes = protect(&serde_json::to_vec(&pair)?, host, true)?;
            File::create_new(file)?.write_all(&bytes)?;
            pair
        };
        let pin = sha(&cert);
        let chain = vec![CertificateDer::from(cert)];
        validate(&chain[0], &[])?;
        let key = PrivatePkcs8KeyDer::from(key);
        let server = rustls::ServerConfig::builder_with_provider(Arc::new(provider()))
            .with_safe_default_protocol_versions()?
            .with_client_cert_verifier(Arc::new(Check))
            .with_single_cert(chain.clone(), key.clone_key().into())?;
        let mut client = rustls::ClientConfig::builder_with_provider(Arc::new(provider()))
            .with_safe_default_protocol_versions()?
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(Check))
            .with_client_auth_cert(chain, key.into())?;
        // Each new socket must see the peer's actual certificate even when IPs are reused.
        client.resumption = rustls::client::Resumption::disabled();
        Ok(Self {
            pin,
            server: Arc::new(server),
            client: Arc::new(client),
        })
    }
}
