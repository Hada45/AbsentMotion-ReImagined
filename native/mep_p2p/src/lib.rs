use std::collections::{HashMap, VecDeque};
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::Duration;

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Nonce};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use bytes::Bytes;
use futures_lite::StreamExt;
use iroh::address_lookup::MemoryLookup;
use iroh::endpoint::presets;
use iroh::endpoint::Connection;
use iroh::protocol::{AcceptError, ProtocolHandler, Router};
use iroh::{Endpoint, EndpointAddr, EndpointId, SecretKey};
use iroh_gossip::{Event as GossipEvent, Gossip, GossipSender, TopicId};
use jni::objects::{JClass, JObject, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::runtime::Runtime;
use tokio::sync::RwLock;

pub const MEP_ALPN: &[u8] = b"/absentmotion/mep/1";
const TICKET_PREFIX: &str = "AM-MEP1-";
const MAX_FRAME_BYTES: usize = 8 * 1024 * 1024;

#[derive(Clone, Serialize, Deserialize)]
struct RoomTicket {
    c: String,
    k: String,
    i: String,
    a: EndpointAddr,
}

#[derive(Clone)]
struct LocalRepoEntry {
    repo_dir: PathBuf,
    room_key: [u8; 32],
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "op")]
enum RpcRequest {
    GetManifest { repo_id: String },
    GetCommit { repo_id: String, commit_hash: String },
    GetBlob { repo_id: String, sha256: String, offset: u64 },
}

#[derive(Serialize, Deserialize)]
struct RpcHeader {
    ok: bool,
    error: Option<String>,
    total_bytes: u64,
}

struct EventQueue {
    lock: Mutex<VecDeque<String>>,
    cvar: Condvar,
}

impl EventQueue {
    fn new() -> Self {
        Self {
            lock: Mutex::new(VecDeque::new()),
            cvar: Condvar::new(),
        }
    }

    fn push(&self, json: String) {
        if let Ok(mut q) = self.lock.lock() {
            if q.len() > 256 {
                q.pop_front();
            }
            q.push_back(json);
            self.cvar.notify_one();
        }
    }

    fn poll(&self, timeout_ms: u64) -> Option<String> {
        let mut q = self.lock.lock().ok()?;
        if let Some(item) = q.pop_front() {
            return Some(item);
        }
        let (mut guard, _) = self
            .cvar
            .wait_timeout(q, Duration::from_millis(timeout_ms))
            .ok()?;
        guard.pop_front()
    }
}

#[derive(Clone)]
struct MepRpcHandler {
    repos: Arc<RwLock<HashMap<String, LocalRepoEntry>>>,
}

impl std::fmt::Debug for MepRpcHandler {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("MepRpcHandler").finish()
    }
}

impl ProtocolHandler for MepRpcHandler {
    async fn accept(&self, connection: Connection) -> Result<(), AcceptError> {
        let repos = self.repos.clone();
        if let Err(err) = handle_rpc_connection(connection, repos).await {
            let _ = err;
        }
        Ok(())
    }
}

struct NodeState {
    rt: Runtime,
    endpoint: Endpoint,
    mem_lookup: MemoryLookup,
    router: Router,
    gossip: Gossip,
    repos: Arc<RwLock<HashMap<String, LocalRepoEntry>>>,
    topics: Arc<RwLock<HashMap<String, GossipSender>>>,
    events: Arc<EventQueue>,
}

static NODE: OnceLock<Mutex<Option<NodeState>>> = OnceLock::new();

fn node_slot() -> &'static Mutex<Option<NodeState>> {
    NODE.get_or_init(|| Mutex::new(None))
}

fn derive_room_key(secret_hex: &str) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(b"am-mep-key:");
    hasher.update(secret_hex.trim().as_bytes());
    hasher.finalize().into()
}

fn derive_topic_id(secret_hex: &str) -> TopicId {
    let mut hasher = Sha256::new();
    hasher.update(b"am-mep-topic:");
    hasher.update(secret_hex.trim().as_bytes());
    let out: [u8; 32] = hasher.finalize().into();
    TopicId::from_bytes(out)
}

