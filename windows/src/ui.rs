use super::*;
use slint::winit_030::{
    EventResult, WinitWindowAccessor,
    winit::event::WindowEvent,
    winit::keyboard::{Key, NamedKey},
};
use slint::{
    ComponentHandle, Image, ModelRc, Rgba8Pixel, SharedPixelBuffer, SharedString, Timer, TimerMode,
    VecModel,
};
use std::{cell::RefCell, rc::Rc};
slint::include_modules!();
mod media;
use media::Paste;
use slint::{Global, Model};

fn middle(s: &str, limit: usize) -> String {
    let n = s.chars().count();
    if n <= limit {
        return s.into();
    }
    let head = (limit - 1) / 2;
    format!(
        "{}…{}",
        s.chars().take(head).collect::<String>(),
        s.chars().skip(n - (limit - 1 - head)).collect::<String>()
    )
}
fn display_code(s: &str) -> String {
    let digits = code(s);
    format!("{} {}", &digits[..3], &digits[3..])
}
fn apply_contrast(w: &MainWindow) {
    use windows_sys::Win32::{
        Graphics::Gdi::*,
        UI::{Accessibility::*, WindowsAndMessaging::*},
    };
    let mut hc = HIGHCONTRASTW {
        cbSize: std::mem::size_of::<HIGHCONTRASTW>() as u32,
        ..Default::default()
    };
    let scheme = Theme::get(w);
    let high = unsafe {
        SystemParametersInfoW(
            SPI_GETHIGHCONTRAST,
            hc.cbSize,
            (&mut hc as *mut HIGHCONTRASTW).cast(),
            0,
        )
    } != 0
        && hc.dwFlags & HCF_HIGHCONTRASTON != 0;
    if high {
        let color = |i| {
            let n = unsafe { GetSysColor(i) };
            slint::Color::from_rgb_u8(n as u8, (n >> 8) as u8, (n >> 16) as u8)
        };
        scheme.set_paper(color(COLOR_WINDOW));
        scheme.set_text(color(COLOR_WINDOWTEXT));
        scheme.set_highlight(color(COLOR_HIGHLIGHT));
        scheme.set_highlighted(color(COLOR_HIGHLIGHTTEXT));
    }
    scheme.set_hc(high);
}
fn file_row(m: &Meta, selected: bool, incoming: bool) -> Item {
    let glyph = if incoming {
        if selected { "\u{e73a}" } else { "\u{e739}" }
    } else {
        match m.mime_type.split('/').next().unwrap_or("") {
            "image" => "\u{eb9f}",
            "video" => "\u{e714}",
            "audio" => "\u{e8d6}",
            _ => "\u{e8a5}",
        }
    };
    // The remote MIME field is free-form. Display a short local type label.
    let file_type = match m.mime_type.as_str() {
        "image/jpeg" => "JPEG 图片",
        "image/png" => "PNG 图片",
        "application/pdf" => "PDF 文档",
        "text/plain" => "文本文件",
        "application/zip" => "ZIP 压缩包",
        "application/vnd.android.package-archive" => "应用安装包",
        t if t.starts_with("video/") => "视频",
        t if t.starts_with("audio/") => "音频",
        t if t.starts_with("image/") => "图片",
        _ => "文件",
    };
    let mut r = item(
        &m.id,
        &middle(&m.name, if m.name.is_ascii() { 24 } else { 16 }),
        if m.folder.is_empty() {
            file_type
        } else {
            &m.folder
        },
        glyph,
    );
    r.info = size(m.size).into();
    r.full = m.path().into();
    r.selected = selected;
    if !incoming {
        r.c = "移除".into();
    }
    r
}
#[derive(Default)]
struct Meter {
    last: Option<(Instant, u64)>,
    idle: u8,
    label: String,
}
impl Meter {
    fn sample(&mut self, at: Instant, n: u64, total: u64) -> &str {
        if let Some((prev, bytes)) = self.last {
            let dt = at.duration_since(prev).as_secs_f64();
            if dt < 0.6 {
                return &self.label;
            }
            let rate = (n.saturating_sub(bytes) as f64 / dt) as u64;
            if rate > 0 {
                self.idle = 0;
                self.label = format!(
                    "{} / 秒   ·   约 {} 秒",
                    size(rate),
                    total.saturating_sub(n).div_ceil(rate)
                );
            } else {
                self.idle = self.idle.saturating_add(1);
                if self.idle >= 2 {
                    self.label = "等待数据   ·   剩余时间 —".into();
                }
            }
        }
        self.last = Some((at, n));
        &self.label
    }
}

