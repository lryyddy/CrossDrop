use super::*;
use rustls::{ClientConnection, ServerConnection, StreamOwned};
type Client = StreamOwned<ClientConnection, TcpStream>;
type Server = StreamOwned<ServerConnection, TcpStream>;
pub struct Channel<S: Read> {
    pub io: BufReader<S>,
    pub remote: String,
    pub address: SocketAddrV4,
    pub reusable: bool,
    close: fn(&mut S),
}
impl<S: Read> Drop for Channel<S> {
    fn drop(&mut self) {
        (self.close)(self.io.get_mut())
    }
}
fn setup(s: &TcpStream) -> Result<()> {
    s.set_nonblocking(false)?;
    s.set_nodelay(true)?;
    s.set_read_timeout(Some(Duration::from_secs(12)))?;
    s.set_write_timeout(Some(Duration::from_secs(45)))?;
    let sock = socket2::SockRef::from(s);
    sock.set_recv_buffer_size(512 * 1024)?;
    sock.set_send_buffer_size(512 * 1024)?;
    Ok(())
}
pub fn connect(app: &App, addr: SocketAddrV4, expected: Option<&str>) -> Result<Channel<Client>> {
    ensure!(
        lan::allowed(*addr.ip()) && addr.port() > 0,
        "请输入有效的局域网 IPv4 地址和端口"
    );
    let s = socket2::Socket::new(socket2::Domain::IPV4, socket2::Type::STREAM, None)?;
    if !addr.ip().is_loopback() {
        let ip = app.network.get_lock().ip.context("尚未连接局域网")?;
        s.bind(&SocketAddrV4::new(ip, 0).into())?
    }
    s.connect_timeout(&addr.into(), Duration::from_secs(6))
        .context("连接失败，请检查网卡、地址和防火墙")?;
    let mut s: TcpStream = s.into();
    setup(&s)?;
    let mut tls = ClientConnection::new(app.identity.client.clone(), (*addr.ip()).into())?;
    while tls.is_handshaking() {
        tls.complete_io(&mut s)?;
    }
    let remote = sha(tls.peer_certificates().context("未提供设备证书")?[0].as_ref());
    ensure!(
        expected.is_none_or(|p| p == remote),
        "设备身份已改变，请重新核对"
    );
    ensure!(remote != app.identity.pin, "不能向本机发送");
    Ok(Channel {
        io: BufReader::with_capacity(65536, StreamOwned::new(tls, s)),
        remote,
        address: addr,
        reusable: true,
        close: |s| {
            s.conn.send_close_notify();
            let _ = s.flush();
        },
    })
}
pub fn accept(app: &App, mut s: TcpStream, address: SocketAddrV4) -> Result<Channel<Server>> {
    setup(&s)?;
    let mut tls = ServerConnection::new(app.identity.server.clone())?;
    while tls.is_handshaking() {
        tls.complete_io(&mut s)?;
    }
    let remote = sha(tls.peer_certificates().context("无设备证书")?[0].as_ref());
    ensure!(remote != app.identity.pin);
    s.set_read_timeout(Some(Duration::from_secs(60)))?;
    Ok(Channel {
        io: BufReader::with_capacity(65536, StreamOwned::new(tls, s)),
        remote,
        address,
        reusable: true,
        close: |s| {
            s.conn.send_close_notify();
            let _ = s.flush();
        },
    })
}
pub struct Header {
    pub first: String,
    pub len: u64,
    pub session: String,
    pub keep: bool,
}
pub fn header(input: &mut impl BufRead) -> Result<Header> {
    let mut limit = input.take(32768);
    let mut seen = HashSet::new();
    let mut len = None;
    let mut session = String::new();
    let mut keep = false;
    let mut first = String::new();
    limit.read_line(&mut first)?;
    ensure!(first.ends_with("\r\n"), "连接中断");
    loop {
        let mut line = String::new();
        limit.read_line(&mut line)?;
        ensure!(line.ends_with("\r\n"), "报文头无效");
        if line == "\r\n" {
            break;
        }
        let (k, v) = line.split_once(':').context("报文头错误")?;
        let k = k.trim().to_ascii_lowercase();
        let v = v.trim();
        ensure!(
            k != "transfer-encoding" && seen.insert(k.clone()),
            "报文头冲突"
        );
        match k.as_str() {
            "content-length" => len = Some(v.parse()?),
            "x-session" => session = v.to_string(),
            "connection" => keep = v.eq_ignore_ascii_case("keep-alive"),
            _ => {}
        }
    }
    Ok(Header {
        first: first.trim_end().into(),
        len: len.context("缺少报文长度")?,
        session,
        keep,
    })
}
pub fn body(input: &mut impl Read, n: u64) -> Result<Vec<u8>> {
    ensure!(n <= MAX_CONTROL, "报文过大");
    let mut b = vec![0; n as usize];
    input.read_exact(&mut b)?;
    Ok(b)
}
impl Channel<Client> {
    pub fn socket(&self) -> &TcpStream {
        &self.io.get_ref().sock
    }
    fn start(&mut self, path: &str, session: &str, len: u64) -> Result<()> {
        ensure!(self.reusable && (session.is_empty() || is_id(session)));
        self.socket()
            .set_read_timeout(Some(Duration::from_secs(match path {
                "/offer" => 900,
                "/info" => 10,
                _ => 60,
            })))?;
        let action = if path == "/info" { "GET" } else { "POST" };
        let token = if session.is_empty() {
            String::new()
        } else {
            format!("X-Session: {session}\r\n")
        };
        write!(
            self.io.get_mut(),
            "{action} {path} HTTP/1.1\r\nHost: {}\r\nContent-Length: {len}\r\n{token}Connection: keep-alive\r\n\r\n",
            self.address
        )?;
        Ok(())
    }
    fn response<T: serde::de::DeserializeOwned>(&mut self) -> Result<T> {
        self.io.get_mut().flush()?;
        let h = header(&mut self.io)?;
        self.reusable = h.keep;
        let b = body(&mut self.io, h.len)?;
        ensure!(
            h.first.starts_with("HTTP/1.1 200 "),
            "对方返回错误：{}",
            String::from_utf8_lossy(&b)
                .chars()
                .take(120)
                .collect::<String>()
        );
        Ok(serde_json::from_slice(&b)?)
    }
    pub fn request<T: serde::de::DeserializeOwned>(
        &mut self,
        path: &str,
        session: &str,
        data: &[u8],
    ) -> Result<T> {
        ensure!(data.len() as u64 <= MAX_CONTROL, "清单过大，请分批发送");
        self.start(path, session, data.len() as u64)?;
        self.io.get_mut().write_all(data)?;
        self.response()
    }
    pub fn upload(&mut self, job: &Job, src: &Source, session: &str, off: u64) -> Result<()> {
        let m = &src.meta;
        self.start(
            &format!("/upload?id={}&offset={off}", m.id),
            session,
            storage::part_len(m.size, off)?,
        )?;
        let hash = {
            let mut out = BufWriter::with_capacity(65536, self.io.get_mut());
            let h = storage::send(src, job, off, &mut out)?;
            out.flush()?;
            h
        };
        let reply: Value = self.response()?;
        ensure!(
            reply["bytes"] == m.size && reply["digest"] == hash,
            "回执校验失败"
        );
        Ok(())
    }
}
impl Channel<Server> {
    pub fn reply(&mut self, payload: Value) -> Result<()> {
        let b = serde_json::to_vec(&payload)?;
        let out = self.io.get_mut();
        let connection = if self.reusable { "keep-alive" } else { "close" };
        write!(
            out,
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: {connection}\r\n\r\n",
            b.len()
        )?;
        out.write_all(&b)?;
        out.flush()?;
        Ok(())
    }
}
pub fn probe(app: &App, addr: SocketAddrV4) -> Result<Peer> {
    let mut con = connect(app, addr, None)?;
    let a: Announcement = con.request("/info", "", &[])?;
    ensure!(
        a.valid() && a.device_id == con.remote,
        "身份不匹配或对方版本过旧，请升级"
    );
    Ok(Peer {
        addr,
        a,
        last: Instant::now(),
        manual: true,
    })
}