fn encrypt_box(key: &[u8; 32], plaintext: &[u8]) -> Result<Vec<u8>, String> {
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|e| e.to_string())?;
    let mut nonce_bytes = [0u8; 12];
    rand::thread_rng().fill_bytes(&mut nonce_bytes);
    let nonce = Nonce::from_slice(&nonce_bytes);
    let mut ct = cipher
        .encrypt(nonce, plaintext)
        .map_err(|e| e.to_string())?;
    let mut out = Vec::with_capacity(12 + ct.len());
    out.extend_from_slice(&nonce_bytes);
    out.append(&mut ct);
    Ok(out)
}

fn decrypt_box(key: &[u8; 32], data: &[u8]) -> Result<Vec<u8>, String> {
    if data.len() < 12 + 16 {
        return Err("ciphertext too short".to_string());
    }
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|e| e.to_string())?;
    let nonce = Nonce::from_slice(&data[..12]);
    cipher
        .decrypt(nonce, &data[12..])
        .map_err(|e| e.to_string())
}

fn is_valid_hex64(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit())
}

fn load_or_create_secret_key(storage_dir: &Path) -> Result<SecretKey, String> {
    fs::create_dir_all(storage_dir).map_err(|e| e.to_string())?;
    let key_file = storage_dir.join("node.key");
    if key_file.is_file() {
        let bytes = fs::read(&key_file).map_err(|e| e.to_string())?;
        if bytes.len() == 32 {
            let mut arr = [0u8; 32];
            arr.copy_from_slice(&bytes);
            return Ok(SecretKey::from_bytes(&arr));
        }
    }
    let mut raw = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut raw);
    let key = SecretKey::from_bytes(&raw);
    fs::write(&key_file, key.to_bytes()).map_err(|e| e.to_string())?;
    Ok(key)
}

async fn write_frame<W: AsyncWriteExt + Unpin>(w: &mut W, data: &[u8]) -> Result<(), String> {
    let len = data.len() as u32;
    w.write_all(&len.to_be_bytes())
        .await
        .map_err(|e| e.to_string())?;
    w.write_all(data).await.map_err(|e| e.to_string())?;
    Ok(())
}

async fn read_frame<R: AsyncReadExt + Unpin>(r: &mut R) -> Result<Vec<u8>, String> {
    let mut len_buf = [0u8; 4];
    r.read_exact(&mut len_buf)
        .await
        .map_err(|e| e.to_string())?;
    let len = u32::from_be_bytes(len_buf) as usize;
    if len > MAX_FRAME_BYTES {
        return Err("frame too large".to_string());
    }
    let mut buf = vec![0u8; len];
    r.read_exact(&mut buf).await.map_err(|e| e.to_string())?;
    Ok(buf)
}

