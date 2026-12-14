use continuum_send_core::{Node, NodeConfig, PayloadKind, SendOptions};
use std::fs;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

fn test_node(dir: &std::path::Path, alias: &str, pair_code: Option<&str>) -> Arc<Node> {
    test_node_with_discovery_ports(dir, alias, pair_code, vec![53317])
}

fn test_node_with_discovery_ports(
    dir: &std::path::Path,
    alias: &str,
    pair_code: Option<&str>,
    discovery_tcp_ports: Vec<u16>,
) -> Arc<Node> {
    let mut config = NodeConfig::new(dir.to_path_buf(), alias);
    config.bind_addr = IpAddr::V4(Ipv4Addr::LOCALHOST);
    config.tcp_port = 0;
    config.discovery_tcp_ports = discovery_tcp_ports;
    config.pair_code = pair_code.map(|s| s.to_string());
    config.accept_localsend = true;
    let node = Node::open(config).unwrap();
    node.start().unwrap();
    node
}

fn endpoint(node: &Node) -> SocketAddr {
    SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), node.tcp_port())
}

#[test]
fn two_instances_discover_pair_send_and_resume() {
    let dir_a = tempfile::tempdir().unwrap();
    let dir_b = tempfile::tempdir().unwrap();
    let b = test_node(dir_b.path(), "B", Some("123456"));
    let a = test_node_with_discovery_ports(dir_a.path(), "A", None, vec![b.tcp_port()]);

    let report = a.refresh(Duration::from_millis(1800)).unwrap();
    assert!(
        report
            .devices
            .iter()
            .any(|d| d.info.device_id == b.identity().device_id()),
        "A did not discover B; diagnostics: {:?}",
        report.diagnostics
    );

    let known = a.pair(endpoint(&b), "123456").unwrap();
    assert_eq!(known.info.device_id, b.identity().device_id());
    // One-time code is consumed: a second pairing with same code must fail
    // unless B opens pairing again.
    assert!(a.pair(endpoint(&b), "123456").is_err());

    let text_receipt = a
        .send_text(
            b.identity().device_id(),
            "مرحبا CONTINUUM Share",
            SendOptions::default(),
        )
        .unwrap();
    assert_eq!(text_receipt.sent_chunks, 1);
    let received_text = fs::read_to_string(dir_b.path().join("inbox/message.txt")).unwrap();
    assert_eq!(received_text, "مرحبا CONTINUUM Share");

    let source = dir_a.path().join("payload.bin");
    let data: Vec<u8> = (0..25_500_000u32).map(|i| (i % 251) as u8).collect();
    fs::write(&source, &data).unwrap();
    let interrupted = a.send_file(
        b.identity().device_id(),
        &source,
        PayloadKind::File,
        SendOptions {
            parallel_streams: 2,
            chunk_delay_ms: 0,
            fail_after_chunks: Some(2),
        },
    );
    assert!(interrupted.is_err(), "simulated interruption should fail");
    let receipt = a
        .send_file(
            b.identity().device_id(),
            &source,
            PayloadKind::File,
            SendOptions::default(),
        )
        .unwrap();
    assert!(
        receipt.resumed_chunks > 0,
        "resume did not reuse chunks: {receipt:?}"
    );
    assert_eq!(
        fs::read(dir_b.path().join("inbox/payload.bin")).unwrap(),
        data
    );

    let devices = a.devices();
    assert!(devices.iter().any(|d| {
        d.device_id == b.identity().device_id()
            && d.presence == continuum_send_core::PresenceState::OnlineNearby
    }));
    a.shutdown();
    b.shutdown();
}

