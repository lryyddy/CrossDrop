use super::*;
#[cfg(test)]
mod tests;

const RESERVE: u64 = 16 << 20;

// Keep the user's 115 seconds separate from checkpoint I/O. Leave time to
// return the grant within the sender's 180 s / 900 s offer read timeout.
fn confirmation_budget(bytes: u64, checking: Duration) -> Duration {
    let limit = if bytes >= 256 << 20 { 885 } else { 165 };
    (Duration::from_secs(115) + checking).min(Duration::from_secs(limit))
}

// Only immutable space information crosses to the UI. Verified resume handles
// stay on this offer's socket worker until registration, rejection or relocation.
#[derive(Default)]
pub struct SpacePreview {
    pub free: u64,
    pub reserved: u64,
    pub offsets: Arc<HashMap<String, u64>>,
    pub error: Option<String>,
}
impl SpacePreview {
    pub fn shortage(&self, needed: u64) -> u64 {
        self.reserved
            .saturating_add(needed)
            .saturating_sub(self.free)
    }
}
struct Plan {
    dir: PathBuf,
    base: PathBuf,
    volume: Option<u32>,
    entries: HashMap<String, Incoming>,
    offsets: Arc<HashMap<String, u64>>,
}

fn reserved(sessions: &HashMap<String, Session>, volume: u32) -> u64 {
    sessions
        .values()
        .filter(|s| s.volume == Some(volume))
        .flat_map(|s| s.files.values())
        .fold(RESERVE, |sum, e| {
            let written = e
                .target
                .as_ref()
                .map_or_else(|| e.job.bytes.load(Relaxed), |t| t.offset);
            sum.saturating_add(e.size.saturating_sub(written))
        })
}

impl App {
    // A fresh portable installation may not have an inbox yet. Check its
    // parent without creating any files or directories on an unsolicited offer.
    fn destination(&self, dir: &Path) -> Result<(PathBuf, u32, u64)> {
        ensure!(dir.is_absolute(), "接收目录不可用，请重新选择");
        let default_inbox = self.cfg.get_lock().dir.as_os_str().is_empty();
        let new_inbox = default_inbox
            && dir
                == self
                    .root
                    .parent()
                    .unwrap()
                    .parent()
                    .unwrap()
                    .join("收到的文件")
            && !dir.try_exists().context("无法访问收件目录")?;
        let existing = if new_inbox {
            dir.parent().unwrap()
        } else {
            dir
        };
        let actual = existing
            .canonicalize()
            .context("接收目录不可用，请重新选择")?;
        let base = if new_inbox {
            actual.join("收到的文件")
        } else {
            actual.clone()
        };
        let data = self
            .root
            .parent()
            .unwrap()
            .canonicalize()
            .context("程序数据目录不可用")?;
        ensure!(
            !base.starts_with(&data) && !data.starts_with(&base),
            "请将收件目录与程序数据分开"
        );
        let volume = storage::destination_volume(&actual, new_inbox)?;
        Ok((base, volume, storage::available(&actual)?))
    }

    fn plan(&self, offer: &Offer, dir: &Path) -> Result<Plan> {
        let (base, volume) = if offer.files.is_empty() {
            (PathBuf::new(), None)
        } else {
            let (base, v, _) = self.destination(dir)?;
            (base, Some(v))
        };
        let batch = id();
        let job = |name, size| {
            Job::new(
                &batch,
                Record {
                    send: false,
                    name,
                    size,
                    peer: offer.sender_name.clone(),
                    path: PathBuf::new(),
                    text: None,
                    time: now(),
                },
                None,
                None,
            )
        };
        let mut entries = HashMap::new();
        let mut offsets = HashMap::new();
        if offer.files.is_empty() {
            entries.insert(
                String::new(),
                Incoming {
                    job: job("文本消息".into(), offer.text_bytes as u64),
                    key: None,
                    size: 0,
                    target: None,
                },
            );
        }
        let cache = self.root.join("resume");
        for m in &offer.files {
            let j = job(m.path(), m.size);
            let t = Target::prepare(&base, &cache, &offer.sender_id, m.clone(), &j)?;
            if t.offset > 0 {
                offsets.insert(m.id.clone(), t.offset);
            }
            entries.insert(
                m.id.clone(),
                Incoming {
                    job: j,
                    size: m.size,
                    key: Some(t.key.clone()),
                    target: Some(t),
                },
            );
        }
        Ok(Plan {
            dir: dir.to_owned(),
            base,
            volume,
            entries,
            offsets: Arc::new(offsets),
        })
    }