async fn handle_rpc_connection(
    connection: Connection,
    repos: Arc<RwLock<HashMap<String, LocalRepoEntry>>>,
) -> Result<(), String> {
    let (mut send, mut recv) = connection.accept_bi().await.map_err(|e| e.to_string())?;
    let repo_id_bytes = read_frame(&mut recv).await?;
    let repo_id = String::from_utf8(repo_id_bytes).map_err(|e| e.to_string())?;
    let enc_req = read_frame(&mut recv).await?;

    let entry = {
        let map = repos.read().await;
        map.get(&repo_id).cloned()
    };
    let entry = match entry {
        Some(e) => e,
        None => {
            let hdr = RpcHeader {
                ok: false,
                error: Some("repo not found".to_string()),
                total_bytes: 0,
            };
            let _ = write_frame(&mut send, &serde_json::to_vec(&hdr).unwrap_or_default()).await;
            let _ = send.finish();
            let _ = tokio::time::timeout(Duration::from_secs(5), connection.closed()).await;
            return Ok(());
        }
    };

    let req_bytes = match decrypt_box(&entry.room_key, &enc_req) {
        Ok(b) => b,
        Err(_) => {
            let hdr = RpcHeader {
                ok: false,
                error: Some("invalid room key".to_string()),
                total_bytes: 0,
            };
            let _ = write_frame(&mut send, &serde_json::to_vec(&hdr).unwrap_or_default()).await;
            let _ = send.finish();
            let _ = tokio::time::timeout(Duration::from_secs(5), connection.closed()).await;
            return Ok(());
        }
    };
    let req: RpcRequest = serde_json::from_slice(&req_bytes).map_err(|e| e.to_string())?;

    match req {
        RpcRequest::GetManifest { repo_id: _ } => {
            let path = entry.repo_dir.join("manifest.json");
            match fs::read(&path) {
                Ok(bytes) => {
                    let hdr = RpcHeader {
                        ok: true,
                        error: None,
                        total_bytes: bytes.len() as u64,
                    };
                    let enc_hdr = encrypt_box(&entry.room_key, &serde_json::to_vec(&hdr).unwrap())?;
                    let enc_body = encrypt_box(&entry.room_key, &bytes)?;
                    write_frame(&mut send, &enc_hdr).await?;
                    write_frame(&mut send, &enc_body).await?;
                }
                Err(e) => {
                    let hdr = RpcHeader {
                        ok: false,
                        error: Some(e.to_string()),
                        total_bytes: 0,
                    };
                    let enc_hdr = encrypt_box(&entry.room_key, &serde_json::to_vec(&hdr).unwrap())?;
                    write_frame(&mut send, &enc_hdr).await?;
                }
            }
        }
        RpcRequest::GetCommit {
            repo_id: _,
            commit_hash,
        } => {
            if !is_valid_hex64(&commit_hash) {
                let hdr = RpcHeader {
                    ok: false,
                    error: Some("invalid commit hash".to_string()),
                    total_bytes: 0,
                };
                let enc_hdr = encrypt_box(&entry.room_key, &serde_json::to_vec(&hdr).unwrap())?;
                write_frame(&mut send, &enc_hdr).await?;
            } else {
                let path = entry
                    .repo_dir
                    .join("commits")
                    .join(format!("{commit_hash}.json"));
                match fs::read(&path) {
                    Ok(bytes) => {
                        let hdr = RpcHeader {
                            ok: true,
                            error: None,
                            total_bytes: bytes.len() as u64,
                        };
                        let enc_hdr =
                            encrypt_box(&entry.room_key, &serde_json::to_vec(&hdr).unwrap())?;
                        let enc_body = encrypt_box(&entry.room_key, &bytes)?;
                        write_frame(&mut send, &enc_hdr).await?;
                        write_frame(&mut send, &enc_body).await?;
                    }
                    Err(e) => {
                        let hdr = RpcHeader {
                            ok: false,
                            error: Some(e.to_string()),
                            total_bytes: 0,
                        };
                        let enc_hdr =
                            encrypt_box(&entry.room_key, &serde_json::to_vec(&hdr).unwrap())?;
                        write_frame(&mut send, &enc_hdr).await?;
                    }
                }
            }
        }
        RpcRequest::GetBlob {
            repo_id: _,
            sha256,
            offset,
        } => {
            let path = entry.repo_dir.join("blobs").join(&sha256);
            if !is_valid_hex64(&sha256) || !path.is_file() {
                let hdr = RpcHeader {
                    ok: false,
                    error: Some("blob not found".to_string()),
                    total_bytes: 0,
                };
                let enc_hdr = encrypt_box(&entry.room_key, &serde_json::to_vec(&hdr).unwrap())?;
                write_frame(&mut send, &enc_hdr).await?;
            } else {
                let mut file = File::open(&path).map_err(|e| e.to_string())?;
                let total = file.metadata().map_err(|e| e.to_string())?.len();
                let start = offset.min(total);
                file.seek(SeekFrom::Start(start))
                    .map_err(|e| e.to_string())?;
                let hdr = RpcHeader {
                    ok: true,
                    error: None,
                    total_bytes: total,
                };
                let enc_hdr = encrypt_box(&entry.room_key, &serde_json::to_vec(&hdr).unwrap())?;
                write_frame(&mut send, &enc_hdr).await?;

                let mut buf = vec![0u8; 64 * 1024];
                loop {
                    let n = file.read(&mut buf).map_err(|e| e.to_string())?;
                    if n == 0 {
                        write_frame(&mut send, &[]).await?;
                        break;
                    }
                    let enc_chunk = encrypt_box(&entry.room_key, &buf[..n])?;
                    write_frame(&mut send, &enc_chunk).await?;
                }
            }
        }
    }
    let _ = send.finish();
    let _ = tokio::time::timeout(Duration::from_secs(5), connection.closed()).await;
    Ok(())
}

