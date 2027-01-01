use super::*;
use storage::Target;
mod receive;
pub use receive::SpacePreview;
#[derive(Default, Serialize, Deserialize, Clone)]
#[serde(default)]
pub struct Settings {
    pub name: String,
    pub dir: PathBuf,
    pub adapter: String,
    pub trusted: HashMap<String, (String, bool)>,
    pub tray: bool,
    pub ask_dir: bool,
}
#[derive(Clone, Serialize, Deserialize, PartialEq, Debug)]
pub enum State {
    Waiting,
    Active,
    Paused,
    Cancelled,
    Done,
    Failed(String),
    Skipped,
}
impl State {
    pub fn busy(&self) -> bool {
        matches!(self, Self::Active | Self::Waiting)
    }
    pub fn label(&self) -> String {
        match self {
            Self::Waiting => "等待中",
            Self::Active => "传输中",
            Self::Paused => "已暂停",
            Self::Cancelled => "已取消",
            Self::Done => "已完成",
            Self::Failed(e) => return format!("失败 · {e}"),
            Self::Skipped => "未选中",
        }
        .into()
    }
}
#[derive(Clone, Serialize, Deserialize)]
pub struct Record {
    pub send: bool,
    pub name: String,
    pub peer: String,
    pub path: PathBuf,
    pub size: u64,
    pub text: Option<String>,
    pub time: u64,
}
// Clipboard images belong to every destination that can still retry them.
struct PendingCache(PathBuf);
impl Drop for PendingCache {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}
pub struct Job {
    cache: Mutex<Option<Arc<PendingCache>>>,
    pub uid: String,
    pub batch: String,
    pub record: Mutex<Record>,
    pub state: Mutex<State>,
    pub bytes: AtomicU64,
    pub source: Option<Source>,
    pub peer: Option<Peer>,
    pub abort: AtomicU8,
    pub socket: Mutex<Option<TcpStream>>,
    pub remote: Mutex<Option<(String, String)>>,
    pub ended: AtomicBool,
}
impl Job {
    pub fn new(
        batch: &str,
        record: Record,
        source: Option<Source>,
        peer: Option<Peer>,
    ) -> Arc<Self> {
        Arc::new(Self {
            uid: id(),
            cache: Mutex::new(None),
            batch: batch.into(),
            record: Mutex::new(record),
            state: Mutex::new(State::Waiting),
            bytes: AtomicU64::new(0),
            source,
            peer,
            abort: AtomicU8::new(0),
            socket: Mutex::new(None),
            remote: Mutex::new(None),
            ended: AtomicBool::new(false),
        })
    }
    pub fn check(&self) -> Result<()> {
        ensure!(self.abort.load(Relaxed) == 0, "已停止");
        Ok(())
    }
    pub fn attach(&self, s: &TcpStream) -> Result<()> {
        *self.socket.get_lock() = Some(s.try_clone()?);
        self.check()
    }
    pub fn stop(&self, pause: bool) {
        let mut st = self.state.get_lock();
        if !st.busy() && !(st.eq(&State::Paused) && !pause) {
            return;
        }
        self.abort.store(if pause { 1 } else { 2 }, Relaxed);
        *st = if pause {
            State::Paused
        } else {
            State::Cancelled
        };
        if let Some(s) = self.socket.get_lock().as_ref() {
            let _ = s.shutdown(Shutdown::Both);
        }
    }
    fn start(&self, s: &TcpStream, offset: u64) -> Result<()> {
        self.attach(s)?;
        let mut st = self.state.get_lock();
        self.check()?;
        self.bytes.store(offset, Relaxed);
        *st = State::Active;
        Ok(())
    }
    fn finish(&self, app: &App, result: Result<()>) {
        self.socket.get_lock().take();
        let mut st = self.state.get_lock();
        if result.is_ok() {
            *st = State::Done;
            let mut r = self.record.get_lock();
            r.time = now();
            self.bytes.store(r.size, Relaxed);
            let mut hist = app.history.get_lock();
            hist.insert(0, r.clone());
            hist.truncate(300);
            app.dirty.store(true, Relaxed);
        } else if st.busy() {
            *st = State::Failed(result.unwrap_err().to_string())
        }
        if matches!(*st, State::Done | State::Cancelled | State::Skipped) {
            self.cleanup()
        }
        self.ended.store(true, Relaxed);
    }
    pub fn cleanup(&self) {
        self.cache.get_lock().take();
    }
}
#[derive(Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Offer {
    pub sender_id: String,
    pub sender_name: String,
    pub sender_brand: String,
    pub files: Vec<Meta>,
    #[serde(default)]
    pub text_bytes: usize,
    pub batch: String,
}
impl Offer {
    fn validate(&self, pin: &str) -> Result<()> {
        ensure!(
            self.sender_id == pin
                && is_id(&self.batch)
                && lan::name_ok(&self.sender_name)
                && self.sender_brand.len() <= 240
        );
        ensure!(
            (self.files.is_empty() && (1..=MAX_TEXT).contains(&self.text_bytes))
                || ((1..=2000).contains(&self.files.len()) && self.text_bytes == 0)
        );
        let mut ids = HashSet::new();
        for m in &self.files {
            m.check()?;
            ensure!(ids.insert(&m.id))
        }
        Ok(())
    }
}
pub struct Decision {
    pub chosen: HashSet<String>,
    pub dir: PathBuf,
    pub trust: bool,
    pub auto_receive: bool,
}
pub struct Prompt {
    pub dir: PathBuf,
    pub space: Option<Arc<SpacePreview>>,
    pub uid: String,
    pub offer: Offer,
    pub tx: mpsc::SyncSender<Option<Decision>>,
    pub addr: Ipv4Addr,
}
struct Incoming {
    job: Arc<Job>,
    target: Option<Target>,
    // Remains in the session even after the upload worker takes the target.
    key: Option<String>,
    size: u64,
}
struct Session {
    pin: String,
    updated: Instant,
    files: HashMap<String, Incoming>,
    volume: Option<u32>,
}
pub struct App {
    pub root: PathBuf,
    pub identity: identity::Identity,
    pub cfg: Mutex<Settings>,
    pub network: Mutex<lan::Network>,
    pub jobs: Mutex<Vec<Arc<Job>>>,
    pub history: Mutex<Vec<Record>>,
    pub prompt: Mutex<Option<Prompt>>,
    pub message: Mutex<String>,
    pub dirty: AtomicBool,
    pub refresh: AtomicBool,
    pub quit: AtomicBool,
    offers: Mutex<HashMap<String, TcpStream>>,
    sessions: Mutex<HashMap<String, Session>>,
    config_io: Mutex<()>,
    pub toast: Mutex<String>,
}
impl App {
    pub fn load(root: PathBuf) -> Result<Arc<Self>> {
        let host = identity::host_id()?;
        let keys = root.join("data/identities");
        fs::create_dir_all(&keys)?;
        let identity = identity::Identity::load(&keys, &host)?;
        let root = root.join("data").join(&identity.pin);
        fs::create_dir_all(root.join("resume"))?;
        let dir = root.join("settings.bin");
        let cfg: Settings = if dir.try_exists()? {
            serde_json::from_slice(&identity::protect(&fs::read(dir)?, &identity.pin, false)?)?
        } else {
            Settings {
                name: std::env::var("COMPUTERNAME").unwrap_or("Windows PC".into()),
                tray: true,
                ..Default::default()
            }
        };
        let history = fs::read(root.join("history.bin"))
            .ok()
            .and_then(|b| identity::protect(&b, &identity.pin, false).ok())
            .and_then(|b| serde_json::from_slice(&b).ok())
            .unwrap_or_default();
        Ok(Arc::new(Self {
            root,
            identity,
            cfg: Mutex::new(cfg),
            history: Mutex::new(history),
            network: Mutex::default(),
            prompt: Mutex::default(),
            jobs: Mutex::default(),
            message: Mutex::default(),
            dirty: AtomicBool::new(false),
            refresh: AtomicBool::new(true),
            quit: AtomicBool::new(false),
            offers: Mutex::default(),
            sessions: Mutex::default(),
            config_io: Mutex::default(),
            toast: Mutex::default(),
        }))
    }
    pub fn inbox(&self) -> PathBuf {
        let p = self.cfg.get_lock().dir.clone();
        if p.as_os_str().is_empty() {
            self.root
                .parent()
                .unwrap()
                .parent()
                .unwrap()
                .join("收到的文件")
        } else {
            p
        }
    }
    pub fn save(&self, history: bool) -> Result<()> {
        let _guard = self.config_io.get_lock();
        let (p, data) = if history {
            (
                "history.bin",
                serde_json::to_vec(&*self.history.get_lock())?,
            )
        } else {
            ("settings.bin", serde_json::to_vec(&*self.cfg.get_lock())?)
        };
        storage::atomic(
            &self.root.join(p),
            &identity::protect(&data, &self.identity.pin, true)?,
        )
    }
    pub fn notify(&self, s: impl ToString) {
        *self.message.get_lock() = s.to_string()
    }
    pub fn trust(&self, pin: &str, name: &str) -> Result<()> {
        self.remember_device(pin, name, false)
    }
    pub fn remember_device(&self, pin: &str, name: &str, auto_receive: bool) -> Result<()> {
        // Trust for sending never silently grants (or revokes) incoming permission.
        {
            let mut cfg = self.cfg.get_lock();
            let t = cfg
                .trusted
                .entry(pin.into())
                .or_insert((name.into(), false));
            if auto_receive {
                t.1 = true;
            }
        }
        self.save(false)
    }
    pub fn announce(&self, kind: &str) -> Announcement {
        let name = self.cfg.get_lock().name.clone();
        let port = self.network.get_lock().port;
        Announcement {
            device_id: self.identity.pin.clone(),
            device_name: name,
            brand: "PC".into(),
            platform: "Windows".into(),
            port,
            protocol_version: 3,
            streaming: true,
            kind: kind.into(),
        }
    }
    fn release(&self, sid: &str, key: &str) {
        let mut all = self.sessions.get_lock();
        if let Some(s) = all.get_mut(sid) {
            s.updated = Instant::now();
            s.files.remove(key);
            if s.files.is_empty() {
                all.remove(sid);
            }
        }
    }
    pub fn maintain(&self) {
        let mut sessions = self.sessions.get_lock();
        sessions.retain(|_, s| {
            let expire = s.updated.elapsed().as_secs() > 900
                && !s
                    .files
                    .values()
                    .any(|entry| *entry.job.state.get_lock() == State::Active);
            s.files.retain(|_, entry| {
                let (j, t) = (&entry.job, &mut entry.target);
                if expire {
                    j.stop(true)
                }
                if j.abort.load(Relaxed) > 0 && j.socket.get_lock().is_none() {
                    if j.abort.load(Relaxed) == 2
                        && let Some(t) = t
                    {
                        t.discard()
                    }
                    j.ended.store(true, Relaxed);
                    return false;
                }
                true
            });
            !s.files.is_empty()
        });
    }
    pub fn serve(&self, s: TcpStream, addr: SocketAddrV4) -> Result<()> {
        let mut c = wire::accept(self, s, addr)?;
        while c.reusable {
            let h = wire::header(&mut c.io)?;
            c.reusable = h.keep;
            let req: Vec<_> = h.first.split(' ').collect();
            ensure!(req.len() == 3 && req[2] == "HTTP/1.1");
            let (path, query) = req[1].split_once('?').unwrap_or((req[1], ""));
            let params: HashMap<_, _> =
                query.split('&').filter_map(|s| s.split_once('=')).collect();
            let sid = h.session.as_str();
            let key = params.get("id").copied().unwrap_or("");
            match (req[0], path) {
                ("GET", "/info") if h.len == 0 => c.reply(json!(self.announce("HELLO")))?,
                ("POST", "/offer") => {
                    let offer: Offer = serde_json::from_slice(&wire::body(&mut c.io, h.len)?)?;
                    offer.validate(&c.remote)?;
                    let answer = self
                        .accept_offer(offer, *addr.ip(), &c.io.get_ref().sock)
                        .unwrap_or_else(|e| {
                            self.notify(e.to_string());
                            json!({"accepted":false,"message":e.to_string()})
                        });
                    c.reply(answer)?
                }
                ("POST", "/cancel") if h.len == 0 => {
                    let pause = params.get("pause") == Some(&"1");
                    {
                        let mut sessions = self.sessions.get_lock();
                        let s = sessions.get_mut(sid).context("已过期")?;
                        ensure!(s.pin == c.remote);
                        for (k, entry) in &s.files {
                            if key.is_empty() || k == key {
                                entry.job.stop(pause)
                            }
                        }
                    }
                    self.maintain();
                    c.reply(json!({}))?
                }
                ("POST", "/upload" | "/text") => {
                    let text = path == "/text";
                    ensure!(key.is_empty() == text);
                    let (job, mut target) = {
                        let mut all = self.sessions.get_lock();
                        let s = all.get_mut(sid).context("会话已过期")?;
                        ensure!(s.pin == c.remote);
                        let entry = s.files.get_mut(key).context("文件未授权")?;
                        let (j, t) = (&entry.job, &mut entry.target);
                        let mut st = j.state.get_lock();
                        ensure!(*st == State::Waiting);
                        let offset = if let Some(t) = t {
                            ensure!(
                                h.len == storage::part_len(t.meta.size, t.offset)?
                                    && params.get("offset").and_then(|x| x.parse::<u64>().ok())
                                        == Some(t.offset)
                            );
                            t.offset
                        } else {
                            ensure!(text && h.len == j.record.get_lock().size);
                            0
                        };
                        j.attach(&c.io.get_ref().sock)?;
                        *st = State::Active;
                        j.bytes.store(offset, Relaxed);
                        (j.clone(), t.take())
                    };
                    let result = (|| -> Result<String> {
                        if let Some(t) = &mut target {
                            let (digest, p) = t.receive(&mut c.io, &job)?;
                            job.record.get_lock().path = p;
                            Ok(digest)
                        } else {
                            let b = wire::body(&mut c.io, h.len)?;
                            let digest = sha(&b);
                            let msg = String::from_utf8(b)?;
                            ensure!(!msg.trim().is_empty());
                            job.record.get_lock().text = Some(msg);
                            Ok(digest)
                        }
                    })();
                    if job.abort.load(Relaxed) == 2
                        && let Some(t) = &mut target
                    {
                        t.discard()
                    }
                    self.release(sid, key);
                    match result {
                        Ok(digest) => {
                            job.finish(self, Ok(()));
                            let r = job.record.get_lock();
                            *self.toast.get_lock() = format!("已收到 {} 的 {}", r.peer, r.name);
                            c.reply(json!({"bytes":r.size,"digest":digest}))?
                        }
                        Err(e) => {
                            job.finish(self, Err(anyhow!(e.to_string())));
                            return Err(e);
                        }
                    }
                }
                _ => bail!("不支持的请求"),
            }
        }
        Ok(())
    }
}

