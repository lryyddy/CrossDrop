#![windows_subsystem = "windows"]
#![cfg(target_arch = "x86_64")]
use anyhow::{Context, Result, anyhow, bail, ensure};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
use std::{
    collections::{HashMap, HashSet},
    fs::{self, File},
    io::{BufRead, BufReader, BufWriter, Read, Seek, SeekFrom, Write},
    net::{Ipv4Addr, Shutdown, SocketAddrV4, TcpListener, TcpStream, UdpSocket},
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex, MutexGuard,
        atomic::{AtomicBool, AtomicU8, AtomicU64, Ordering::Relaxed},
        mpsc,
    },
    thread,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
mod art;
mod desktop;
mod engine;
mod identity;
mod lan;
mod storage;
mod ui;
mod wire;
use engine::{App, Job, State};
use lan::{Announcement, Peer};
use storage::{Meta, Source};
const BLOCK: u64 = 4 << 20;
const MAX_TEXT: usize = 128 << 10;
const MAX_CONTROL: u64 = 2 << 20;
fn hex(bytes: &[u8]) -> String {
    const TABLE: &[u8] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        out.push(TABLE[(b >> 4) as usize] as char);
        out.push(TABLE[(b & 15) as usize] as char)
    }
    out
}
fn sha(bytes: impl AsRef<[u8]>) -> String {
    hex(&Sha256::digest(bytes))
}
fn id() -> String {
    let mut data = [0; 16];
    getrandom::fill(&mut data).expect("系统随机数不可用");
    hex(&data)
}
fn is_id(s: &str) -> bool {
    (1..=64).contains(&s.len())
        && s.bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"-_".contains(&c))
}
fn pin(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|c| b"0123456789abcdef".contains(&c))
}
fn code(s: &str) -> String {
    format!(
        "{:06}",
        s.chars()
            .fold(0u32, |n, c| (n * 16 + c.to_digit(16).unwrap_or(0))
                % 1000000)
    )
}
fn size(n: u64) -> String {
    if n >= 1 << 30 {
        format!("{:.2} GB", n as f64 / 1073741824.)
    } else if n >= 1 << 20 {
        format!("{:.1} MB", n as f64 / 1048576.)
    } else if n >= 1024 {
        format!("{:.1} KB", n as f64 / 1024.)
    } else {
        format!("{n} B")
    }
}
fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}
trait Lock<T> {
    fn get_lock(&self) -> MutexGuard<'_, T>;
}
impl<T> Lock<T> for Mutex<T> {
    fn get_lock(&self) -> MutexGuard<'_, T> {
        self.lock().unwrap_or_else(|e| e.into_inner())
    }
}
fn main() {
    if let Err(e) = ui::run() {
        desktop::alert(&format!("无法启动极速互传\n{e:#}"))
    }
}
#[cfg(test)]
mod tests;