async fn rpc_call_bytes(
    endpoint: &Endpoint,
    addr: EndpointAddr,
    repo_id: &str,
    room_key: &[u8; 32],
    req: &RpcRequest,
) -> Result<Vec<u8>, String> {
    let conn = tokio::time::timeout(Duration::from_secs(12), endpoint.connect(addr, MEP_ALPN))
        .await
        .map_err(|_| "connect timeout".to_string())?
        .map_err(|e| e.to_string())?;
    let (mut send, mut recv) = conn.open_bi().await.map_err(|e| e.to_string())?;
    write_frame(&mut send, repo_id.as_bytes()).await?;
    let req_json = serde_json::to_vec(req).map_err(|e| e.to_string())?;
    let enc_req = encrypt_box(room_key, &req_json)?;
    write_frame(&mut send, &enc_req).await?;
    let _ = send.finish();

    let raw_hdr = read_frame(&mut recv).await?;
    let hdr_bytes = decrypt_box(room_key, &raw_hdr).unwrap_or(raw_hdr);
    let hdr: RpcHeader = serde_json::from_slice(&hdr_bytes).map_err(|e| e.to_string())?;
    if !hdr.ok {
        conn.close(0u32.into(), b"err");
        return Err(hdr.error.unwrap_or_else(|| "rpc error".to_string()));
    }
    let enc_body = read_frame(&mut recv).await?;
    conn.close(0u32.into(), b"ok");
    decrypt_box(room_key, &enc_body)
}

async fn rpc_fetch_blob(
    endpoint: &Endpoint,
    addr: EndpointAddr,
    repo_id: &str,
    room_key: &[u8; 32],
    sha256: &str,
    dest_path: &Path,
) -> Result<u64, String> {
    if !is_valid_hex64(sha256) {
        return Err("invalid sha256".to_string());
    }
    if let Some(parent) = dest_path.parent() {
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let part_path = PathBuf::from(format!("{}.part", dest_path.display()));
    let existing_offset = if part_path.is_file() {
        fs::metadata(&part_path).map(|m| m.len()).unwrap_or(0)
    } else {
        0
    };

    let conn = tokio::time::timeout(Duration::from_secs(15), endpoint.connect(addr, MEP_ALPN))
        .await
        .map_err(|_| "connect timeout".to_string())?
        .map_err(|e| e.to_string())?;
    let (mut send, mut recv) = conn.open_bi().await.map_err(|e| e.to_string())?;
    write_frame(&mut send, repo_id.as_bytes()).await?;
    let req = RpcRequest::GetBlob {
        repo_id: repo_id.to_string(),
        sha256: sha256.to_string(),
        offset: existing_offset,
    };
    let enc_req = encrypt_box(room_key, &serde_json::to_vec(&req).map_err(|e| e.to_string())?)?;
    write_frame(&mut send, &enc_req).await?;
    let _ = send.finish();

    let raw_hdr = read_frame(&mut recv).await?;
    let hdr_bytes = decrypt_box(room_key, &raw_hdr).unwrap_or(raw_hdr);
    let hdr: RpcHeader = serde_json::from_slice(&hdr_bytes).map_err(|e| e.to_string())?;
    if !hdr.ok {
        return Err(hdr.error.unwrap_or_else(|| "blob fetch failed".to_string()));
    }

    let mut out = if existing_offset > 0 && existing_offset <= hdr.total_bytes {
        OpenOptions::new()
            .append(true)
            .open(&part_path)
            .map_err(|e| e.to_string())?
    } else {
        File::create(&part_path).map_err(|e| e.to_string())?
    };

    loop {
        let frame = read_frame(&mut recv).await?;
        if frame.is_empty() {
            break;
        }
        let plain = decrypt_box(room_key, &frame)?;
        out.write_all(&plain).map_err(|e| e.to_string())?;
    }
    conn.close(0u32.into(), b"ok");
    out.flush().map_err(|e| e.to_string())?;
    drop(out);

    let mut verify_file = File::open(&part_path).map_err(|e| e.to_string())?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; 64 * 1024];
    let mut total = 0u64;
    loop {
        let n = verify_file.read(&mut buf).map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        total += n as u64;
    }
    drop(verify_file);
    let actual = hex::encode(hasher.finalize());
    if !actual.eq_ignore_ascii_case(sha256) {
        let _ = fs::remove_file(&part_path);
        return Err(format!("sha256 mismatch: expected {sha256}, got {actual}"));
    }

    if fs::rename(&part_path, dest_path).is_err() {
        fs::copy(&part_path, dest_path).map_err(|e| e.to_string())?;
        let _ = fs::remove_file(&part_path);
    }
    Ok(total)
}