    fn capacity(&self, plan: &Plan) -> Result<SpacePreview> {
        let (base, vol, free) = self.destination(&plan.dir)?;
        ensure!(
            base == plan.base && Some(vol) == plan.volume,
            "目录已发生变化，请重新选择"
        );
        Ok(SpacePreview {
            free,
            reserved: reserved(&self.sessions.get_lock(), vol),
            offsets: plan.offsets.clone(),
            error: None,
        })
    }

    // A path change invalidates all open handles. A change to selection or free
    // space only changes the arithmetic, never the verified checkpoint.
    fn preview(&self, offer: &Offer, dir: &Path, plan: &mut Option<Plan>) -> Result<SpacePreview> {
        if plan.as_ref().is_none_or(|p| p.dir != dir) {
            plan.take();
            *plan = Some(self.plan(offer, dir)?);
        }
        let result = self.capacity(plan.as_ref().unwrap());
        if result.is_err() {
            plan.take();
        }
        result
    }

    fn confirm_offer(
        &self,
        offer: &Offer,
        addr: Ipv4Addr,
        sock: &TcpStream,
        plan: &mut Option<Plan>,
    ) -> Result<Decision> {
        let (tx, rx) = mpsc::sync_channel(1);
        let uid = id();
        let old = sock.read_timeout()?;
        let dir = plan
            .as_ref()
            .map_or_else(|| self.inbox(), |p| p.dir.clone());
        {
            let mut prompt = self.prompt.get_lock();
            ensure!(prompt.is_none(), "正在确认其他请求");
            sock.set_read_timeout(Some(Duration::from_millis(120)))?;
            *prompt = Some(Prompt {
                offer: offer.clone(),
                tx,
                uid: uid.clone(),
                addr,
                dir,
                space: None,
            });
        }
        *self.toast.get_lock() = format!("{} 请求发送，请打开窗口确认", offer.sender_name);
        let start = Instant::now();
        let bytes = offer.files.iter().map(|m| m.size).sum::<u64>();
        let mut checking = Duration::ZERO;
        let mut next = start;
        let answer = loop {
            if start.elapsed() >= confirmation_budget(bytes, checking) || self.quit.load(Relaxed) {
                break None;
            }
            if !offer.files.is_empty() {
                let dir = self
                    .prompt
                    .get_lock()
                    .as_ref()
                    .filter(|p| p.uid == uid && (p.space.is_none() || Instant::now() >= next))
                    .map(|p| p.dir.clone());
                if let Some(dir) = dir {
                    let began = Instant::now();
                    let space = self
                        .preview(offer, &dir, plan)
                        .unwrap_or_else(|e| SpacePreview {
                            error: Some(e.to_string()),
                            ..Default::default()
                        });
                    if let Some(p) = self
                        .prompt
                        .get_lock()
                        .as_mut()
                        .filter(|p| p.uid == uid && p.dir == dir)
                    {
                        p.space = Some(Arc::new(space));
                    }
                    checking += began.elapsed();
                    next = Instant::now() + Duration::from_secs(2);
                }
            }
            match rx.recv_timeout(Duration::from_millis(200)) {
                Ok(answer) => break answer,
                Err(mpsc::RecvTimeoutError::Disconnected) => break None,
                _ => {}
            }
            match sock.peek(&mut [0u8; 1]) {
                Ok(0) => break None,
                Err(e)
                    if !matches!(
                        e.kind(),
                        std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                    ) =>
                {
                    break None;
                }
                _ => {}
            }
        };
        let _ = sock.set_read_timeout(old);
        let mut p = self.prompt.get_lock();
        if p.as_ref().is_some_and(|p| p.uid == uid) {
            p.take();
        }
        answer.context("对方拒绝或确认超时")
    }