#[test]
fn localsend_v2_compat_send_receive_and_text() {
    let dir_a = tempfile::tempdir().unwrap();
    let dir_b = tempfile::tempdir().unwrap();
    let a = test_node(dir_a.path(), "A", None);
    let b = test_node(dir_b.path(), "B", None);

    let source = dir_a.path().join("photo.jpg");
    let data = vec![42u8; 300_000];
    fs::write(&source, &data).unwrap();
    let sent = a
        .localsend_send_files(endpoint(&b), &[source], None, true)
        .unwrap();
    assert_eq!(sent.len(), 1);
    assert_eq!(
        fs::read(dir_b.path().join("inbox/photo.jpg")).unwrap(),
        data
    );

    a.localsend_send_text(endpoint(&b), "hello from LocalSend compat", None, true)
        .unwrap();
    let mut found_text = false;
    for entry in fs::read_dir(dir_b.path().join("inbox")).unwrap() {
        let path = entry.unwrap().path();
        if path
            .file_name()
            .unwrap()
            .to_string_lossy()
            .starts_with("localsend-message-")
        {
            assert_eq!(
                fs::read_to_string(path).unwrap(),
                "hello from LocalSend compat"
            );
            found_text = true;
        }
    }
    assert!(found_text);
    a.shutdown();
    b.shutdown();
}

#[test]
fn folder_send_sas_direct_ip_and_webdrop() {
    let dir_a = tempfile::tempdir().unwrap();
    let dir_b = tempfile::tempdir().unwrap();
    let b = test_node(dir_b.path(), "B", Some("654321"));
    let a = test_node(dir_a.path(), "A", None);

    // Direct-IP injection finds B without discovery.
    let observed = a
        .add_peer_by_ip(IpAddr::V4(Ipv4Addr::LOCALHOST), Some(b.tcp_port()))
        .unwrap();
    assert_eq!(observed.info.device_id, b.identity().device_id());
    assert_eq!(observed.via, "direct-ip");

    // Pairing yields the same SAS code on both sides.
    let outcome = a.pair_with_sas(endpoint(&b), "654321").unwrap();
    assert_eq!(outcome.sas_code.len(), 6);
    let server_sas = b.last_pairing_sas().expect("server SAS recorded");
    assert_eq!(server_sas.sas_code, outcome.sas_code);

    // Nested folder with an empty dir and a duplicate-content file.
    let root = dir_a.path().join("proj");
    fs::create_dir_all(root.join("src/deep")).unwrap();
    fs::create_dir_all(root.join("empty")).unwrap();
    fs::write(root.join("src/deep/a.txt"), b"alpha").unwrap();
    fs::write(root.join("src/b.txt"), b"alpha").unwrap();
    let big: Vec<u8> = (0..9_000_000u32).map(|i| (i % 241) as u8).collect();
    fs::write(root.join("big.bin"), &big).unwrap();

    // Interrupt mid-folder, then resume: per-file resume reuses chunks.
    let interrupted = a.send_folder(
        b.identity().device_id(),
        &root,
        SendOptions {
            parallel_streams: 1,
            chunk_delay_ms: 0,
            fail_after_chunks: Some(1),
        },
    );
    assert!(interrupted.is_err());
    let mut progress_events = 0usize;
    let receipt = a
        .send_folder_with_progress(
            b.identity().device_id(),
            &root,
            SendOptions::default(),
            &mut |_| progress_events += 1,
        )
        .unwrap();
    assert_eq!(receipt.total_files, 4);
    assert!(receipt.resumed_chunks > 0, "{receipt:?}");
    assert_eq!(progress_events, 4);
    let inbox = dir_b.path().join("inbox/proj");
    assert_eq!(fs::read(inbox.join("src/deep/a.txt")).unwrap(), b"alpha");
    assert_eq!(fs::read(inbox.join("src/b.txt")).unwrap(), b"alpha");
    assert_eq!(fs::read(inbox.join("big.bin")).unwrap(), big);
    assert!(inbox.join("empty").is_dir());

    // WebDrop through the node: explicit start, status, stop.
    let info = b
        .webdrop_start(Vec::new(), Duration::from_secs(60), 0)
        .unwrap();
    assert!(info.port > 0);
    assert!(info.urls[0].contains("token="));
    assert!(info.qr_svg.starts_with("<svg"));
    assert!(b.webdrop_status().is_some());
    b.webdrop_stop();
    assert!(b.webdrop_status().is_none());

    a.shutdown();
    b.shutdown();
}


