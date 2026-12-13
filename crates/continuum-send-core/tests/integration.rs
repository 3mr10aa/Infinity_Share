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