    fn register(
        &self,
        offer: &Offer,
        decision: &Decision,
        plan: &mut Plan,
    ) -> Result<Option<Value>> {
        let mut keys = HashSet::new();
        let mut offsets = HashMap::new();
        let mut needed = 0u64;
        for (id, e) in &plan.entries {
            if let Some(t) = &e.target
                && decision.chosen.contains(id)
            {
                ensure!(keys.insert(t.key.clone()), "请移除重复文件");
                needed += t.meta.size - t.offset;
                offsets.insert(id.clone(), t.offset);
            }
        }
        ensure!(
            offer.files.is_empty() || !offsets.is_empty(),
            "没有选择文件"
        );
        // No filesystem calls under the session lock. Recheck pending and
        // active reservations atomically with adding this batch.
        let free = if plan.volume.is_some() {
            let Ok((base, vol, free)) = self.destination(&plan.dir) else {
                return Ok(None);
            };
            if base != plan.base || Some(vol) != plan.volume || free < RESERVE + needed {
                return Ok(None);
            }
            if !base.try_exists()? {
                if let Err(e) = fs::create_dir(&base)
                    && e.kind() != std::io::ErrorKind::AlreadyExists
                {
                    return Ok(None);
                }
                let (actual, v, _) = self.destination(&plan.dir)?;
                if actual != base || v != vol {
                    return Ok(None);
                }
            }
            free
        } else {
            0
        };
        let mut all = self.sessions.get_lock();
        ensure!(all.len() < 32, "正在处理其他接收");
        if let Some(vol) = plan.volume {
            for entry in all.values().flat_map(|s| s.files.values()) {
                ensure!(
                    !entry.key.as_ref().is_some_and(|k| keys.contains(k)),
                    "该文件正在接收"
                );
            }
            if free < reserved(&all, vol).saturating_add(needed) {
                return Ok(None);
            }
        }
        let mut files = std::mem::take(&mut plan.entries);
        files.retain(|k, _| k.is_empty() || decision.chosen.contains(k));
        self.jobs
            .get_lock()
            .extend(files.values().map(|e| e.job.clone()));
        let sid = id();
        all.insert(
            sid.clone(),
            Session {
                pin: offer.sender_id.clone(),
                files,
                updated: Instant::now(),
                volume: plan.volume,
            },
        );
        Ok(Some(
            json!({"accepted":true,"sessionId":sid,"offsets":offsets,"completed":[],"parallel":true}),
        ))
    }

    pub(super) fn accept_offer(
        &self,
        offer: Offer,
        addr: Ipv4Addr,
        sock: &TcpStream,
    ) -> Result<Value> {
        let automatic = {
            let cfg = self.cfg.get_lock();
            cfg.trusted.get(&offer.sender_id).is_some_and(|t| t.1)
                && (!cfg.ask_dir || offer.files.is_empty())
        };
        let mut plan = None;
        if automatic {
            let dir = self.inbox();
            if let Ok(mut inspected) = self.plan(&offer, &dir) {
                let all = Decision {
                    chosen: offer.files.iter().map(|m| m.id.clone()).collect(),
                    dir,
                    trust: false,
                    auto_receive: false,
                };
                if let Some(answer) = self.register(&offer, &all, &mut inspected)? {
                    return Ok(answer);
                }
                plan = Some(inspected);
            }
        }
        let d = self.confirm_offer(&offer, addr, sock, &mut plan)?;
        if plan.as_ref().is_none_or(|p| p.dir != d.dir) {
            plan.take();
            plan = Some(self.plan(&offer, &d.dir)?);
        }
        let result = self
            .register(&offer, &d, plan.as_mut().unwrap())?
            .context("接收目录或可用空间已变化，请重新发送")?;
        if d.trust
            && self
                .remember_device(&offer.sender_id, &offer.sender_name, d.auto_receive)
                .is_err()
        {
            self.notify("已接收本次请求，但未能保存信任设置");
        }
        Ok(result)
    }
}