#[derive(Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
struct Answer {
    accepted: bool,
    session_id: String,
    message: String,
    offsets: HashMap<String, u64>,
    completed: HashSet<String>,
    parallel: bool,
}
impl App {
    pub fn send(
        self: &Arc<Self>,
        peer: Peer,
        sources: Vec<Source>,
        msg: Option<String>,
    ) -> Result<Vec<Arc<Job>>> {
        self.send_many(vec![peer], sources, msg)
    }

    pub fn send_many(
        self: &Arc<Self>,
        peers: Vec<Peer>,
        sources: Vec<Source>,
        msg: Option<String>,
    ) -> Result<Vec<Arc<Job>>> {
        let mut seen = HashSet::new();
        ensure!(
            !peers.is_empty()
                && peers.iter().all(|p| {
                    p.a.valid()
                        && p.a.device_id != self.identity.pin
                        && seen.insert(p.a.device_id.clone())
                }),
            "设备列表无效或重复，请重新选择"
        );
        ensure!(sources.len() <= 2000, "一批最多 2000 个文件");
        ensure!(
            if sources.is_empty() {
                msg.as_ref()
                    .is_some_and(|s| !s.trim().is_empty() && s.len() <= MAX_TEXT)
            } else {
                msg.is_none()
            },
            "请选择文件或输入 128 KB 内的文本"
        );
        let caches: HashMap<_, _> = sources
            .iter()
            .filter(|s| s.cached)
            .map(|s| (s.meta.id.clone(), Arc::new(PendingCache(s.path.clone()))))
            .collect();
        let mut scheduled = Vec::with_capacity(peers.len());
        let mut all = Vec::new();
        for peer in peers {
            let batch = id();
            let mut jobs = vec![];
            let record = |name: String, path: PathBuf, size: u64, text| Record {
                send: true,
                peer: peer.a.device_name.clone(),
                name,
                path,
                size,
                text,
                time: now(),
            };
            for src in sources.iter().cloned() {
                let rec = record(src.meta.path(), src.path.clone(), src.meta.size, None);
                let cache = caches.get(&src.meta.id).cloned();
                let job = Job::new(&batch, rec, Some(src), Some(peer.clone()));
                *job.cache.get_lock() = cache;
                jobs.push(job)
            }
            if let Some(text) = msg.clone() {
                jobs.push(Job::new(
                    &batch,
                    record(
                        "文本消息".into(),
                        PathBuf::new(),
                        text.len() as u64,
                        Some(text),
                    ),
                    None,
                    Some(peer.clone()),
                ))
            }

            all.extend(jobs.iter().cloned());
            scheduled.push((peer, jobs));
        }
        self.jobs.get_lock().extend(all.iter().cloned());
        if scheduled.len() == 1 {
            let (peer, jobs) = scheduled.pop().unwrap();
            self.dispatch(peer, jobs);
        } else {
            // Each destination needs a separate offer, session and cancellation scope.
            // Bound simultaneous disk readers even when many devices are selected.
            let workers = scheduled.len().min(3);
            let pending = Arc::new(Mutex::new(scheduled.into_iter()));
            for _ in 0..workers {
                let app = self.clone();
                let pending = pending.clone();
                thread::spawn(move || {
                    loop {
                        let next = pending.get_lock().next();
                        let Some((peer, jobs)) = next else { break };
                        app.run_batch(peer, jobs);
                    }
                });
            }
        }
        Ok(all)
    }
    pub fn control(self: &Arc<Self>, uid: &str, batch: bool, action: &str) {
        let list = self.jobs.get_lock().clone();
        let Some(one) = list.iter().find(|j| j.uid == uid) else {
            return;
        };
        let items: Vec<_> = list
            .iter()
            .filter(|j| {
                if batch {
                    j.batch == one.batch
                } else {
                    j.uid == uid
                }
            })
            .cloned()
            .collect();
        if action == "retry" {
            let Some(mut peer) = one.peer.clone() else {
                return;
            };
            if let Some(new) = self.network.get_lock().peers.get(&peer.a.device_id) {
                peer = new.clone()
            }
            let mut retry = vec![];
            for j in items {
                let mut st = j.state.get_lock();
                if j.ended.load(Relaxed) && matches!(*st, State::Paused | State::Failed(_)) {
                    j.abort.store(0, Relaxed);
                    j.ended.store(false, Relaxed);
                    j.remote.get_lock().take();
                    *st = State::Waiting;
                    drop(st);
                    retry.push(j)
                }
            }
            if !retry.is_empty() {
                self.dispatch(peer, retry)
            }
            return;
        }
        let pause = action == "pause";
        let mut calls = HashSet::new();
        for j in items {
            {
                let st = j.state.get_lock();
                if !st.busy() && (pause || *st != State::Paused) {
                    continue;
                }
            }
            j.stop(pause);
            if !pause && j.ended.load(Relaxed) {
                j.cleanup()
            }
            if let Some((sid, key)) = j.remote.get_lock().clone() {
                calls.insert((sid, if batch { String::new() } else { key }));
            }
        }
        if batch
            || list
                .iter()
                .all(|j| j.batch != one.batch || !j.state.get_lock().busy())
        {
            let offers = self.offers.get_lock();
            for j in list.iter().filter(|j| j.batch == one.batch) {
                if let Some(s) = offers.get(&j.uid) {
                    let _ = s.shutdown(Shutdown::Both);
                }
            }
        }
        if !calls.is_empty()
            && let Some(peer) = one.peer.clone()
        {
            let app = self.clone();
            thread::spawn(move || {
                for (s, k) in calls {
                    app.cancel_remote(&peer, &s, &k, pause)
                }
            });
        }
        self.maintain()
    }
    fn cancel_remote(&self, peer: &Peer, sid: &str, k: &str, pause: bool) {
        if let Ok(mut c) = wire::connect(self, peer.addr, Some(&peer.a.device_id)) {
            let _ = c.request::<Value>(
                &format!("/cancel?id={k}&pause={}", u8::from(pause)),
                sid,
                &[],
            );
        }
    }
    fn dispatch(self: &Arc<Self>, peer: Peer, jobs: Vec<Arc<Job>>) {
        let app = self.clone();
        thread::spawn(move || app.run_batch(peer, jobs));
    }
    fn run_batch(&self, peer: Peer, jobs: Vec<Arc<Job>>) {
        let app = self;
        let result = if jobs.iter().any(|j| j.check().is_ok()) {
            app.transmit(&peer, &jobs)
        } else {
            Err(anyhow!("已停止"))
        };
        if let Err(e) = result {
            for j in &jobs {
                if !j.ended.load(Relaxed) {
                    j.finish(app, Err(anyhow!(e.to_string())))
                }
            }
        }
        let mut ok = 0;
        let mut pause = 0;
        let mut fail = 0;
        let mut reason = String::new();
        let mut cancel = 0;
        for j in &jobs {
            match &*j.state.get_lock() {
                State::Done => ok += 1,
                State::Failed(e) => {
                    fail += 1;
                    reason = e.clone()
                }
                State::Paused => pause += 1,
                _ => cancel += 1,
            }
        }
        let mut msg = format!("{} · 完成 {ok} 项", peer.a.device_name);
        if pause > 0 {
            msg += &format!("，暂停 {pause} 项")
        }
        if cancel > 0 {
            msg += &format!("，取消或跳过 {cancel} 项")
        }
        if fail > 0 {
            msg += &format!("，失败 {fail} 项 · {reason}")
        }
        app.notify(msg.clone());
        *app.toast.get_lock() = msg;
    }
    fn transmit(&self, peer: &Peer, jobs: &[Arc<Job>]) -> Result<()> {
        let connect = || wire::connect(self, peer.addr, Some(&peer.a.device_id));
        let mut c = connect()?;
        let text = jobs[0].record.get_lock().text.clone();
        let offer = Offer {
            sender_id: self.identity.pin.clone(),
            sender_name: self.cfg.get_lock().name.clone(),
            sender_brand: "PC".into(),
            batch: jobs[0].batch.clone(),
            files: jobs
                .iter()
                .filter_map(|j| j.source.as_ref().map(|s| s.meta.clone()))
                .collect(),
            text_bytes: text.as_ref().map_or(0, String::len),
        };
        offer.validate(&self.identity.pin)?;
        let body = serde_json::to_vec(&offer)?;
        let tag = jobs[0].uid.clone();
        {
            let mut offers = self.offers.get_lock();
            ensure!(jobs.iter().any(|j| j.check().is_ok()), "已停止");
            offers.insert(tag.clone(), c.socket().try_clone()?);
        }
        let answer = c.request("/offer", "", &body);
        {
            let mut offers = self.offers.get_lock();
            offers.remove(&tag);
        }
        let a: Answer = answer?;
        ensure!(
            a.accepted,
            "{}",
            if a.message.is_empty() {
                "对方拒绝了请求"
            } else {
                &a.message
            }
        );
        let sid = &a.session_id;
        ensure!(is_id(sid));
        if let Some(msg) = text {
            let j = &jobs[0];
            *j.remote.get_lock() = Some((sid.clone(), String::new()));
            if !c.reusable {
                c = connect()?
            }
            j.start(c.socket(), 0)?;
            let reply: Value = c.request("/text", sid, msg.as_bytes())?;
            ensure!(
                reply["bytes"] == msg.len() && reply["digest"] == sha(&msg),
                "文本校验失败"
            );
            j.finish(self, Ok(()));
            return Ok(());
        }
        let mut queue = Vec::new();
        let stopped = jobs.iter().all(|j| j.check().is_err());
        if stopped {
            self.cancel_remote(
                peer,
                sid,
                "",
                jobs.iter().any(|j| j.abort.load(Relaxed) == 1),
            );
            bail!("已停止")
        }
        for j in jobs {
            let key = &j.source.as_ref().unwrap().meta.id;
            *j.remote.get_lock() = Some((sid.clone(), key.clone()));
            if j.check().is_err() {
                self.cancel_remote(peer, sid, key, j.abort.load(Relaxed) == 1);
                j.finish(self, Err(anyhow!("已停止")))
            } else if a.completed.contains(key) {
                j.finish(self, Ok(()))
            } else if let Some(&off) = a.offsets.get(key) {
                queue.push((j, off));
            } else {
                *j.state.get_lock() = State::Skipped;
                j.finish(self, Err(anyhow!("未选中")))
            }
        }
        let next = std::sync::atomic::AtomicUsize::new(0);
        let drain = |mut con: Option<
            wire::Channel<rustls::StreamOwned<rustls::ClientConnection, TcpStream>>,
        >| {
            while let Some(&(j, off)) = queue.get(next.fetch_add(1, Relaxed)) {
                if j.abort.load(Relaxed) != 0 {
                    j.finish(self, Err(anyhow!("已停止")));
                    continue;
                }
                let src = j.source.as_ref().unwrap();
                let result = (|| -> Result<()> {
                    if con.as_ref().is_none_or(|c| !c.reusable) {
                        con = Some(connect()?)
                    }
                    let ch = con.as_mut().unwrap();
                    j.start(ch.socket(), off)?;
                    ch.upload(j, src, sid, off)
                })();
                if result.is_err() {
                    con = None
                }
                j.finish(self, result);
            }
        };
        thread::scope(|scope| {
            if a.parallel
                && queue.len() >= 4
                && queue
                    .iter()
                    .all(|(j, _)| j.record.get_lock().size <= 8 << 20)
            {
                scope.spawn(|| drain(None));
            }
            drain(Some(c))
        });
        Ok(())
    }
}
