use crate::identity::Identity;
use crate::util::{sha256_hex, Result};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{verify_tls12_signature, verify_tls13_signature, CryptoProvider};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, ServerName, UnixTime};
use rustls::server::danger::{ClientCertVerified, ClientCertVerifier};
use rustls::{
    ClientConfig, ClientConnection, DigitallySignedStruct, DistinguishedName, Error as TlsError,
    ServerConfig, ServerConnection, SignatureScheme, StreamOwned,
};
use std::fmt;
use std::io::{self, Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

pub const OUR_ALPN: &[u8] = b"continuum-send/1";
pub const HTTP_ALPN: &[u8] = b"http/1.1";

#[allow(deprecated)] // ring provider is intentional; no post-quantum requirement in Phase 0
fn provider() -> Arc<CryptoProvider> {
    static PROVIDER: OnceLock<Arc<CryptoProvider>> = OnceLock::new();
    PROVIDER
        .get_or_init(|| Arc::new(rustls::crypto::ring::default_provider()))
        .clone()
}

#[derive(Debug)]
struct CaptureServerVerifier {
    provider: Arc<CryptoProvider>,
    fingerprint: Arc<Mutex<Option<String>>>,
}

impl ServerCertVerifier for CaptureServerVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> std::result::Result<ServerCertVerified, TlsError> {
        *self.fingerprint.lock().unwrap() = Some(sha256_hex(end_entity.as_ref()));
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, TlsError> {
        verify_tls12_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, TlsError> {
        verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

#[derive(Debug)]
struct OptionalClientVerifier {
    provider: Arc<CryptoProvider>,
    subjects: Vec<DistinguishedName>,
}

impl ClientCertVerifier for OptionalClientVerifier {
    fn client_auth_mandatory(&self) -> bool {
        false
    }

    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &self.subjects
    }

    fn verify_client_cert(
        &self,
        _end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _now: UnixTime,
    ) -> std::result::Result<ClientCertVerified, TlsError> {
        Ok(ClientCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, TlsError> {
        verify_tls12_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, TlsError> {
        verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

fn certs(identity: &Identity) -> Vec<CertificateDer<'static>> {
    vec![CertificateDer::from(identity.tls_cert_der().to_vec())]
}

fn private_key(identity: &Identity) -> PrivateKeyDer<'static> {
    PrivateKeyDer::Pkcs8(identity.tls_key_pkcs8_der().to_vec().into())
}

pub fn server_config(identity: &Identity) -> Result<Arc<ServerConfig>> {
    let verifier = Arc::new(OptionalClientVerifier {
        provider: provider(),
        subjects: Vec::new(),
    });
    let mut config = ServerConfig::builder_with_provider(provider())
        .with_protocol_versions(&[&rustls::version::TLS13, &rustls::version::TLS12])?
        .with_client_cert_verifier(verifier)
        .with_single_cert(certs(identity), private_key(identity))?;
    config.alpn_protocols = vec![OUR_ALPN.to_vec(), HTTP_ALPN.to_vec()];
    Ok(Arc::new(config))
}

pub struct ClientTls {
    pub stream: StreamOwned<ClientConnection, TcpStream>,
    pub server_fingerprint: Option<String>,
}

pub fn connect_tls(
    identity: &Identity,
    endpoint: SocketAddr,
    alpn: &[&[u8]],
    timeout: Duration,
) -> Result<ClientTls> {
    let fingerprint = Arc::new(Mutex::new(None));
    let verifier = Arc::new(CaptureServerVerifier {
        provider: provider(),
        fingerprint: fingerprint.clone(),
    });
    let mut config = ClientConfig::builder_with_provider(provider())
        .with_protocol_versions(&[&rustls::version::TLS13, &rustls::version::TLS12])?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_client_auth_cert(certs(identity), private_key(identity))?;
    config.alpn_protocols = alpn.iter().map(|p| p.to_vec()).collect();

    let tcp = TcpStream::connect_timeout(&endpoint, timeout)?;
    tcp.set_nodelay(true)?;
    tcp.set_read_timeout(Some(Duration::from_secs(120)))?;
    tcp.set_write_timeout(Some(Duration::from_secs(120)))?;
    let server_name = ServerName::try_from("localhost")
        .map_err(|_| "invalid TLS server name")?
        .to_owned();
    let conn = ClientConnection::new(Arc::new(config), server_name)?;
    let mut stream = StreamOwned::new(conn, tcp);
    stream.conn.complete_io(&mut stream.sock)?;
    let server_fingerprint = fingerprint.lock().unwrap().clone();
    Ok(ClientTls {
        stream,
        server_fingerprint,
    })
}

pub struct AcceptedTls {
    pub stream: StreamOwned<ServerConnection, TcpStream>,
    pub peer_addr: SocketAddr,
    pub client_fingerprint: Option<String>,
    pub alpn: Option<Vec<u8>>,
}

pub fn accept_tls(
    config: Arc<ServerConfig>,
    tcp: TcpStream,
    peer_addr: SocketAddr,
) -> Result<AcceptedTls> {
    tcp.set_nodelay(true)?;
    tcp.set_read_timeout(Some(Duration::from_secs(120)))?;
    tcp.set_write_timeout(Some(Duration::from_secs(120)))?;
    let conn = ServerConnection::new(config)?;
    let mut stream = StreamOwned::new(conn, tcp);
    stream.conn.complete_io(&mut stream.sock)?;
    let client_fingerprint = stream
        .conn
        .peer_certificates()
        .and_then(|certs| certs.first())
        .map(|cert| sha256_hex(cert.as_ref()));
    let alpn = stream.conn.alpn_protocol().map(|p| p.to_vec());
    Ok(AcceptedTls {
        stream,
        peer_addr,
        client_fingerprint,
        alpn,
    })
}

impl fmt::Debug for ClientTls {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ClientTls")
            .field("server_fingerprint", &self.server_fingerprint)
            .finish()
    }
}

pub fn read_exact_vec<R: Read>(reader: &mut R, len: usize) -> io::Result<Vec<u8>> {
    let mut buf = vec![0u8; len];
    reader.read_exact(&mut buf)?;
    Ok(buf)
}

pub fn write_all_flush<W: Write>(writer: &mut W, bytes: &[u8]) -> io::Result<()> {
    writer.write_all(bytes)?;
    writer.flush()
}
