//! CONTINUUM Share Phase 0 core.
//!
//! Shared Rust core for a cross-device send/share app: persistent device
//! identity and pairing, known-device presence, layered LAN discovery
//! (multicast + mDNS + subnet probe), chunked resumable parallel-stream TLS
//! transfer, and LocalSend protocol v2 compatibility. No UI lives here.

pub mod discovery;
pub mod identity;
pub mod localsend;
pub mod model;
pub mod node;
pub mod protocol;
pub mod store;
pub mod tls;
pub mod transfer;
pub mod util;
pub mod webdrop;

pub use discovery::{DiscoveryDiagnostics, RefreshReport};
pub use identity::Identity;
pub use model::{DeviceInfo, KnownDevice, ObservedDevice, PayloadKind, PresenceState};
pub use node::{
    FolderProgress, FolderReceipt, Node, NodeConfig, PairOutcome, PairingSas, SendOptions,
    TransferReceipt,
};
pub use store::DeviceListEntry;
pub use transfer::{PreparedPayload, DEFAULT_CHUNK_SIZE, DEFAULT_PARALLEL_STREAMS};
pub use util::{BoxError, Result};
pub use webdrop::{qr_svg, WebDropConfig, WebDropInfo, WebDropServer};
