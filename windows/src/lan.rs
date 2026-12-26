use super::*;
use std::net::{IpAddr, SocketAddr};
#[derive(Clone, Serialize, Deserialize, Debug)]
#[serde(rename_all = "camelCase", default)]
pub struct Announcement {
    #[serde(rename = "type")]
    pub kind: String,
    pub device_id: String,
    pub device_name: String,
    pub brand: String,
    pub platform: String,
    pub port: u16,
    pub protocol_version: u16,
    pub streaming: bool,
}
impl Default for Announcement {
    fn default() -> Self {
        Self {
            kind: "HELLO".into(),
            device_id: String::new(),
            device_name: String::new(),
            brand: String::new(),
            platform: "Android".into(),
            port: 53317,
            protocol_version: 3,
            streaming: false,
        }
    }
}
pub fn name_ok(s: &str) -> bool {
    !s.trim().is_empty()
        && s.encode_utf16().count() <= 80
        && !s
            .chars()
            .any(|c| c.is_control() || ('\u{202a}'..='\u{202e}').contains(&c))
}
impl Announcement {
    pub fn valid(&self) -> bool {
        pin(&self.device_id)
            && self.streaming
            && self.protocol_version == 3
            && self.port != 0
            && name_ok(&self.device_name)
            && self.platform.len() < 80
            && self.brand.len() <= 240
    }
}
#[derive(Clone, Debug)]
pub struct Peer {
    pub a: Announcement,
    pub addr: SocketAddrV4,
    pub manual: bool,
    pub last: Instant,
}
pub fn allowed(ip: Ipv4Addr) -> bool {
    ip.is_private() || ip == Ipv4Addr::LOCALHOST
}
#[derive(Clone, Debug, PartialEq)]
pub struct Nic {
    pub id: String,
    pub name: String,
    pub ip: Ipv4Addr,
    pub mask: u32,
    pub rank: u64,
}
#[derive(Default)]
pub struct Network {
    pub ip: Option<Ipv4Addr>,
    pub port: u16,
    pub nics: Vec<Nic>,
    pub peers: HashMap<String, Peer>,
    pub udp: bool,
}
pub fn adapters() -> Vec<Nic> {
    let mut all = vec![];
    for a in ipconfig::get_adapters().unwrap_or_default() {
        if a.oper_status() != ipconfig::OperStatus::IfOperStatusUp {
            continue;
        }
        let desc = format!("{} {}", a.description(), a.friendly_name()).to_lowercase();
        let virt = [
            "virtual",
            "hyper-v",
            "vmware",
            "vbox",
            "wsl",
            "loopback",
            "tun",
            "tap-",
            "vpn",
            "zerotier",
            "tailscale",
            "wireguard",
            "docker",
            "虚拟",
        ]
        .iter()
        .any(|x| desc.contains(x))
            || !matches!(
                a.if_type(),
                ipconfig::IfType::EthernetCsmacd | ipconfig::IfType::Ieee80211
            );
        for ip in a.ip_addresses() {
            if let IpAddr::V4(ip) = *ip
                && ip.is_private()
            {
                let prefix = a
                    .prefixes()
                    .iter()
                    .filter_map(|&(base, n)| {
                        if let IpAddr::V4(b) = base
                            && (1..32).contains(&n)
                            && ((ip.to_bits() ^ b.to_bits()) >> (32 - n)) == 0
                        {
                            Some(n)
                        } else {
                            None
                        }
                    })
                    .max()
                    .unwrap_or(24);
                all.push(Nic {
                    id: a.adapter_name().into(),
                    name: a.friendly_name().into(),
                    ip,
                    mask: u32::MAX << (32 - prefix),
                    rank: (virt as u64) * 10000000000
                        + (a.gateways().is_empty() as u64) * 1000000000
                        + a.ipv4_metric() as u64,
                });
            }
        }
    }
    all.sort_by_key(|n| n.rank);
    all
}
pub fn listen(app: Arc<App>, ip: Ipv4Addr, port: u16) -> Result<TcpListener> {
    let l = TcpListener::bind((ip, port)).or_else(|_| TcpListener::bind((ip, 0)))?;
    l.set_nonblocking(true)?;
    let mut n = app.network.get_lock();
    n.port = l.local_addr()?.port();
    n.ip = Some(ip);
    Ok(l)
}
fn serve(l: &TcpListener, app: &Arc<App>, count: &Arc<()>) {
    for _ in 0..8 {
        match l.accept() {
            Ok((s, SocketAddr::V4(addr)))
                if allowed(*addr.ip()) && Arc::strong_count(count) <= 24 =>
            {
                let app = app.clone();
                let mark = count.clone();
                thread::spawn(move || {
                    let _limit = mark;
                    let _ = app.serve(s, addr);
                });
            }
            Err(_) => break,
            _ => {}
        }
    }
}
fn discovery() -> Result<UdpSocket> {
    let s = socket2::Socket::new(socket2::Domain::IPV4, socket2::Type::DGRAM, None)?;
    s.set_reuse_address(true)?;
    s.bind(&SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, 53318).into())?;
    s.set_nonblocking(true)?;
    Ok(s.into())
}
fn announce(app: &App, udp: &UdpSocket, nic: &Nic, kind: &str) {
    if let Ok(bytes) = serde_json::to_vec(&app.announce(kind)) {
        let _ = udp.send_to(
            &bytes,
            (Ipv4Addr::from_bits(nic.ip.to_bits() | !nic.mask), 53318),
        );
        let _ = udp.send_to(&bytes, (Ipv4Addr::BROADCAST, 53318));
    }
}
fn messages(app: &App, rx: &UdpSocket, tx: &UdpSocket, nic: &Nic) {
    let mut b = [0; 4096];
    for _ in 0..16 {
        let Ok((n, SocketAddr::V4(from))) = rx.recv_from(&mut b) else {
            break;
        };
        if !allowed(*from.ip()) || (from.ip().to_bits() ^ nic.ip.to_bits()) & nic.mask != 0 {
            continue;
        }
        let Ok(a) = serde_json::from_slice::<Announcement>(&b[..n]) else {
            continue;
        };
        if a.device_id == app.identity.pin || !a.valid() {
            continue;
        }
        if a.kind == "DISCOVER" {
            let _ = tx.send_to(&serde_json::to_vec(&app.announce("HELLO")).unwrap(), from);
        }
        let mut net = app.network.get_lock();
        if net.peers.get(&a.device_id).is_some_and(|x| x.manual) {
            continue;
        }
        if a.kind == "BYE" {
            net.peers.remove(&a.device_id);
        } else if net.peers.len() < 128 || net.peers.contains_key(&a.device_id) {
            net.peers.insert(
                a.device_id.clone(),
                Peer {
                    addr: SocketAddrV4::new(*from.ip(), a.port),
                    a,
                    last: Instant::now(),
                    manual: false,
                },
            );
        }
    }
}
pub fn run(app: Arc<App>) {
    let mut last = Instant::now();
    let mut current: Option<Nic> = None;
    let mut listener = None;
    let count = Arc::new(());
    let mut udp = None;
    let mut sender = None;
    let mut previous = Instant::now();
    while !app.quit.load(Relaxed) {
        let refresh = app.refresh.swap(false, Relaxed);
        if refresh || last.elapsed().as_secs() >= 4 {
            let nics = adapters();
            let selected = app.cfg.get_lock().adapter.clone();
            let chosen = nics
                .iter()
                .find(|n| selected.is_empty() || n.id == selected)
                .cloned();
            {
                let mut net = app.network.get_lock();
                net.nics = nics;
                net.peers
                    .retain(|_, p| p.last.elapsed().as_secs() < if p.manual { 600 } else { 18 });
            }
            if chosen != current || listener.is_none() {
                if let (Some(s), Some(n)) = (&sender, &current) {
                    announce(&app, s, n, "BYE")
                }
                listener = None;
                sender = None;
                udp = None;
                {
                    let mut n = app.network.get_lock();
                    n.ip = None;
                    n.peers.clear();
                    n.port = 0;
                    n.udp = false;
                }
                current = chosen;
                if let Some(n) = &current {
                    match listen(app.clone(), n.ip, 53317) {
                        Ok(l) => listener = Some(l),
                        Err(e) => app.notify(e),
                    }
                    if let Ok(s) = UdpSocket::bind((n.ip, 0)) {
                        let _ = s.set_broadcast(true);
                        let _ = s.set_nonblocking(true);
                        sender = Some(s)
                    }
                }
            }
            if listener.is_some() && udp.is_none() {
                udp = discovery().ok();
                app.network.get_lock().udp = udp.is_some()
            }
            if let (Some(s), Some(n)) = (&sender, &current) {
                announce(&app, s, n, "DISCOVER")
            }
            last = Instant::now();
        }
        if let Some(l) = &listener {
            serve(l, &app, &count)
        }
        if let (Some(tx), Some(n)) = (&sender, &current) {
            if let Some(rx) = &udp {
                messages(&app, rx, tx, n)
            }
            messages(&app, tx, tx, n)
        }
        if previous.elapsed().as_secs() >= 1 {
            app.maintain();
            if app.dirty.swap(false, Relaxed)
                && let Err(e) = app.save(true)
            {
                app.notify(e)
            }
            previous = Instant::now();
        }
        thread::sleep(Duration::from_millis(80));
    }
    if let (Some(s), Some(n)) = (&sender, &current) {
        announce(&app, s, n, "BYE")
    }
}