async fn ensure_gossip_topic(
    gossip: &Gossip,
    topics: &Arc<RwLock<HashMap<String, GossipSender>>>,
    events: &Arc<EventQueue>,
    secret_hex: &str,
    bootstrap: Vec<EndpointId>,
) -> Result<(), String> {
    {
        let map = topics.read().await;
        if let Some(sender) = map.get(secret_hex) {
            if !bootstrap.is_empty() {
                let _ = sender.join_peers(bootstrap).await;
            }
            return Ok(());
        }
    }
    let topic_id = derive_topic_id(secret_hex);
    let room_key = derive_room_key(secret_hex);
    let topic = gossip
        .subscribe(topic_id, bootstrap)
        .await
        .map_err(|e| e.to_string())?;
    let (sender, mut receiver) = topic.split();
    topics
        .write()
        .await
        .insert(secret_hex.to_string(), sender);

    let events_clone = events.clone();
    let secret_owned = secret_hex.to_string();
    tokio::spawn(async move {
        while let Some(item) = receiver.next().await {
            match item {
                Ok(GossipEvent::Received(msg)) => {
                    if let Ok(plain) = decrypt_box(&room_key, &msg.content) {
                        if let Ok(payload) = String::from_utf8(plain) {
                            let ev = serde_json::json!({
                                "kind": "gossip",
                                "roomSecret": secret_owned,
                                "fromNodeId": msg.delivered_from.to_string(),
                                "payload": payload,
                            });
                            events_clone.push(ev.to_string());
                        }
                    }
                }
                Ok(GossipEvent::NeighborUp(peer)) => {
                    let ev = serde_json::json!({
                        "kind": "neighbor_up",
                        "roomSecret": secret_owned,
                        "nodeId": peer.to_string(),
                    });
                    events_clone.push(ev.to_string());
                }
                Ok(GossipEvent::NeighborDown(peer)) => {
                    let ev = serde_json::json!({
                        "kind": "neighbor_down",
                        "roomSecret": secret_owned,
                        "nodeId": peer.to_string(),
                    });
                    events_clone.push(ev.to_string());
                }
                Ok(_) => {}
                Err(_) => break,
            }
        }
    });
    Ok(())
}

pub fn start_node_impl(storage_dir: &str) -> String {
    let mut guard = match node_slot().lock() {
        Ok(g) => g,
        Err(e) => return serde_json::json!({"ok": false, "error": e.to_string()}).to_string(),
    };
    if let Some(state) = guard.as_ref() {
        let addr = state.endpoint.addr();
        return serde_json::json!({
            "ok": true,
            "nodeId": state.endpoint.id().to_string(),
            "addr": addr,
        })
        .to_string();
    }

    let rt = match tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
    {
        Ok(r) => r,
        Err(e) => return serde_json::json!({"ok": false, "error": e.to_string()}).to_string(),
    };

    let secret = match load_or_create_secret_key(Path::new(storage_dir)) {
        Ok(k) => k,
        Err(e) => return serde_json::json!({"ok": false, "error": e}).to_string(),
    };

    let init: Result<
        (
            Endpoint,
            MemoryLookup,
            Router,
            Gossip,
            Arc<RwLock<HashMap<String, LocalRepoEntry>>>,
        ),
        String,
    > = rt.block_on(async {
        let mem_lookup = MemoryLookup::new();
        let endpoint = Endpoint::builder(presets::N0)
            .secret_key(secret)
            .address_lookup(mem_lookup.clone())
            .bind()
            .await
            .map_err(|e| e.to_string())?;
        let _ = tokio::time::timeout(Duration::from_secs(4), endpoint.online()).await;
        let repos = Arc::new(RwLock::new(HashMap::new()));
        let gossip = Gossip::builder().spawn(endpoint.clone());
        let rpc_handler = MepRpcHandler {
            repos: repos.clone(),
        };
        let router = Router::builder(endpoint.clone())
            .accept(iroh_gossip::ALPN, gossip.clone())
            .accept(MEP_ALPN, rpc_handler)
            .spawn();
        Ok((endpoint, mem_lookup, router, gossip, repos))
    });

    match init {
        Ok((endpoint, mem_lookup, router, gossip, repos)) => {
            let addr = endpoint.addr();
            let node_id = endpoint.id().to_string();
            *guard = Some(NodeState {
                rt,
                endpoint,
                mem_lookup,
                router,
                gossip,
                repos,
                topics: Arc::new(RwLock::new(HashMap::new())),
                events: Arc::new(EventQueue::new()),
            });
            serde_json::json!({
                "ok": true,
                "nodeId": node_id,
                "addr": addr,
            })
            .to_string()
        }
        Err(e) => serde_json::json!({"ok": false, "error": e}).to_string(),
    }
}