fn rows(items: Vec<Item>) -> ModelRc<Item> {
    Rc::new(VecModel::from(items)).into()
}
fn item(key: &str, title: &str, desc: &str, icon: &str) -> Item {
    Item {
        key: key.into(),
        title: title.into(),
        desc: desc.into(),
        glyph: icon.into(),
        ..Default::default()
    }
}
fn icon(platform: &str) -> &'static str {
    if platform.eq_ignore_ascii_case("android") {
        "\u{e8ea}"
    } else {
        "\u{e7f8}"
    }
}
fn rgba(bytes: &[u8], w: u32, h: u32) -> Image {
    Image::from_rgba8(SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(
        bytes, w, h,
    ))
}
fn qr(text: &str) -> Result<Image> {
    let code = qrcode::QrCode::new(text)?;
    let w = code.width() + 8;
    let mut p = vec![255; w * w * 4];
    for y in 4..w - 4 {
        for x in 4..w - 4 {
            if code[(x - 4, y - 4)] == qrcode::Color::Dark {
                let i = (y * w + x) * 4;
                p[i..i + 3].copy_from_slice(&[13, 34, 60])
            }
        }
    }
    Ok(rgba(&p, w as u32, w as u32))
}
fn shown(p: &Path) -> String {
    p.to_string_lossy().trim_start_matches(r"\\?\").to_string()
}
fn short(s: &str, n: usize) -> String {
    let mut t = s.chars().take(n).collect::<String>();
    if t.len() < s.len() {
        t.push('…')
    }
    t
}
fn open_dialog(w: &MainWindow, kind: &str, title: &str, body: &str, button: &str) {
    w.set_receiving(false);
    w.set_heading(title.into());
    w.set_body(body.into());
    w.set_confirm(button.into());
    w.set_remember(false);
    w.set_input("".into());
    w.set_modal(kind.into());
}
fn display(w: &MainWindow) {
    let _ = w.show();
    w.window().with_winit_window(|x| {
        x.set_minimized(false);
        x.focus_window();
    });
}
fn space_message(
    space: Option<&engine::SpacePreview>,
    selected: &HashSet<String>,
    total: u64,
) -> (String, bool) {
    let Some(space) = space else {
        return ("正在检查目录和续传进度…".into(), false);
    };
    if let Some(err) = &space.error {
        return (err.clone(), false);
    }
    // The common case (no checkpoints) stays constant time on each click.
    let resumed: u64 = space
        .offsets
        .iter()
        .filter(|(id, _)| selected.contains(*id))
        .map(|(_, n)| n)
        .sum();
    let needed = total.saturating_sub(resumed);
    let short = space.shortage(needed);
    let detail = if short > 0 {
        format!("空间不足，还差 {}", size(short))
    } else {
        format!("已预留 {}", size(space.reserved))
    };
    (
        format!(
            "可用 {} · 本批需写入 {} · {detail}",
            size(space.free),
            size(needed)
        ),
        short == 0,
    )
}
enum Event {
    Added(Result<Vec<Source>>),
    Connected(Result<Peer>),
    Report(String),
    Clipboard(Result<Paste>),
}
struct View {
    last_render: Option<(bool, usize, usize, usize, u64)>,
    app: Arc<App>,
    tx: mpsc::Sender<Event>,
    rx: mpsc::Receiver<Event>,
    queue: Vec<Source>,
    message: Option<String>,
    selected: String,
    devices: Vec<Item>,
    trust: Vec<Item>,
    prompt: String,
    space: Option<Arc<engine::SpacePreview>>,
    chosen: HashSet<String>,
    dir: PathBuf,
    pending: String,
    open: PathBuf,
    action: String,
    shot: Option<Source>,
    records: Vec<Item>,
    links: HashMap<String, engine::Record>,
    cached_qr: String,
    awake: bool,
    speeds: HashMap<String, Meter>,
    snapshots: Vec<(State, bool)>,
    thumbnails: media::Thumbnails,
    pasting: bool,
    search_since: Instant,
    incoming_files: Vec<Meta>,
    file_index: HashMap<String, usize>,
    selected_size: u64,
    batch: String,
}
impl View {
    fn new(app: Arc<App>) -> Self {
        let (tx, rx) = mpsc::channel();
        Self {
            last_render: None,
            app,
            tx,
            rx,
            queue: vec![],
            message: None,
            selected: String::new(),
            devices: vec![],
            trust: vec![],
            prompt: String::new(),
            space: None,
            chosen: HashSet::new(),
            dir: PathBuf::new(),
            pending: String::new(),
            open: PathBuf::new(),
            action: String::new(),
            shot: None,
            records: vec![],
            links: HashMap::new(),
            cached_qr: String::new(),
            awake: false,
            speeds: HashMap::new(),
            snapshots: vec![],
            thumbnails: Default::default(),
            pasting: false,
            search_since: Instant::now(),
            incoming_files: vec![],
            file_index: HashMap::new(),
            selected_size: 0,
            batch: String::new(),
        }
    }
    fn status(&self, s: impl ToString) {
        self.app.notify(s)
    }
    fn queue_summary(&self, w: &MainWindow) {
        w.set_summary(if self.queue.is_empty() {
            "待发送".into()
        } else {
            format!(
                "待发送 {} 项 · {}",
                self.queue.len(),
                size(self.queue.iter().map(|s| s.meta.size).sum())
            )
            .into()
        })
    }
    fn update_queue(&mut self, w: &MainWindow) {
        self.thumbnails.reset();
        let mut list = vec![];
        if let Some(m) = &self.message {
            let mut row = item(
                "text",
                &short(m, 60),
                &format!("文本 · {}", size(m.len() as u64)),
                "\u{e8d2}",
            );
            row.c = "移除".into();
            list.push(row);
            w.set_summary("待发文本".into())
        } else {
            for s in &self.queue {
                list.push(file_row(&s.meta, false, false))
            }
            self.queue_summary(w)
        }
        w.set_queue(rows(list));
    }
    fn clear(&mut self, w: &MainWindow) {
        for s in self.queue.drain(..) {
            if s.cached {
                let _ = fs::remove_file(s.path);
            }
        }
        self.message = None;
        self.update_queue(w)
    }
    fn add(&mut self, w: &MainWindow, sources: Vec<Source>) -> Result<()> {
        ensure!(self.message.is_none(), "请先发送或移除当前文本");
        let mut known: HashSet<_> = self.queue.iter().map(|s| s.path.clone()).collect();
        let new: Vec<_> = sources
            .into_iter()
            .filter(|s| known.insert(s.path.clone()))
            .collect();
        ensure!(self.queue.len() + new.len() <= 2000, "一批最多 2000 个文件");
        let model = w.get_queue();
        if let Some(list) = model.as_any().downcast_ref::<VecModel<Item>>() {
            list.extend(new.iter().map(|s| file_row(&s.meta, false, false)));
            self.queue.extend(new);
            self.queue_summary(w);
        } else {
            self.queue.extend(new);
            self.update_queue(w);
        }
        w.set_page(0);
        Ok(())
    }
    fn scan(&self, paths: Vec<PathBuf>) {
        if paths.is_empty() {
            return;
        }
        self.status("正在读取文件清单…");
        let tx = self.tx.clone();
        thread::spawn(move || {
            let _ = tx.send(Event::Added(storage::scan(paths, false)));
        });
    }
    fn paste(&mut self, _: &MainWindow) -> Result<()> {
        ensure!(!self.pasting, "正在处理上一次粘贴");
        self.pasting = true;
        let tx = self.tx.clone();
        let cache = self.app.root.join("cache");
        thread::spawn(move || {
            let _ = tx.send(Event::Clipboard(media::read_paste(cache)));
        });
        Ok(())
    }
    fn editor(&mut self, w: &MainWindow, text: String) -> Result<()> {
        ensure!(
            self.queue.is_empty(),
            "文件与文本需分开发送，请先处理待发文件"
        );
        self.action = "text".into();
        open_dialog(
            w,
            "editor",
            "发送文本",
            "支持多行文字与链接，最多 128 KB。",
            if self.selected.is_empty() {
                "加入待发"
            } else {
                "发送文本"
            },
        );
        w.set_input(text.into());
        Ok(())
    }
    fn start(&mut self, w: &MainWindow, confirmed: bool) -> Result<()> {
        let peer = self
            .app
            .network
            .get_lock()
            .peers
            .get(&self.selected)
            .cloned()
            .context("设备已离线，请刷新后重试")?;
        if !confirmed
            && !self
                .app
                .cfg
                .get_lock()
                .trusted
                .contains_key(&peer.a.device_id)
        {
            self.action = "send".into();
            open_dialog(
                w,
                "pair",
                "核对设备码",
                &format!(
                    "{}   ·   {}\n\n请确认对方显示的设备码为  {}",
                    peer.a.device_name,
                    peer.addr,
                    display_code(&peer.a.device_id)
                ),
                "核对并发送",
            );
            return Ok(());
        }
        if confirmed && w.get_remember() {
            self.app.trust(&peer.a.device_id, &peer.a.device_name)?
        }
        self.thumbnails.interrupt();
        self.app
            .send(peer, self.queue.clone(), self.message.clone())?;
        self.queue.clear();
        self.message = None;
        self.update_queue(w);
        w.set_page(2);
        w.set_history(false);
        self.status("正在等待对方确认…");
        Ok(())
    }
    fn incoming(&mut self, w: &MainWindow) {
        let (uid, name, addr, sender, files, bytes, dir, space) = {
            let guard = self.app.prompt.get_lock();
            let Some(p) = guard.as_ref() else { return };
            let req = &p.offer;
            (
                p.uid.clone(),
                req.sender_name.clone(),
                p.addr,
                req.sender_id.clone(),
                req.files.clone(),
                req.text_bytes,
                p.dir.clone(),
                p.space.clone(),
            )
        };
        let trusted = self.app.cfg.get_lock().trusted.contains_key(&sender);
        let mut body = format!(
            "{name}   ·   {addr}   ·   {} {}",
            if trusted {
                "已信任"
            } else {
                "请核对设备码"
            },
            display_code(&sender)
        );
        self.incoming_files = files;
        self.file_index = self
            .incoming_files
            .iter()
            .enumerate()
            .map(|(i, m)| (m.id.clone(), i))
            .collect();
        let text = self.incoming_files.is_empty();
        if text {
            body += &format!("\n一条文本 · {}", size(bytes as u64));
        }
        self.dir = dir;
        self.space = space;
        self.prompt = uid;
        self.action = "incoming".into();
        open_dialog(
            w,
            if text { "pair" } else { "incoming" },
            "收到传输请求",
            &body,
            "接收",
        );
        w.set_receiving(true);
        self.select_all(w, true);
        self.show_path(w);
        display(w);
    }
    fn show_path(&self, w: &MainWindow) {
        let path = shown(&self.dir);
        w.set_path_label(middle(&path, 29).into());
        w.set_full_path(path.into());
    }
    fn selection(&self, w: &MainWindow) {
        let count = self.chosen.len();
        w.set_selected_count(count as i32);
        w.set_selection(
            format!(
                "已选 {count} / {} 项 · {}",
                self.incoming_files.len(),
                size(self.selected_size)
            )
            .into(),
        );
        if !self.incoming_files.is_empty() {
            let (message, ok) =
                space_message(self.space.as_deref(), &self.chosen, self.selected_size);
            w.set_space_status(message.into());
            w.set_space_ready(ok);
            w.set_confirm(format!("接收 {count} 项").into());
        }
    }
    fn select_all(&mut self, w: &MainWindow, on: bool) {
        self.chosen.clear();
        self.selected_size = 0;
        let items = self
            .incoming_files
            .iter()
            .map(|m| {
                if on {
                    self.chosen.insert(m.id.clone());
                    self.selected_size += m.size;
                }
                file_row(m, on, true)
            })
            .collect();
        w.set_options(rows(items));
        self.selection(w);
    }
    fn release_prompt(&mut self, w: &MainWindow) {
        self.prompt.clear();
        self.space = None;
        w.set_space_ready(false);
        w.set_space_status("".into());
        self.incoming_files.clear();
        self.file_index.clear();
        self.chosen.clear();
        w.set_receiving(false);
        w.set_options(Default::default());
    }
    fn answer(&mut self, w: &MainWindow, yes: bool) -> Result<()> {
        let mut p = self.app.prompt.get_lock();
        if let Some(req) = p.as_ref().filter(|p| p.uid == self.prompt) {
            ensure!(
                !yes || req.offer.files.is_empty() || !self.chosen.is_empty(),
                "请至少选择一项"
            );
            if yes && !req.offer.files.is_empty() {
                ensure!(
                    req.dir == self.dir
                        && space_message(req.space.as_deref(), &self.chosen, self.selected_size).1,
                    "请检查接收目录和剩余空间"
                );
            }
            let _ = req.tx.send(yes.then(|| engine::Decision {
                chosen: self.chosen.clone(),
                dir: self.dir.clone(),
                trust: w.get_remember(),
            }));
            p.take();
        }
        drop(p);
        self.release_prompt(w);
        if yes {
            w.set_page(2);
            w.set_history(false)
        }
        Ok(())
    }
    fn render_jobs(&mut self, w: &MainWindow, jobs: &[Arc<Job>]) {
        let mut list = vec![];
        let mut links = HashMap::new();
        let history = w.get_history();
        let model = w.get_records();
        let stable = !history
            && jobs.len() == self.records.len()
            && self.snapshots.len() == jobs.len()
            && jobs
                .iter()
                .rev()
                .zip(&self.records)
                .all(|(j, i)| i.key == j.uid);
        if !stable {
            self.snapshots.clear();
            self.speeds.clear();
        }
        let mut entry =
            |r: &engine::Record, k: &str, task: Option<(&Arc<Job>, State)>, index: usize| {
                let mut i = item(k, &r.name, "", if r.send { "\u{e898}" } else { "\u{e896}" });
                let mut detail = format!(
                    "{} {} · {}",
                    if r.send { "发往" } else { "来自" },
                    r.peer,
                    size(r.size)
                );
                let mut completed = history;
                if let Some((j, state)) = task {
                    let n = j.bytes.load(Relaxed);
                    completed = state == State::Done;
                    if state == State::Active {
                        let label = self.speeds.entry(k.into()).or_default().sample(
                            Instant::now(),
                            n,
                            r.size,
                        );
                        i.progress = (n as f64 / r.size.max(1) as f64).min(1.) as f32;
                        i.active = true;
                        i.info = format!(
                            "{:.0}%   ·   {}",
                            i.progress * 100.,
                            if label.is_empty() {
                                "正在计算速度"
                            } else {
                                label
                            }
                        )
                        .into();
                    } else {
                        self.speeds.remove(k);
                        detail += &format!(" · {}", state.label())
                    }
                    if state.busy() {
                        i.a = "暂停".into();
                        i.c = "取消".into();
                        i.b = "整批".into()
                    }
                    if matches!(state, State::Paused | State::Failed(_)) {
                        i.error = state != State::Paused;
                        if r.send && j.ended.load(Relaxed) {
                            i.a = if i.error { "重试" } else { "继续" }.into();
                            i.b = "整批".into()
                        } else if !r.send {
                            detail += " · 等待发送方继续"
                        }
                    }
                } else {
                    let age = now().saturating_sub(r.time);
                    detail += &if age < 60 {
                        " · 刚刚".to_string()
                    } else if age < 3600 {
                        format!(" · {} 分钟前", age / 60)
                    } else if age < 86400 {
                        format!(" · {} 小时前", age / 3600)
                    } else {
                        format!(" · {} 天前", age / 86400)
                    }
                }
                if completed {
                    if r.text.is_some() {
                        i.a = "查看文本".into();
                        i.b = "复制".into()
                    } else {
                        i.a = "打开".into();
                        i.b = "目录".into()
                    }
                }
                i.full = format!("{}\n{}", r.name, detail).into();
                i.desc = detail.into();
                if stable {
                    if self.records[index] != i {
                        self.links.insert(k.into(), r.clone());
                        model.set_row_data(index, i.clone());
                        self.records[index] = i;
                    }
                } else {
                    links.insert(k.to_owned(), r.clone());
                    list.push(i);
                }
            };
        if history {
            for (i, r) in self.app.history.get_lock().iter().enumerate() {
                entry(r, &format!("hist{i}"), None, i)
            }
        } else {
            for (idx, j) in jobs.iter().rev().enumerate() {
                let state = j.state.get_lock().clone();
                let ended = j.ended.load(Relaxed);
                if stable {
                    if state != State::Active
                        && self.snapshots[idx].0 == state
                        && self.snapshots[idx].1 == ended
                    {
                        continue;
                    }
                    self.snapshots[idx] = (state.clone(), ended);
                } else {
                    self.snapshots.push((state.clone(), ended));
                }
                let r = j.record.get_lock().clone();
                entry(&r, &j.uid, Some((j, state)), idx)
            }
        }
        if stable {
            return;
        }
        self.links = links;
        if self.records != list {
            w.set_records(rows(list.clone()));
            self.records = list
        }
    }
    fn sync(&mut self, w: &MainWindow) {
        let cfg = self.app.cfg.get_lock().clone();
        w.set_name(cfg.name.clone().into());
        w.set_tray(cfg.tray);
        w.set_ask_dir(cfg.ask_dir);
        let directory = shown(&self.app.inbox());
        w.set_directory(middle(&directory, 28).into());
        w.set_full_dir(directory.into());
        w.set_search_state(
            if self.search_since.elapsed().as_secs() < 6 {
                "正在查找附近设备"
            } else {
                "暂未发现设备"
            }
            .into(),
        );
        let net = self.app.network.get_lock();
        let name = net
            .nics
            .iter()
            .find(|n| Some(n.ip) == net.ip)
            .map(|n| n.name.as_str())
            .unwrap_or("未连接");
        w.set_adapter(
            format!(
                "{}{}",
                if cfg.adapter.is_empty() {
                    "自动 · "
                } else {
                    ""
                },
                name
            )
            .into(),
        );
        let address = net
            .ip
            .map(|ip| format!("{ip}:{}", net.port))
            .unwrap_or("未连接局域网".into());
        w.set_online(net.ip.is_some());
        w.set_address(address.clone().into());
        let key = format!("{}{}", cfg.name, address);
        if key != self.cached_qr
            && let Some(ip) = net.ip
        {
            let payload = json!({"kind":"LAN_DIRECT","ip":ip.to_string(),"port":net.port,"deviceName":cfg.name,"pin":self.app.identity.pin,"streaming":true});
            if let Ok(img) = qr(&format!("FASTDROP:{payload}")) {
                w.set_qr(img);
                self.cached_qr = key
            }
        }
        let mut entries: Vec<_> = net
            .peers
            .values()
            .map(|p| {
                let a = &p.a;
                let mut r = item(
                    &a.device_id,
                    &a.device_name,
                    &format!(
                        "{} · {}",
                        p.addr.ip(),
                        if cfg.trusted.contains_key(&a.device_id) {
                            "已信任"
                        } else {
                            "待核对"
                        }
                    ),
                    icon(&a.platform),
                );
                r.full = format!("{} · {} · {}", a.device_name, a.platform, p.addr).into();
                r.title = middle(&a.device_name, 12).into();
                r.selected = self.selected == a.device_id;
                r
            })
            .collect();
        entries.sort_by_key(|r| r.title.clone());
        if let Some(p) = net.peers.get(&self.selected) {
            w.set_target(middle(&p.a.device_name, 10).into());
            w.set_target_info(
                format!(
                    "{}   ·   {}",
                    p.addr,
                    if cfg.trusted.contains_key(&self.selected) {
                        "已信任设备"
                    } else {
                        "发送前核对设备码"
                    }
                )
                .into(),
            );
            w.set_target_full(format!("{} · {}", p.a.device_name, p.addr).into())
        } else {
            self.selected.clear();
            w.set_target_full("".into());
            w.set_target("".into())
        }
        drop(net);
        if entries != self.devices {
            w.set_devices(rows(entries.clone()));
            self.devices = entries
        }
        let mut trust: Vec<_> = cfg
            .trusted
            .iter()
            .map(|(k, (n, auto))| {
                let mut r = item(k, n, &format!("设备码 {}", display_code(k)), "\u{e72e}");
                r.full = n.as_str().into();
                r.a = if *auto {
                    "关闭自动接收"
                } else {
                    "开启自动接收"
                }
                .into();
                r.c = "移除".into();
                r
            })
            .collect();
        trust.sort_by_key(|t| t.key.clone());
        if self.trust != trust {
            w.set_trusted(rows(trust.clone()));
            self.trust = trust
        }
    }
    fn tick(&mut self, w: &MainWindow, tray: &mut Option<desktop::Tray>) {
        if let Some(t) = tray {
            let (show, exit) = t.poll();
            if show {
                display(w)
            }
            if exit {
                self.exit(w)
            }
            let msg = std::mem::take(&mut *self.app.toast.get_lock());
            if !msg.is_empty()
                && !w
                    .window()
                    .with_winit_window(|x| x.has_focus())
                    .unwrap_or(false)
            {
                t.notify(&msg)
            }
        }
        let show_jobs = w.window().is_visible() && w.get_page() == 2;
        let (active, jobs) = {
            let guard = self.app.jobs.get_lock();
            let count = guard
                .iter()
                .filter(|j| !j.ended.load(Relaxed) && j.state.get_lock().busy())
                .count();
            (count, if show_jobs { guard.clone() } else { Vec::new() })
        };
        self.thumbnails.tick(w, &self.queue, active > 0);
        if self.awake != (active > 0) {
            self.awake = active > 0;
            desktop::awake(self.awake)
        }
        if w.get_modal().is_empty() {
            while let Ok(event) = self.rx.try_recv() {
                let result = match event {
                    Event::Added(res) => res.and_then(|s| {
                        self.add(w, s)?;
                        self.status("已添加文件，请选择设备");
                        Ok(())
                    }),
                    Event::Connected(res) => res.map(|p| {
                        self.selected = p.a.device_id.clone();
                        self.app
                            .network
                            .get_lock()
                            .peers
                            .insert(self.selected.clone(), p);
                        self.status("双向 TLS 连接成功，已选中设备");
                        w.set_page(0);
                    }),
                    Event::Report(report) => {
                        self.action.clear();
                        open_dialog(w, "message", "网络诊断", &report, "");
                        Ok(())
                    }
                    Event::Clipboard(res) => {
                        self.pasting = false;
                        res.and_then(|clip| match clip {
                            Paste::Files(paths) => {
                                self.scan(paths);
                                Ok(())
                            }
                            Paste::Text(text) => self.editor(w, text),
                            Paste::Photo(mut pending, im) => {
                                if self.message.is_some() || self.queue.len() >= 2000 {
                                    bail!("请先处理待发文本或已满的文件队列")
                                }
                                self.shot = pending.0.take();
                                self.action = "preview".into();
                                w.set_preview(rgba(&im, im.width(), im.height()));
                                open_dialog(
                                    w,
                                    "preview",
                                    "截图预览",
                                    "PNG 图片 · 按 Enter 确认",
                                    if self.selected.is_empty() {
                                        "加入待发"
                                    } else {
                                        "加入并发送"
                                    },
                                );
                                Ok(())
                            }
                        })
                    }
                };
                if let Err(e) = result {
                    self.status(format!("{e:#}"))
                }
                if !w.get_modal().is_empty() {
                    break;
                }
            }
        }
        let incoming = self
            .app
            .prompt
            .get_lock()
            .as_ref()
            .map(|p| p.uid.clone())
            .unwrap_or_default();
        if !self.prompt.is_empty() && incoming != self.prompt {
            w.set_modal("".into());
            self.release_prompt(w);
            self.status("接收请求已过期")
        }
        if self.prompt.is_empty() && !incoming.is_empty() && w.get_modal().is_empty() {
            self.incoming(w)
        } else if !self.prompt.is_empty() && !self.incoming_files.is_empty() {
            let next = self
                .app
                .prompt
                .get_lock()
                .as_ref()
                .filter(|p| p.uid == self.prompt && p.dir == self.dir)
                .and_then(|p| p.space.clone());
            if let Some(next) = next
                && self
                    .space
                    .as_ref()
                    .is_none_or(|old| !Arc::ptr_eq(old, &next))
            {
                self.space = Some(next);
                self.selection(w);
            }
        }
        if !w.window().is_visible() {
            return;
        }
        w.set_running(if active > 0 {
            format!("传输中   {active} 项").into()
        } else {
            "".into()
        });
        if show_jobs && w.get_page() == 2 {
            let key = (
                w.get_history(),
                jobs.len(),
                active,
                self.app.history.get_lock().len(),
                now() / 10,
            );
            if self.last_render != Some(key)
                || (!w.get_history()
                    && (active > 0 || self.snapshots.iter().any(|(s, ended)| !ended && !s.busy())))
            {
                self.last_render = Some(key);
                self.render_jobs(w, &jobs)
            }
        } else {
            self.last_render = None
        }
        self.sync(w);
        w.set_status(self.app.message.get_lock().as_str().into());
    }
    fn exit(&mut self, w: &MainWindow) {
        if self
            .app
            .jobs
            .get_lock()
            .iter()
            .any(|j| j.state.get_lock().busy())
        {
            display(w);
            self.action = "exit".into();
            open_dialog(
                w,
                "message",
                "仍有任务进行中",
                "退出会中断本次传输。再次发送相同文件时，可以从已校验的断点继续。",
                "退出",
            );
        } else {
            let _ = slint::quit_event_loop();
        }
    }
    fn record(&mut self, w: &MainWindow, k: &str, n: i32) -> Result<()> {
        let Some(r) = self.links.get(k).cloned() else {
            return Ok(());
        };
        let j = self
            .app
            .jobs
            .get_lock()
            .iter()
            .find(|j| j.uid == k)
            .cloned();
        if let Some(j) = j.filter(|task| *task.state.get_lock() != State::Done) {
            let st = j.state.get_lock().clone();
            if n == 0 {
                open_dialog(
                    w,
                    "message",
                    "任务详情",
                    &format!("{}\n{}\n{}", short(&r.name, 65), size(r.size), st.label()),
                    "",
                );
                self.action.clear()
            }
            if n == 1 {
                self.app
                    .control(k, false, if st.busy() { "pause" } else { "retry" })
            }
            if n == 3 {
                self.app.control(k, false, "cancel")
            }
            if n == 2 {
                self.batch = k.into();
                self.action = "batch".into();
                open_dialog(
                    w,
                    "options",
                    "整批操作",
                    &format!("仅影响与「{}」同批的任务。", middle(&r.name, 26)),
                    "",
                );
                let mut v = vec![item("pause", "暂停整批", "保留已校验的分块", "\u{e769}")];
                if r.send {
                    v.push(item(
                        "retry",
                        "继续或重试",
                        "只处理已暂停和失败项",
                        "\u{e768}",
                    ))
                }
                v.push(item("cancel", "取消整批", "取消剩余的传输任务", "\u{e711}"));
                w.set_options(rows(v));
            }
            return Ok(());
        }
        if let Some(text) = r.text {
            if n == 2 {
                arboard::Clipboard::new()?.set_text(text)?;
                self.status("已复制文本")
            } else {
                self.action = "copy".into();
                open_dialog(w, "view", "文本消息", &short(&r.peer, 40), "复制");
                w.set_input(text.into());
            }
        } else if n == 2 || n == 0 {
            desktop::open(r.path.parent().context("没有目录")?)?
        } else {
            ensure!(r.path.exists(), "文件已移动或截图缓存已清理");
            self.open = r.path;
            self.action = "open".into();
            open_dialog(
                w,
                "message",
                "打开文件",
                &format!(
                    "{}\n请仅打开来源可信的文件。",
                    &short(&shown(&self.open), 120)
                ),
                "打开",
            )
        }
        Ok(())
    }
    fn ok(&mut self, w: &MainWindow) -> Result<()> {
        let value = w.get_input().to_string();
        let mode = self.action.clone();
        match mode.as_str() {
            "incoming" => self.answer(w, true)?,
            "text" => {
                ensure!(
                    !value.trim().is_empty() && value.len() <= MAX_TEXT,
                    "请填写 128 KB 以内的文本"
                );
                self.message = Some(value);
                self.update_queue(w);
                w.set_page(0)
            }
            "preview" => {
                let s = self.shot.as_ref().context("无截图")?.clone();
                self.add(w, vec![s])?;
                self.shot.take();
                w.set_preview(Image::default())
            }
            "send" => self.start(w, true)?,
            "copy" => {
                arboard::Clipboard::new()?.set_text(value)?;
                self.status("已复制文本")
            }
            "connect" => {
                let value = value.trim();
                let addr: SocketAddrV4 = if let Ok(ip) = value.parse::<Ipv4Addr>() {
                    SocketAddrV4::new(ip, 53317)
                } else {
                    value.parse().context("请输入 IPv4 或 IPv4:端口")?
                };
                let tx = self.tx.clone();
                let app = self.app.clone();
                self.status("正在连接…");
                thread::spawn(move || {
                    let _ = tx.send(Event::Connected(wire::probe(&app, addr)));
                });
            }
            "open" => desktop::open(&self.open)?,
            "rename" => {
                ensure!(lan::name_ok(&value), "名称不能为空或超过 80 个字符");
                self.app.cfg.get_lock().name = value.trim().into();
                self.app.save(false)?;
                self.app.refresh.store(true, Relaxed);
            }
            "exit" => {
                let _ = slint::quit_event_loop();
            }
            "clear" => {
                self.app.history.get_lock().clear();
                self.app.save(true)?
            }
            "auto" => {
                if let Some(t) = self.app.cfg.get_lock().trusted.get_mut(&self.pending) {
                    t.1 = true
                }
                self.app.save(false)?
            }
            _ => {}
        }
        w.set_modal("".into());
        self.action.clear();
        if matches!(mode.as_str(), "preview" | "text") && !self.selected.is_empty() {
            self.start(w, false)?
        }
        Ok(())
    }
    fn act(&mut self, w: &MainWindow, a: &str, k: &str, n: i32) -> Result<()> {
        self.last_render = None;
        match a {
            "file" => {
                if let Some(paths) = rfd::FileDialog::new().pick_files() {
                    self.scan(paths)
                }
            }
            "folder" => {
                if let Some(p) = rfd::FileDialog::new().pick_folder() {
                    self.scan(vec![p])
                }
            }
            "text" => self.editor(w, self.message.clone().unwrap_or_default())?,
            "device" => {
                self.selected = k.into();
                self.sync(w)
            }
            "refresh" => {
                self.search_since = Instant::now();
                self.app.refresh.store(true, Relaxed);
                self.status("正在刷新附近设备…")
            }
            "connect" => {
                self.action = a.into();
                open_dialog(
                    w,
                    "input",
                    "手动连接",
                    "输入对方的 IPv4 地址，例如 192.168.1.8:53317。省略端口时使用 53317。",
                    "连接",
                )
            }
            "send" => self.start(w, false)?,
            "queue" => {
                if k == "text" && n == 0 {
                    self.editor(w, self.message.clone().unwrap_or_default())?
                } else if n == 3 {
                    if k == "text" {
                        self.message = None;
                        self.update_queue(w);
                    } else if let Some(i) = self.queue.iter().position(|s| s.meta.id == k) {
                        let removed = self.queue.remove(i);
                        if removed.cached {
                            let _ = fs::remove_file(removed.path);
                        }
                        let model = w.get_queue();
                        if let Some(list) = model.as_any().downcast_ref::<VecModel<Item>>() {
                            list.remove(i);
                            self.queue_summary(w);
                        } else {
                            self.update_queue(w);
                        }
                    }
                }
            }
            "empty" => self.clear(w),
            "record" => self.record(w, k, n)?,
            "clear" => {
                if w.get_history() {
                    self.action = "clear".into();
                    open_dialog(
                        w,
                        "message",
                        "清空历史记录",
                        "只删除历史记录，已接收的文件仍保留。",
                        "清空",
                    )
                } else {
                    self.app.jobs.get_lock().retain(|j| {
                        let keep = !j.ended.load(Relaxed) || *j.state.get_lock() == State::Paused;
                        if !keep {
                            j.cleanup()
                        }
                        keep
                    })
                }
            }
            "trust" => {
                if n == 0 {
                    return Ok(());
                }
                {
                    let mut cfg = self.app.cfg.get_lock();
                    if n == 3 {
                        cfg.trusted.remove(k);
                    } else if let Some(t) = cfg.trusted.get_mut(k) {
                        if t.1 {
                            t.1 = false
                        } else {
                            self.pending = k.into();
                            self.action = "auto".into();
                            open_dialog(
                                w,
                                "message",
                                "开启自动接收",
                                &format!(
                                    "将自动接收来自 {} 的文件和文本。仅为本人或可信设备开启。",
                                    short(&t.0, 40)
                                ),
                                "开启",
                            );
                            return Ok(());
                        }
                    }
                }
                self.app.save(false)?
            }
            "ask" | "tray" => {
                {
                    let mut c = self.app.cfg.get_lock();
                    if a == "tray" {
                        c.tray = !c.tray
                    } else {
                        c.ask_dir = !c.ask_dir
                    }
                }
                self.app.save(false)?
            }
            "startup" => {
                let res = desktop::set_startup(!desktop::startup());
                w.set_startup(desktop::startup());
                res?
            }
            "rename" => {
                self.action = a.into();
                open_dialog(
                    w,
                    "input",
                    "编辑设备名称",
                    "名称将显示给同一局域网内的其他设备。",
                    "保存",
                );
                w.set_input(w.get_name())
            }
            "inbox" => {
                let p = self.app.inbox();
                if self.app.cfg.get_lock().dir.as_os_str().is_empty() {
                    fs::create_dir_all(&p)?
                }
                desktop::open(&p)?
            }
            "dir" | "change" => {
                if let Some(p) = rfd::FileDialog::new().pick_folder() {
                    if a == "change" {
                        {
                            let mut guard = self.app.prompt.get_lock();
                            let req = guard
                                .as_mut()
                                .filter(|req| req.uid == self.prompt)
                                .context("接收请求已过期")?;
                            req.dir = p.clone();
                            req.space = None;
                        }
                        self.dir = p;
                        self.space = None;
                        self.show_path(w);
                        self.selection(w);
                    } else {
                        self.app.cfg.get_lock().dir = p;
                        self.app.save(false)?
                    }
                }
            }
            "default-dir" => {
                self.app.cfg.get_lock().dir.clear();
                self.app.save(false)?
            }
            "all" => self.select_all(w, self.chosen.len() != self.incoming_files.len()),
            "diag" => {
                let app = self.app.clone();
                let tx = self.tx.clone();
                self.status("正在读取本机防火墙规则…");
                thread::spawn(move || {
                    let result = desktop::diagnostic(&app).unwrap_or_else(|e| e.to_string());
                    app.notify("网络检查已结束");
                    let _ = tx.send(Event::Report(result));
                });
            }
            "adapter" => {
                self.action = a.into();
                open_dialog(
                    w,
                    "options",
                    "选择网卡",
                    "自动模式优先使用物理网卡。切换后请重新扫描二维码。",
                    "",
                );
                let mut v = vec![item("", "自动选择", "根据当前网络优先级选择", "\u{e774}")];
                for nic in &self.app.network.get_lock().nics {
                    v.push(item(&nic.id, &nic.name, &nic.ip.to_string(), "\u{e839}"))
                }
                for t in &mut v {
                    t.selected = t.key.as_str() == self.app.cfg.get_lock().adapter
                }
                w.set_options(rows(v))
            }
            "option" => match self.action.as_str() {
                "adapter" => {
                    self.app.cfg.get_lock().adapter = k.into();
                    self.app.save(false)?;
                    self.app.refresh.store(true, Relaxed);
                    w.set_modal("".into())
                }
                "batch" => {
                    self.app.control(&self.batch, true, k);
                    w.set_modal("".into())
                }
                "incoming" => {
                    let i = *self.file_index.get(k).context("请求已过期")?;
                    let m = &self.incoming_files[i];
                    let selected = if self.chosen.remove(k) {
                        self.selected_size -= m.size;
                        false
                    } else {
                        self.chosen.insert(k.to_owned());
                        self.selected_size += m.size;
                        true
                    };
                    w.get_options().set_row_data(i, file_row(m, selected, true));
                    self.selection(w)
                }
                _ => {}
            },
            "dismiss" => {
                if self.action == "incoming" {
                    self.answer(w, false)?
                }
                if let Some(s) = self.shot.take() {
                    let _ = fs::remove_file(s.path);
                    w.set_preview(Image::default())
                }
                self.action.clear();
                w.set_modal("".into());
            }
            "about" => {
                self.action.clear();
                open_dialog(
                    w,
                    "about",
                    "关于极速互传",
                    concat!("Windows x64  ·  v", env!("CARGO_PKG_VERSION")),
                    "",
                )
            }
            "licenses" => desktop::open(&std::env::current_exe()?.with_file_name("LICENSES.txt"))?,
            "exit" => self.exit(w),
            _ => {}
        }
        Ok(())
    }
}
pub fn run() -> Result<()> {
    #[cfg(feature = "ui-qa")]
    if std::env::args().any(|a| a == "--layout-test") {
        return layout_test();
    }
    let root = std::env::current_exe()?.parent().unwrap().to_owned();
    let data = root.join("data");
    fs::create_dir_all(&data).context("请解压到可写的目录")?;
    let title = sha(root.to_string_lossy().as_bytes());
    let lock = File::options()
        .create(true)
        .truncate(false)
        .read(true)
        .write(true)
        .open(data.join("running.lock"))?;
    if lock.try_lock().is_err() {
        ensure!(desktop::Tray::wake(&title), "该目录已有实例正在运行");
        return Ok(());
    }
    let app = App::load(root)?;
    let mut tray = desktop::Tray::new(&title).ok();
    let has_tray = tray.is_some();
    let window = MainWindow::new()?;
    let w = &window;
    apply_contrast(w);
    w.set_version(env!("CARGO_PKG_VERSION").into());
    w.set_mark(rgba(&art::logo(128), 128, 128));
    w.set_pin(display_code(&app.identity.pin).into());
    w.set_startup(desktop::startup());
    let mut view = View::new(app.clone());
    view.sync(w);
    view.update_queue(w);
    view.status("局域网直传   ·   双向加密连接");
    let v = Rc::new(RefCell::new(view));
    let handle = w.as_weak();
    let state = v.clone();
    w.on_act(move |action: SharedString, key: SharedString, n| {
        if let (Some(w), Ok(mut v)) = (handle.upgrade(), state.try_borrow_mut())
            && let Err(e) = v.act(&w, &action, &key, n)
        {
            v.status(format!("{e:#}"));
            if !w.get_modal().is_empty() {
                desktop::alert(&format!("{e:#}"))
            }
        }
    });
    let handle = w.as_weak();
    let state = v.clone();
    w.on_ok(move || {
        if let (Some(w), Ok(mut v)) = (handle.upgrade(), state.try_borrow_mut())
            && let Err(e) = v.ok(&w)
        {
            desktop::alert(&format!("{e:#}"))
        }
    });
    let state = v.clone();
    let handle = w.as_weak();
    w.window().on_close_requested(move || {
        if let (Some(w), Ok(mut v)) = (handle.upgrade(), state.try_borrow_mut()) {
            if has_tray && v.app.cfg.get_lock().tray {
                let _ = w.hide();
            } else {
                v.exit(&w)
            }
        }
        slint::CloseRequestResponse::KeepWindowShown
    });
    let state = v.clone();
    let handle = w.as_weak();
    let mut ctrl = false;
    let dropped = Rc::new(RefCell::new(Vec::new()));
    let paths = dropped.clone();
    w.window().on_winit_window_event(move |_, ev| {
        let Some(w) = handle.upgrade() else {
            return EventResult::Propagate;
        };
        match ev {
            WindowEvent::ModifiersChanged(m) => ctrl = m.state().control_key(),
            WindowEvent::ThemeChanged(_) | WindowEvent::Focused(true) => apply_contrast(&w),
            WindowEvent::Focused(false) => ctrl = false,
            WindowEvent::HoveredFile(_) => w.set_dragging(true),
            WindowEvent::HoveredFileCancelled => w.set_dragging(false),
            WindowEvent::DroppedFile(p) => {
                w.set_dragging(false);
                if w.get_modal().is_empty() {
                    paths.borrow_mut().push(p.clone())
                }
            }
            WindowEvent::KeyboardInput { event: e, .. } if e.state.is_pressed() && !e.repeat => {
                if w.get_modal().is_empty()
                    && ctrl
                    && matches!(&e.logical_key,Key::Character(c)if c.eq_ignore_ascii_case("v"))
                {
                    if let Ok(mut v) = state.try_borrow_mut()
                        && let Err(e) = v.paste(&w)
                    {
                        v.status(e)
                    }
                    return EventResult::PreventDefault;
                }
                if e.logical_key == Key::Named(NamedKey::Escape) && !w.get_modal().is_empty() {
                    w.invoke_act("dismiss".into(), "".into(), 0);
                    return EventResult::PreventDefault;
                }
            }
            _ => {}
        }
        EventResult::Propagate
    });
    let timer = Timer::default();
    let handle = w.as_weak();
    let state = v.clone();
    timer.start(TimerMode::Repeated, Duration::from_millis(260), move || {
        if let (Some(w), Ok(mut v)) = (handle.upgrade(), state.try_borrow_mut()) {
            let paths = std::mem::take(&mut *dropped.borrow_mut());
            if !paths.is_empty() {
                v.scan(paths)
            }
            v.tick(&w, &mut tray);
        }
    });
    let background = has_tray && std::env::args().any(|s| s == "--tray");
    let engine = app.clone();
    let worker = thread::spawn(move || lan::run(engine));
    if !background {
        w.show()?
    }
    let r = slint::run_event_loop_until_quit();
    timer.stop();
    app.quit.store(true, Relaxed);
    for job in &*app.jobs.get_lock() {
        job.stop(true)
    }
    let _ = worker.join();
    if app.dirty.load(Relaxed) {
        app.save(true)?
    }
    v.borrow_mut().clear(w);
    if let Some(s) = v.borrow_mut().shot.take() {
        let _ = fs::remove_file(s.path);
    }
    for job in &*app.jobs.get_lock() {
        job.cleanup()
    }
    desktop::awake(false);
    r?;
    Ok(())
}
#[cfg(test)]
mod ui_tests {
    use super::*;
    #[test]
    fn speed_disappears_after_two_idle_samples_and_recovers() {
        let t = Instant::now();
        let mut meter = Meter::default();
        let sample = |n| t + Duration::from_secs(n);
        meter.sample(t, 0, 1000);
        assert!(meter.sample(sample(1), 100, 1000).contains("9 秒"));
        assert!(meter.sample(sample(2), 100, 1000).contains("9 秒"));
        assert!(meter.sample(sample(3), 100, 1000).contains("等待数据"));
        assert!(meter.sample(sample(4), 400, 1000).contains("2 秒"));
    }
    #[test]
    fn space_preview_tracks_selection_and_resume() {
        let mut space = engine::SpacePreview {
            reserved: 16 << 20,
            free: (16 << 20) + 100,
            offsets: Arc::new(HashMap::from([("first".into(), BLOCK)])),
            error: None,
        };
        let one = HashSet::from(["first".to_string()]);
        let both = HashSet::from(["first".to_string(), "second".to_string()]);
        assert!(!space_message(None, &one, BLOCK + 100).1);
        assert!(space_message(Some(&space), &one, BLOCK + 100).1);
        let (text, ok) = space_message(Some(&space), &both, BLOCK + 101);
        assert!(!ok && text.contains("空间不足"));
        assert!(!space_message(Some(&space), &HashSet::from(["second".into()]), 101).1);
        space.error = Some("只读".into());
        assert!(!space_message(Some(&space), &one, BLOCK + 10).1);
    }
    #[test]
    fn names_codes_and_actions() {
        assert_eq!(display_code(&"0".repeat(64)), "000 000");
        assert_ne!(
            middle("办公室的台式电脑同一前缀01", 10),
            middle("办公室的台式电脑同一前缀02", 10)
        );
        let m = Meta {
            name: "非常长的文件名".repeat(5) + ".jpeg",
            folder: "相片".into(),
            ..Default::default()
        };
        let i = file_row(&m, true, true);
        assert!(i.selected && i.c.is_empty() && i.title.ends_with(".jpeg"));
        assert_eq!(i.full, m.path());
        assert_eq!(file_row(&m, false, false).c, "移除");
    }
}
#[cfg(feature = "ui-qa")]
fn layout_test() -> Result<()> {
    let w = MainWindow::new()?;
    w.set_version(env!("CARGO_PKG_VERSION").into());
    w.set_mark(rgba(&art::logo(128), 128, 128));
    let dark = std::env::args().any(|s| s == "--dark");
    Theme::get(&w).invoke_preview_scheme(dark);
    w.set_name("工作电脑".into());
    w.set_address("192.168.1.66:53317".into());
    w.set_pin("081 592".into());
    w.set_search_state("正在查找附近设备".into());
    w.set_online(true);
    w.set_summary("待发送".into());
    w.set_status("局域网直传   ·   双向加密连接".into());
    w.set_directory(r"D:\收到的文件".into());
    w.set_adapter("自动 · 以太网".into());
    w.set_tray(true);
    w.set_qr(qr(&"01aabbcc".repeat(29))?);
    let win = w.as_weak();
    w.show()?;
    if std::env::args().any(|s| s == "--small") {
        w.window().set_size(slint::LogicalSize::new(910., 590.));
    }
    let mut n = 0;
    let t = Timer::default();
    let approved = Rc::new(std::cell::Cell::new(false));
    let answer = approved.clone();
    w.on_ok(move || answer.set(true));
    t.start(TimerMode::Repeated, Duration::from_millis(550), move || {
        let w = win.unwrap();
        let b = w.window().take_snapshot().unwrap();
        image::save_buffer(
            format!("target/view{n}.png"),
            b.as_bytes(),
            b.width(),
            b.height(),
            image::ColorType::Rgba8,
        )
        .unwrap();
        n += 1;
        match n {
            1..=3 => w.set_page(n),
            4 => {
                w.set_page(0);
                let mut p = item(
                    "pin",
                    "小米 14 Pro",
                    "192.168.1.100 · 已信任",
                    icon("Android"),
                );
                p.selected = true;
                w.set_devices(rows(vec![
                    p,
                    item("a", "办公室电脑", "192.168.1.18 · 待核对", icon("PC")),
                ]));
                w.set_target("小米 14 Pro".into());
                w.set_target_info("192.168.1.100:53317   ·   已信任设备".into());
                w.set_summary("待发送 500 项 · 4.20 GB".into());
                w.set_queue(rows(
                    (1..=500)
                        .map(|i| {
                            file_row(
                                &Meta {
                                    id: i.to_string(),
                                    name: format!("旅行记录_{i:04}.jpg"),
                                    folder: "照片 / 霞浦".into(),
                                    mime_type: "image/jpeg".into(),
                                    size: 8912896,
                                    ..Default::default()
                                },
                                false,
                                false,
                            )
                        })
                        .collect(),
                ));
            }
            5 => {
                open_dialog(
                    &w,
                    "incoming",
                    "收到传输请求",
                    "手机  ·  192.168.1.100    请核对设备码 251 642",
                    "接收",
                );
                w.set_receiving(true);
                w.set_selected_count(500);
                w.set_space_ready(true);
                w.set_space_status("可用 38.21 GB · 本批需写入 4.20 GB · 已预留 16 MB".into());
                w.set_selection("已选 500 / 500 项 · 4.20 GB".into());
                w.set_confirm("接收 500 项".into());
                w.set_options(rows(
                    (0..500)
                        .map(|i| {
                            file_row(
                                &Meta {
                                    id: i.to_string(),
                                    name: format!("旅行记录_{i:04}.jpg"),
                                    folder: "照片 / 霞浦".into(),
                                    size: 8912896,
                                    ..Default::default()
                                },
                                true,
                                true,
                            )
                        })
                        .collect(),
                ));
                w.set_path_label(w.get_directory())
            }
            6 => open_dialog(
                &w,
                "about",
                "关于极速互传",
                concat!("Windows x64 · v", env!("CARGO_PKG_VERSION")),
                "",
            ),
            7 => {
                w.set_modal("".into());
                w.set_page(2);
                let mut record = item("1", "沿海公路.mp4", "发往 小米 14 Pro · 811 MB", "\u{e898}");
                record.info = "62%   ·   56 MB / 秒   ·   约 6 秒".into();
                record.active = true;
                record.progress = 0.62;
                record.a = "暂停".into();
                record.b = "整批".into();
                record.c = "取消".into();
                let mut done = item(
                    "2",
                    "海岛旅行手册.pdf",
                    "来自 书房电脑 · 2.4 MB · 已完成",
                    "\u{e896}",
                );
                done.a = "打开".into();
                done.b = "目录".into();
                w.set_records(rows(vec![record, done]));
            }
            8 => open_dialog(
                &w,
                "message",
                "任务详情",
                "网络中断，请检查连接后重试。",
                "",
            ),
            9 => {
                w.set_modal("".into());
                w.set_preview(rgba(&art::logo(128), 128, 128));
                open_dialog(
                    &w,
                    "preview",
                    "截图预览",
                    "PNG 图片 · 按 Enter 确认",
                    "加入待发",
                );
            }
            10 => {
                use slint::platform::{Key, WindowEvent};
                w.window().dispatch_event(WindowEvent::KeyPressed {
                    text: Key::Return.into(),
                });
                w.window().dispatch_event(WindowEvent::KeyReleased {
                    text: Key::Return.into(),
                });
                assert!(approved.get(), "preview Enter shortcut");
                w.set_modal("".into());
                verify_models(&w).unwrap();
            }
            _ => {
                let _ = slint::quit_event_loop();
            }
        }
    });
    slint::run_event_loop_until_quit()?;
    Ok(())
}
#[cfg(feature = "ui-qa")]
fn verify_models(w: &MainWindow) -> Result<()> {
    let app = App::load(std::env::current_dir()?.join("target/qa-profile"))?;
    let mut view = View::new(app.clone());
    let files = (0..2000)
        .map(|i| Meta {
            id: i.to_string(),
            name: format!("照片_{i}.jpg"),
            folder: "旅行".into(),
            size: 5000,
            ..Default::default()
        })
        .collect::<Vec<_>>();
    view.incoming_files = files.clone();
    view.file_index = files
        .iter()
        .enumerate()
        .map(|(i, m)| (m.id.clone(), i))
        .collect();
    view.action = "incoming".into();
    view.select_all(w, true);
    let options = w.get_options();
    let mut times = vec![];
    for i in 0..200 {
        let begin = Instant::now();
        view.act(w, "option", &i.to_string(), 0)?;
        times.push(begin.elapsed().as_micros());
    }
    times.sort();
    ensure!(view.chosen.len() == 1800 && view.selected_size == 9_000_000);
    ensure!(!options.row_data(199).unwrap().selected && options.row_data(200).unwrap().selected);
    view.act(w, "all", "", 0)?;
    ensure!(w.get_selected_count() == 2000);
    view.act(w, "all", "", 0)?;
    ensure!(w.get_selected_count() == 0);
    let jobs = files
        .iter()
        .map(|f| {
            Job::new(
                "qa",
                engine::Record {
                    name: f.name.clone(),
                    peer: "旅行电脑".into(),
                    time: 0,
                    size: f.size,
                    path: PathBuf::new(),
                    text: None,
                    send: true,
                },
                None,
                None,
            )
        })
        .collect::<Vec<_>>();
    view.render_jobs(w, &jobs);
    let records = w.get_records();
    let j = jobs.last().unwrap();
    *j.state.get_lock() = State::Active;
    j.bytes.store(2500, Relaxed);
    let start = Instant::now();
    for _ in 0..50 {
        view.render_jobs(w, &jobs);
    }
    let elapsed = start.elapsed().as_micros() / 50;
    ensure!(records.row_data(0).unwrap().progress == 0.5 && !records.row_data(1).unwrap().active);
    *j.state.get_lock() = State::Paused;
    j.ended.store(true, Relaxed);
    view.render_jobs(w, &jobs);
    ensure!(records.row_data(0).unwrap().a == "继续");
    let png = app.root.join("示例.png");
    image::save_buffer(&png, &art::logo(128), 128, 128, image::ColorType::Rgba8)?;
    w.set_queue(rows(vec![]));
    view.add(w, storage::scan(vec![png.clone()], false)?)?;
    let sources = files
        .into_iter()
        .take(1999)
        .map(|meta| Source {
            path: PathBuf::from(&meta.name),
            meta,
            cached: false,
        })
        .collect();
    view.add(w, sources)?;
    ensure!(w.get_queue().row_count() == 2000);
    view.thumbnails.tick(w, &view.queue, true);
    ensure!(w.get_queue().row_data(0).unwrap().picture.size().width == 0);
    for _ in 0..50 {
        view.thumbnails.tick(w, &view.queue, false);
        if w.get_queue().row_data(0).unwrap().picture.size().width > 0 {
            break;
        }
        thread::sleep(Duration::from_millis(10));
    }
    ensure!(w.get_queue().row_data(0).unwrap().picture.size().width > 0);
    view.act(w, "queue", "109", 3)?;
    ensure!(w.get_queue().row_count() == 1999 && view.queue.len() == 1999);
    fs::remove_file(png)?;
    fs::write(
        "target/qa-model.log",
        format!(
            "PASS: 2000 rows, selection model P95 {} us, active updates mean {elapsed} us; in-place changes, pause, thumbnail gate, delete, keyboard OK",
            times[189]
        ),
    )?;
    Ok(())
}