#[test]
fn hidden_node_stops_announcing() {
    let dir = std::env::temp_dir().join(format!("continuum-hidden-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    let node = test_node(&dir, "hidden-test", None);

    assert!(!node.hidden(), "a fresh node is visible");

    let before = node.diagnostics().multicast_sent;
    node.announce_all().unwrap();
    let visible = node.diagnostics().multicast_sent;
    assert!(visible > before, "a visible node announces");

    node.set_hidden(true);
    assert!(node.hidden(), "hidden flag is set");
    node.announce_all().unwrap();
    assert_eq!(
        node.diagnostics().multicast_sent,
        visible,
        "a hidden node must not announce"
    );

    node.set_hidden(false);
    assert!(!node.hidden(), "hidden flag clears");
    let after_unhide = node.diagnostics().multicast_sent;
    assert!(
        after_unhide > visible,
        "unhiding announces again (set_hidden(false) announces immediately)"
    );

    let _ = fs::remove_dir_all(&dir);
}

/// عميل TLS متسامح مع الشهادة الذاتية — للاختبار المحلي فقط.
#[derive(Debug)]
struct AcceptAnyCert;

impl rustls::client::danger::ServerCertVerifier for AcceptAnyCert {
    fn verify_server_cert(
        &self,
        _end_entity: &rustls::pki_types::CertificateDer<'_>,
        _intermediates: &[rustls::pki_types::CertificateDer<'_>],
        _server_name: &rustls::pki_types::ServerName<'_>,
        _ocsp: &[u8],
        _now: rustls::pki_types::UnixTime,
    ) -> Result<rustls::client::danger::ServerCertVerified, rustls::Error> {
        Ok(rustls::client::danger::ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &rustls::pki_types::CertificateDer<'_>,
        _dss: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        Ok(rustls::client::danger::HandshakeSignatureValid::assertion())
    }

    fn verify_tls13_signature(
        &self,
        _message: &[u8],
        _cert: &rustls::pki_types::CertificateDer<'_>,
        _dss: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        Ok(rustls::client::danger::HandshakeSignatureValid::assertion())
    }

    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        vec![
            rustls::SignatureScheme::RSA_PKCS1_SHA256,
            rustls::SignatureScheme::ECDSA_NISTP256_SHA256,
            rustls::SignatureScheme::ED25519,
            rustls::SignatureScheme::RSA_PSS_SHA256,
        ]
    }
}

fn localsend_http_post(endpoint: SocketAddr, path: &str) -> String {
    use std::io::{Read, Write};
    let config = rustls::ClientConfig::builder()
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(AcceptAnyCert))
        .with_no_client_auth();
    let name = rustls::pki_types::ServerName::try_from("localhost").unwrap();
    let mut conn = rustls::ClientConnection::new(Arc::new(config), name).unwrap();
    let mut tcp = std::net::TcpStream::connect(endpoint).unwrap();
    let mut tls = rustls::Stream::new(&mut conn, &mut tcp);
    let body = "{}";
    let req = format!(
        "POST {path} HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
        body.len(), body
    );
    tls.write_all(req.as_bytes()).unwrap();
    tls.flush().unwrap();
    let mut out = Vec::new();
    let _ = tls.read_to_end(&mut out);
    String::from_utf8_lossy(&out).lines().next().unwrap_or_default().to_string()
}

/// بوابة PIN على مسار استلام LocalSend: مطلوب عند ضبطه، ومفتوحة افتراضيًا، وتتفتح تاني عند الإزالة.
#[test]
fn localsend_pin_gate_requires_matching_pin() {
    let dir = tempfile::tempdir().unwrap();
    let node = test_node(dir.path(), "PIN", None);
    let ep = endpoint(&node);
    let path = "/api/localsend/v2/prepare-upload";

    let open = localsend_http_post(ep, path);
    assert!(!open.contains("401"), "default (no PIN) must stay open: {open}");

    node.set_pin(Some("4821".to_string()));
    let missing = localsend_http_post(ep, path);
    assert!(missing.contains("401"), "missing PIN must be rejected: {missing}");
    let wrong = localsend_http_post(ep, &format!("{path}?pin=1111"));
    assert!(wrong.contains("401"), "wrong PIN must be rejected: {wrong}");
    let right = localsend_http_post(ep, &format!("{path}?pin=4821"));
    assert!(!right.contains("401"), "matching PIN must pass the gate: {right}");

    node.set_pin(None);
    let reopened = localsend_http_post(ep, path);
    assert!(!reopened.contains("401"), "clearing the PIN must reopen the gate: {reopened}");
}

/// منفذ مخصص: النواة بتحترم المنفذ اللي بيتحدد قبل التشغيل (اللي التطبيق بيمرره).
#[test]
fn node_binds_the_requested_port() {
    let dir = tempfile::tempdir().unwrap();
    let mut config = NodeConfig::new(dir.path().to_path_buf(), "PORT");
    config.bind_addr = IpAddr::V4(Ipv4Addr::LOCALHOST);
    config.tcp_port = 53987;
    config.discovery_tcp_ports = vec![53987];
    let node = Node::open(config).unwrap();
    node.start().unwrap();
    assert_eq!(node.tcp_port(), 53987);
    node.shutdown();
}

/// منفذ مشغول: التشغيل بيفشل، وبعد ما نرجع للمنفذ القديم النواة بتربط وتشتغل عادي.
#[test]
fn default_port_falls_back_when_busy() {
    use std::net::TcpListener;
    let dir = tempfile::tempdir().unwrap();
    let blocked = 53995u16;
    let blocker = TcpListener::bind(("127.0.0.1", blocked)).unwrap();

    let mut config = NodeConfig::new(dir.path().to_path_buf(), "FALLBACK");
    config.bind_addr = IpAddr::V4(Ipv4Addr::LOCALHOST);
    config.tcp_port = blocked;
    config.discovery_tcp_ports = vec![blocked];
    // المستخدم ماختارش منفذ → مسموح نجرّب اللي بعده
    config.allow_port_fallback = true;
    let node = Node::open(config).unwrap();
    node.start().expect("المنفذ المشغول مش يوقف النواة");
    let bound = node.tcp_port();
    assert_ne!(bound, blocked, "لازم نفتح منفذ تاني");

    // التشخيص لازم يقول المطلوب واللي اتفتح فعلًا
    let diag = node.diagnostics();
    let tcp = diag
        .listening
        .iter()
        .find(|entry| entry.name == "tcp")
        .expect("حالة مستمع TCP لازم تتسجّل");
    assert_eq!(tcp.port, blocked);
    assert_eq!(tcp.bound_port, Some(bound));
    assert!(tcp.ok);
    // وملاحظة صريحة من غير لوج
    assert!(
        diag.notes.iter().any(|note| note.contains(&bound.to_string())),
        "التبديل لازم يبان في الملاحظات: {:?}",
        diag.notes
    );
    node.shutdown();
    drop(blocker);
}

#[test]
fn occupied_port_fails_and_previous_port_recovers() {
    use std::net::TcpListener;
    let dir = tempfile::tempdir().unwrap();
    let blocker = TcpListener::bind(("127.0.0.1", 53990u16)).unwrap();

    let mut busy = NodeConfig::new(dir.path().to_path_buf(), "BUSY");
    busy.bind_addr = IpAddr::V4(Ipv4Addr::LOCALHOST);
    busy.tcp_port = 53990;
    busy.discovery_tcp_ports = vec![53990];
    let node = Node::open(busy).unwrap();
    assert!(node.start().is_err(), "starting on an occupied port must fail");
    node.shutdown();
    drop(blocker);

    // الرجوع للمنفذ القديم لازم ينجح
    let mut back = NodeConfig::new(dir.path().to_path_buf(), "BACK");
    back.bind_addr = IpAddr::V4(Ipv4Addr::LOCALHOST);
    back.tcp_port = 53990;
    back.discovery_tcp_ports = vec![53990];
    let node2 = Node::open(back).unwrap();
    node2.start().unwrap();
    assert_eq!(node2.tcp_port(), 53990);
    node2.shutdown();
}