pub fn register_repo_impl(repo_id: &str, repo_dir: &str, secret_hex: &str) -> bool {
    let guard = match node_slot().lock() {
        Ok(g) => g,
        Err(_) => return false,
    };
    let Some(state) = guard.as_ref() else {
        return false;
    };
    let entry = LocalRepoEntry {
        repo_dir: PathBuf::from(repo_dir),
        room_key: derive_room_key(secret_hex),
    };
    state.rt.block_on(async {
        state.repos.write().await.insert(repo_id.to_string(), entry);
    });
    true
}

pub fn create_room_ticket_impl(repo_id: &str, short_code: &str, secret_hex: &str) -> String {
    let guard = match node_slot().lock() {
        Ok(g) => g,
        Err(e) => return serde_json::json!({"ok": false, "error": e.to_string()}).to_string(),
    };
    let Some(state) = guard.as_ref() else {
        return serde_json::json!({"ok": false, "error": "node not started"}).to_string();
    };
    let res: Result<String, String> = state.rt.block_on(async {
        let _ = tokio::time::timeout(Duration::from_secs(2), state.endpoint.online()).await;
        ensure_gossip_topic(&state.gossip, &state.topics, &state.events, secret_hex, vec![]).await?;
        let ticket = RoomTicket {
            c: short_code.to_string(),
            k: secret_hex.to_string(),
            i: repo_id.to_string(),
            a: state.endpoint.addr(),
        };
        let raw = serde_json::to_vec(&ticket).map_err(|e| e.to_string())?;
        Ok(format!("{TICKET_PREFIX}{}", URL_SAFE_NO_PAD.encode(raw)))
    });
    match res {
        Ok(t) => serde_json::json!({"ok": true, "ticket": t}).to_string(),
        Err(e) => serde_json::json!({"ok": false, "error": e}).to_string(),
    }
}

pub fn join_room_impl(ticket_str: &str) -> String {
    let trimmed = ticket_str.trim();
    let encoded = match trimmed.strip_prefix(TICKET_PREFIX) {
        Some(e) => e,
        None => {
            return serde_json::json!({"ok": false, "error": "invalid ticket prefix"}).to_string()
        }
    };
    let raw = match URL_SAFE_NO_PAD.decode(encoded) {
        Ok(r) => r,
        Err(e) => return serde_json::json!({"ok": false, "error": e.to_string()}).to_string(),
    };
    let ticket: RoomTicket = match serde_json::from_slice(&raw) {
        Ok(t) => t,
        Err(e) => return serde_json::json!({"ok": false, "error": e.to_string()}).to_string(),
    };

    let guard = match node_slot().lock() {
        Ok(g) => g,
        Err(e) => return serde_json::json!({"ok": false, "error": e.to_string()}).to_string(),
    };
    let Some(state) = guard.as_ref() else {
        return serde_json::json!({"ok": false, "error": "node not started"}).to_string();
    };

    let room_key = derive_room_key(&ticket.k);
    let host_addr = ticket.a.clone();
    let host_id = host_addr.id;

    let res: Result<String, String> = state.rt.block_on(async {
        state.mem_lookup.add_endpoint_info(host_addr.clone());
        let manifest_bytes = rpc_call_bytes(
            &state.endpoint,
            host_addr.clone(),
            &ticket.i,
            &room_key,
            &RpcRequest::GetManifest {
                repo_id: ticket.i.clone(),
            },
        )
        .await?;
        let manifest_str = String::from_utf8(manifest_bytes).map_err(|e| e.to_string())?;
        ensure_gossip_topic(
            &state.gossip,
            &state.topics,
            &state.events,
            &ticket.k,
            vec![host_id],
        )
        .await?;
        Ok(manifest_str)
    });

    match res {
        Ok(manifest_str) => serde_json::json!({
            "ok": true,
            "repoId": ticket.i,
            "shortCode": ticket.c,
            "roomSecret": ticket.k,
            "hostNodeId": host_id.to_string(),
            "hostAddr": host_addr,
            "manifestJson": manifest_str,
        })
        .to_string(),
        Err(e) => serde_json::json!({"ok": false, "error": e}).to_string(),
    }
}

pub fn broadcast_impl(secret_hex: &str, payload_json: &str) -> bool {
    let guard = match node_slot().lock() {
        Ok(g) => g,
        Err(_) => return false,
    };
    let Some(state) = guard.as_ref() else {
        return false;
    };
    let room_key = derive_room_key(secret_hex);
    let encrypted = match encrypt_box(&room_key, payload_json.as_bytes()) {
        Ok(e) => e,
        Err(_) => return false,
    };
    state.rt.block_on(async {
        let sender = state.topics.read().await.get(secret_hex).cloned();
        if let Some(s) = sender {
            s.broadcast(Bytes::from(encrypted)).await.is_ok()
        } else {
            false
        }
    })
}

pub fn fetch_blob_impl(
    peer_addr_json: &str,
    secret_hex: &str,
    repo_id: &str,
    sha256: &str,
    dest_path: &str,
) -> String {
    let addr: EndpointAddr = match serde_json::from_str(peer_addr_json) {
        Ok(a) => a,
        Err(e) => return serde_json::json!({"ok": false, "error": e.to_string()}).to_string(),
    };
    let guard = match node_slot().lock() {
        Ok(g) => g,
        Err(e) => return serde_json::json!({"ok": false, "error": e.to_string()}).to_string(),
    };
    let Some(state) = guard.as_ref() else {
        return serde_json::json!({"ok": false, "error": "node not started"}).to_string();
    };
    let room_key = derive_room_key(secret_hex);
    let res = state.rt.block_on(rpc_fetch_blob(
        &state.endpoint,
        addr,
        repo_id,
        &room_key,
        sha256,
        Path::new(dest_path),
    ));
    match res {
        Ok(bytes) => serde_json::json!({"ok": true, "bytes": bytes}).to_string(),
        Err(e) => serde_json::json!({"ok": false, "error": e}).to_string(),
    }
}

pub fn poll_event_impl(timeout_ms: u64) -> Option<String> {
    let events = {
        let guard = node_slot().lock().ok()?;
        guard.as_ref()?.events.clone()
    };
    events.poll(timeout_ms)
}

pub fn stop_node_impl() {
    let mut guard = match node_slot().lock() {
        Ok(g) => g,
        Err(_) => return,
    };
    if let Some(state) = guard.take() {
        let _ = state.rt.block_on(async {
            let _ = tokio::time::timeout(Duration::from_secs(2), state.router.shutdown()).await;
        });
    }
}

fn jstr(env: &mut JNIEnv, s: JString) -> String {
    env.get_string(&s)
        .map(|v| v.into())
        .unwrap_or_default()
}

fn to_jstr(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|v| v.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[cfg(target_os = "android")]
static ANDROID_CTX_GLOBAL: OnceLock<jni::objects::GlobalRef> = OnceLock::new();

fn catch_json<F: FnOnce() -> String>(f: F) -> String {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(s) => s,
        Err(payload) => {
            let msg = if let Some(s) = payload.downcast_ref::<&str>() {
                (*s).to_string()
            } else if let Some(s) = payload.downcast_ref::<String>() {
                s.clone()
            } else {
                "native panic".to_string()
            };
            serde_json::json!({"ok": false, "error": msg}).to_string()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_app_absentmotion_mep_MepP2pNative_nativeInitAndroidContext(
    env: JNIEnv,
    _cls: JClass,
    context: JObject,
) -> jboolean {
    #[cfg(target_os = "android")]
    {
        if ANDROID_CTX_GLOBAL.get().is_some() {
            return JNI_TRUE;
        }
        if context.is_null() {
            return JNI_FALSE;
        }
        let vm_ptr = match env.get_java_vm() {
            Ok(vm) => vm.get_java_vm_pointer(),
            Err(_) => return JNI_FALSE,
        };
        let global = match env.new_global_ref(context) {
            Ok(g) => g,
            Err(_) => return JNI_FALSE,
        };
        let ctx_ptr = global.as_raw();
        if ANDROID_CTX_GLOBAL.set(global).is_ok() {
            unsafe {
                ndk_context::initialize_android_context(vm_ptr.cast(), ctx_ptr.cast());
            }
        }
        JNI_TRUE
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (env, context);
        JNI_TRUE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_absentmotion_mep_MepP2pNative_nativeStartNode(
    mut env: JNIEnv,
    _cls: JClass,
    storage_dir: JString,
) -> jstring {
    let dir = jstr(&mut env, storage_dir);
    let out = catch_json(|| start_node_impl(&dir));
    to_jstr(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_app_absentmotion_mep_MepP2pNative_nativeRegisterLocalRepo(
    mut env: JNIEnv,
    _cls: JClass,
    repo_id: JString,
    repo_dir: JString,
    secret_hex: JString,
) -> jboolean {
    let id = jstr(&mut env, repo_id);
    let dir = jstr(&mut env, repo_dir);
    let sec = jstr(&mut env, secret_hex);
    if catch_unwind(AssertUnwindSafe(|| register_repo_impl(&id, &dir, &sec))).unwrap_or(false) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_absentmotion_mep_MepP2pNative_nativeCreateRoomTicket(
    mut env: JNIEnv,
    _cls: JClass,
    repo_id: JString,
    short_code: JString,
    secret_hex: JString,
) -> jstring {
    let id = jstr(&mut env, repo_id);
    let code = jstr(&mut env, short_code);
    let sec = jstr(&mut env, secret_hex);
    let out = catch_json(|| create_room_ticket_impl(&id, &code, &sec));
    to_jstr(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_app_absentmotion_mep_MepP2pNative_nativeJoinRoom(
    mut env: JNIEnv,
    _cls: JClass,
    ticket: JString,
) -> jstring {
    let t = jstr(&mut env, ticket);
    let out = catch_json(|| join_room_impl(&t));
    to_jstr(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_app_absentmotion_mep_MepP2pNative_nativeBroadcast(
    mut env: JNIEnv,
    _cls: JClass,
    secret_hex: JString,
    payload_json: JString,
) -> jboolean {
    let sec = jstr(&mut env, secret_hex);
    let payload = jstr(&mut env, payload_json);
    if catch_unwind(AssertUnwindSafe(|| broadcast_impl(&sec, &payload))).unwrap_or(false) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_absentmotion_mep_MepP2pNative_nativeFetchBlob(
    mut env: JNIEnv,
    _cls: JClass,
    peer_addr_json: JString,
    secret_hex: JString,
    repo_id: JString,
    sha256: JString,
    dest_path: JString,
) -> jstring {
    let addr = jstr(&mut env, peer_addr_json);
    let sec = jstr(&mut env, secret_hex);
    let id = jstr(&mut env, repo_id);
    let h = jstr(&mut env, sha256);
    let dst = jstr(&mut env, dest_path);
    let out = catch_json(|| fetch_blob_impl(&addr, &sec, &id, &h, &dst));
    to_jstr(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_app_absentmotion_mep_MepP2pNative_nativePollEvent(
    mut env: JNIEnv,
    _cls: JClass,
    timeout_ms: jint,
) -> jstring {
    let ms = timeout_ms.max(10) as u64;
    match catch_unwind(AssertUnwindSafe(|| poll_event_impl(ms))).ok().flatten() {
        Some(ev) => to_jstr(&mut env, &ev),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_app_absentmotion_mep_MepP2pNative_nativeStopNode(
    _env: JNIEnv,
    _cls: JClass,
) {
    let _ = catch_unwind(AssertUnwindSafe(stop_node_impl));
}
