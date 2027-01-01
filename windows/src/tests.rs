use super::*;
use engine::Decision;
use storage::{Target, scan, send};

// Identical local TLS workload for before/after release comparisons.
#[test]
#[ignore]
fn throughput() -> Result<()> {
    let (rx, addr) = local()?;
    let tx = App::load(folder())?;
    let peer = wire::probe(&tx, addr)?;
    let dir = folder();
    rx.cfg.get_lock().dir = dir.clone();
    rx.cfg
        .get_lock()
        .trusted
        .insert(tx.identity.pin.clone(), ("sender".into(), true));
    let path = folder().join("speed.bin");
    let len = 512u64 << 20;
    File::create_new(&path)?.set_len(len)?;
    let mut rates = vec![];
    for i in 0..6 {
        let files = scan(vec![path.clone()], false)?;
        let start = Instant::now();
        done(&tx.send(peer.clone(), files, None)?);
        let rate = 512.0 / start.elapsed().as_secs_f64();
        let out = dir.join("speed.bin");
        ensure!(fs::metadata(&out)?.len() == len);
        fs::remove_file(out)?;
        if i > 0 {
            rates.push(rate);
        }
        println!("round {i}: {rate:.2} MiB/s");
    }
    fs::remove_file(path)?;
    rx.quit.store(true, Relaxed);
    rates.sort_by(f64::total_cmp);
    println!("median {:.2} MiB/s", rates[2]);
    Ok(())
}
pub(crate) fn folder() -> PathBuf {
    let p = std::env::current_dir()
        .unwrap()
        .join("target/testdata")
        .join(id());
    fs::create_dir_all(&p).unwrap();
    p
}
pub(crate) fn wait(test: impl Fn() -> bool) {
    let start = Instant::now();
    while !test() {
        assert!(start.elapsed().as_secs() < 100, "等待超时");
        thread::sleep(Duration::from_millis(15));
    }
}
fn local() -> Result<(Arc<App>, SocketAddrV4)> {
    local_in(folder())
}
fn local_in(root: PathBuf) -> Result<(Arc<App>, SocketAddrV4)> {
    let a = App::load(root)?;
    let l = lan::listen(a.clone(), Ipv4Addr::LOCALHOST, 0)?;
    let addr = SocketAddrV4::new(Ipv4Addr::LOCALHOST, l.local_addr()?.port());
    let server = a.clone();
    thread::spawn(move || {
        while !server.quit.load(Relaxed) {
            if let Ok((socket, std::net::SocketAddr::V4(addr))) = l.accept() {
                let s = server.clone();
                thread::spawn(move || {
                    let _ = s.serve(socket, addr);
                });
            } else {
                thread::sleep(Duration::from_millis(10))
            }
        }
    });
    Ok((a, addr))
}
fn confirm(a: &App, dir: PathBuf, skip: &str) {
    wait(|| a.prompt.get_lock().is_some());
    let p = a.prompt.get_lock().take().unwrap();
    p.tx.send(Some(Decision {
        chosen: p
            .offer
            .files
            .iter()
            .filter(|m| m.name != skip)
            .map(|m| m.id.clone())
            .collect(),
        dir,
        trust: true,
        auto_receive: false,
    }))
    .unwrap()
}
fn done(jobs: &[Arc<Job>]) {
    wait(|| jobs.iter().all(|j| j.ended.load(Relaxed)));
    for j in jobs {
        assert_eq!(*j.state.get_lock(), State::Done);
    }
}
fn data() -> Vec<u8> {
    (0..5 * 1024 * 1024 + 777)
        .map(|n| (n % 251) as u8)
        .collect()
}
#[test]
fn identities() -> Result<()> {
    let p = folder();
    let a = App::load(p.clone())?;
    let b = App::load(p.clone())?;
    assert_eq!(a.identity.pin, b.identity.pin);
    assert_ne!(App::load(folder())?.identity.pin, b.identity.pin);
    let ciphertext = identity::protect(b"secret", "A", true)?;
    assert!(identity::protect(&ciphertext, "B", false).is_err());
    assert_eq!(identity::protect(&ciphertext, "A", false)?, b"secret");
    assert_eq!(code(&"f".repeat(64)), "639935");
    Ok(())
}
#[test]
fn two_pcs() -> Result<()> {
    let (rx, addr) = local()?;
    let tx = App::load(folder())?;
    assert!(wire::connect(&tx, addr, Some(&sha("wrong"))).is_err());
    let peer = wire::probe(&tx, addr)?;
    let src = folder().join("中文");
    fs::create_dir(&src)?;
    for i in 0..12 {
        fs::write(
            src.join(format!("{i}.jpg")),
            if i == 0 { data() } else { vec![5; i] },
        )?
    }
    let dir = folder();
    fs::create_dir(dir.join("中文"))?;
    fs::write(dir.join("中文/0.jpg"), "OLD")?;
    let mut jobs = tx.send(peer.clone(), scan(vec![src], false)?, None)?;
    confirm(&rx, dir.clone(), "11.jpg");
    wait(|| jobs.iter().all(|j| j.ended.load(Relaxed)));
    assert_eq!(
        jobs.iter()
            .filter(|j| *j.state.get_lock() == State::Skipped)
            .count(),
        1
    );
    jobs.retain(|j| *j.state.get_lock() != State::Skipped);
    done(&jobs);
    assert_eq!(fs::read(dir.join("中文/0 (1).jpg"))?, data());
    assert_eq!(fs::read(dir.join("中文/0.jpg"))?, b"OLD");
    assert!(!dir.join("中文/11.jpg").exists());
    rx.cfg
        .get_lock()
        .trusted
        .get_mut(&tx.identity.pin)
        .unwrap()
        .1 = true;
    let jobs = tx.send(peer, vec![], Some("窗口文本 🖥".into()))?;
    done(&jobs);
    assert_eq!(rx.history.get_lock()[0].text.as_deref(), Some("窗口文本 🖥"));
    rx.quit.store(true, Relaxed);
    Ok(())
}
#[test]
fn multi_send_shares_cache_and_keeps_destinations_independent() -> Result<()> {
    let (a, addr_a) = local()?;
    let (b, addr_b) = local()?;
    let tx = App::load(folder())?;
    let left = wire::probe(&tx, addr_a)?;
    let right = wire::probe(&tx, addr_b)?;
    let file = folder().join("临时截图.png");
    fs::write(&file, data())?;
    let sources = scan(vec![file.clone()], true)?;
    assert!(
        tx.send_many(vec![left.clone(), left.clone()], sources.clone(), None)
            .is_err()
    );
    assert!(tx.jobs.get_lock().is_empty() && file.exists());
    let jobs = tx.send_many(vec![left.clone(), right.clone()], sources, None)?;
    assert_ne!(jobs[0].batch, jobs[1].batch);
    let dest_a = folder();
    let dest_b = folder();
    wait(|| a.prompt.get_lock().is_some() && b.prompt.get_lock().is_some());
    confirm(&a, dest_a.clone(), "");
    done(&jobs[..1]);
    assert!(file.is_file());
    assert!(!a.cfg.get_lock().trusted[&tx.identity.pin].1);
    let p = b.prompt.get_lock().take().unwrap();
    p.tx.send(None).unwrap();
    wait(|| jobs[1].ended.load(Relaxed));
    assert!(matches!(*jobs[1].state.get_lock(), State::Failed(_)));
    assert!(file.is_file());
    tx.control(&jobs[1].uid, true, "retry");
    confirm(&b, dest_b.clone(), "");
    done(&jobs);
    assert!(!file.exists());
    assert_eq!(fs::read(dest_a.join("临时截图.png"))?, data());
    assert_eq!(fs::read(dest_b.join("临时截图.png"))?, data());
    assert_eq!(a.history.get_lock().len(), 1);
    a.remember_device(&tx.identity.pin, "my phone", true)?;
    b.remember_device(&tx.identity.pin, "my phone", true)?;
    let text = tx.send_many(vec![left, right], vec![], Some("两台设备".into()))?;
    done(&text);
    for rx in [a, b] {
        assert_eq!(rx.history.get_lock()[0].text.as_deref(), Some("两台设备"));
        rx.quit.store(true, Relaxed);
    }
    Ok(())
}

#[test]
fn history_requeue_checks_current_file() -> Result<()> {
    let path = folder().join("测试.png");
    fs::write(&path, b"data")?;
    let record = engine::Record {
        path: path.clone(),
        name: "测试.png".into(),
        time: now(),
        size: 4,
        peer: "PC".into(),
        text: None,
        send: false,
    };
    let source = storage::from_record(&record)?;
    assert_eq!(source[0].path, path);
    assert!(!source[0].cached);
    fs::write(&path, b"changed")?;
    assert!(storage::from_record(&record).is_err());
    fs::remove_file(&path)?;
    assert!(storage::from_record(&record).is_err());
    fs::create_dir(&path)?;
    fs::write(path.join("private.txt"), b"data")?;
    assert!(storage::from_record(&record).is_err());
    Ok(())
}
pub(crate) fn dummy() -> Arc<Job> {
    Job::new(
        "batch",
        engine::Record {
            send: false,
            name: "test".into(),
            size: 0,
            text: None,
            peer: "p".into(),
            path: PathBuf::new(),
            time: 0,
        },
        None,
        None,
    )
}
#[test]
fn resume_integrity() -> Result<()> {
    let base = folder();
    let src = folder().join("测试.dat");
    let cache = folder();
    let bytes = data();
    fs::write(&src, &bytes)?;
    let src = scan(vec![src], false)?.remove(0);
    let j = dummy();
    let prepare = || Target::prepare(&base, &cache, "p", src.meta.clone(), &j);
    let mut stream = vec![];
    send(&src, &j, 0, &mut stream)?;
    let mut t = prepare()?;
    assert!(t.receive(&mut &stream[..BLOCK as usize + 55], &j).is_err());
    drop(t);
    let mut t = prepare()?;
    assert_eq!(t.offset, BLOCK);
    let mut tail = vec![];
    let dig = send(&src, &j, t.offset, &mut tail)?;
    assert_eq!(
        tail.len() as u64,
        storage::part_len(src.meta.size, t.offset)?
    );
    let (r, p) = t.receive(&mut tail.as_slice(), &j)?;
    assert_eq!(r, dig);
    assert_eq!(fs::read(p)?, bytes);
    stream[1] ^= 1;
    let mut t = prepare()?;
    assert!(t.receive(&mut stream.as_slice(), &j).is_err());
    drop(t);
    stream[1] ^= 1;
    *stream.last_mut().unwrap() ^= 1;
    let mut t = prepare()?;
    assert_eq!(t.offset, 0);
    assert!(t.receive(&mut stream.as_slice(), &j).is_err());
    drop(t);
    for file in fs::read_dir(&base)? {
        let p = file?.path();
        if p.extension().unwrap() == "part" {
            fs::OpenOptions::new()
                .write(true)
                .open(p)?
                .write_all(b"corrupt")?;
        }
    }
    let mut t = prepare()?;
    assert_eq!(t.offset, 0);
    t.discard();
    Ok(())
}
#[test]
fn deep_portable_folder_replaces_resume_ledger() -> Result<()> {
    let dir = folder().join("sub".repeat(50)).join("resume");
    fs::create_dir_all(&dir)?;
    let path = dir.join(format!("{}.resume", sha("test ledger")));
    ensure!(path.as_os_str().len() > 260);
    storage::atomic(&path, b"original")?;
    storage::atomic(&path, b"replacement")?;
    assert_eq!(fs::read(&path)?, b"replacement");
    assert_eq!(fs::read_dir(&dir)?.count(), 1);
    Ok(())
}
#[test]
fn long_paths_and_protocol_limits() -> Result<()> {
    use std::os::windows::ffi::OsStrExt;
    let root = folder();
    let mut dir = root.clone();
    for i in 0..14 {
        dir.push(format!("{i:02}_{}", "abcdefghij".repeat(3)));
    }
    fs::create_dir_all(&dir)?;
    let p = dir.join("旅行照片.bin");
    ensure!(p.as_os_str().encode_wide().count() > 500);
    fs::write(&p, b"long path sample")?;
    let src = scan(vec![root.clone()], false)?.remove(0);
    let mut out = vec![];
    send(&src, &dummy(), 0, &mut out)?;
    let base = folder().canonicalize()?;
    let mut dest = Target::prepare(&base, &folder(), "p", src.meta.clone(), &dummy())?;
    let (_, received) = dest.receive(&mut out.as_slice(), &dummy())?;
    assert_eq!(fs::read(received)?, b"long path sample");
    let deep = folder();
    let mut nested = deep.clone();
    for _ in 0..12 {
        nested.push("相册".repeat(16));
    }
    fs::create_dir_all(&nested)?;
    let leaf = nested.join("image.jpg");
    fs::write(&leaf, b"x")?;
    assert!(
        scan(vec![deep], false)
            .unwrap_err()
            .to_string()
            .contains("1024")
    );
    assert!(scan(vec![leaf], false).is_ok());
    let name = folder().join("相".repeat(81));
    fs::write(&name, b"x")?;
    assert!(
        scan(vec![name], false)
            .unwrap_err()
            .to_string()
            .contains("240")
    );
    Ok(())
}
#[test]
fn unsafe_paths() {
    let mut m = Meta {
        id: id(),
        name: "a".into(),
        source: sha("src"),
        ..Default::default()
    };
    for bad in [
        "../a",
        "a\\b",
        "C:",
        "a/./b",
        "/root",
        "foo. ",
        "abc\u{202e}",
    ] {
        m.folder = bad.into();
        assert!(m.check().is_err())
    }
    assert!(storage::part_len(5 << 30, 1).is_err());
    assert_eq!(
        storage::part_len(5 << 30, 4 << 30).unwrap(),
        (1 << 30) + 32 * 258
    );
}
#[test]
fn stop_batch_before_accept() -> Result<()> {
    let (rx, addr) = local()?;
    let tx = App::load(folder())?;
    let peer = wire::probe(&tx, addr)?;
    let src = folder();
    for i in 0..200 {
        fs::write(src.join(format!("{i}")), b"a")?
    }
    let jobs = tx.send(peer, scan(vec![src], false)?, None)?;
    wait(|| rx.prompt.get_lock().is_some());
    tx.control(&jobs[1].uid, true, "cancel");
    assert!(jobs.iter().all(|j| *j.state.get_lock() == State::Cancelled));
    wait(|| rx.prompt.get_lock().is_none());
    wait(|| jobs.iter().all(|j| j.ended.load(Relaxed)));
    assert!(rx.history.get_lock().is_empty());
    rx.quit.store(true, Relaxed);
    Ok(())
}
#[test]
#[ignore = "requires compiled CrossDrop Android Kotlin classes"]
fn android() -> Result<()> {
    use std::process::{Command, Stdio};
    let (pc, addr) = local()?;
    let mut child = Command::new("pwsh")
        .current_dir("../android")
        .args([
            "-NoProfile",
            "-File",
            "../windows/tests/interop.ps1",
            &addr.port().to_string(),
            &pc.identity.pin,
        ])
        .stdout(Stdio::piped())
        .spawn()?;
    let dir = folder();
    confirm(&pc, dir.clone(), "");
    let mut lines = BufReader::new(child.stdout.take().unwrap()).lines();
    let port: u16 = lines
        .find_map(|line| {
            let s = line.ok()?;
            println!("{s}");
            s.split_once("PORT=")?.1.parse().ok()
        })
        .context("Kotlin server not started")?;
    assert_eq!(fs::read(dir.join("相册/data.bin"))?, data());
    assert_eq!(fs::metadata(dir.join("empty"))?.len(), 0);
    let peer = wire::probe(&pc, SocketAddrV4::new(Ipv4Addr::LOCALHOST, port))?;
    let jobs = pc.send(
        peer,
        scan(vec![dir.join("相册"), dir.join("empty")], false)?,
        None,
    )?;
    done(&jobs);
    for line in lines {
        println!("{}", line?)
    }
    ensure!(child.wait()?.success());
    pc.quit.store(true, Relaxed);
    Ok(())
}
#[test]
#[ignore = "uses local disk for a 4 GiB+ transfer"]
fn large_pause_resume() -> Result<()> {
    let len = (4u64 << 30) + 777;
    // Restore an interrupted local test fixture only when explicitly supplied.
    let restore = std::env::var("CROSSDROP_RESUME_TEST").ok();
    let mut roots = vec![];
    if let Some(ids) = &restore {
        for tag in ids.split(',') {
            ensure!(tag.len() == 32 && tag.bytes().all(|b| b.is_ascii_hexdigit()));
            let p = std::env::current_dir()?.join("target/testdata").join(tag);
            ensure!(p.is_dir());
            roots.push(p)
        }
        ensure!(roots.len() == 4)
    } else {
        for _ in 0..4 {
            roots.push(folder())
        }
    }
    let (rx, addr) = local_in(roots[0].clone())?;
    let tx = App::load(roots[1].clone())?;
    let peer = wire::probe(&tx, addr)?;
    let dir = roots[2].clone();
    ensure!(storage::available(&dir)? > 12 << 30);
    let src = roots[3].join("large.bin");
    if restore.is_none() {
        let mut f = File::create_new(&src)?;
        f.set_len(len)?;
        println!("Preparing file {src:?}");
        for pos in [0, BLOCK - 2, 2 << 30, (4 << 30) - 2, len - 4] {
            f.seek(SeekFrom::Start(pos))?;
            f.write_all(b"test")?
        }
        drop(f);
    } else {
        ensure!(fs::metadata(&src)?.len() == len)
    }
    rx.cfg
        .get_lock()
        .trusted
        .insert(tx.identity.pin.clone(), ("sender".into(), true));
    rx.cfg.get_lock().dir = dir.clone();
    println!("Starting transfer");
    let start = Instant::now();
    let jobs = tx.send(peer, scan(vec![src.clone()], false)?, None)?;
    let j = &jobs[0];
    if restore.is_none() {
        wait(|| j.bytes.load(Relaxed) > 32 << 20 || j.ended.load(Relaxed));
        ensure!(!j.ended.load(Relaxed), "{:?}", j.state.get_lock());
        tx.control(&j.uid, false, "pause");
        wait(|| j.ended.load(Relaxed) && rx.jobs.get_lock().iter().all(|j| j.ended.load(Relaxed)));
        assert_eq!(*j.state.get_lock(), State::Paused);
        let previous = rx.jobs.get_lock()[0].bytes.load(Relaxed);
        ensure!(previous > BLOCK);
        println!("paused at {previous}");
        tx.control(&j.uid, false, "retry");
    }
    let start2 = Instant::now();
    let mut reported = 0;
    while !j.ended.load(Relaxed) {
        let current = j.bytes.load(Relaxed);
        if current > 0 && (reported == 0 || current > reported + (256 << 20)) {
            println!("Progress: {current}/{len} at {:?}", start2.elapsed());
            reported = current;
        }
        ensure!(start2.elapsed().as_secs() < 1800, "transfer timeout");
        thread::sleep(Duration::from_millis(100))
    }
    done(&jobs);
    let out = dir.join("large.bin");
    ensure!(fs::metadata(&out)?.len() == len);
    let digest = |p: &Path| -> Result<_> {
        let mut h = Sha256::new();
        let mut file = File::open(p)?;
        let mut buf = vec![0; 1024 * 1024];
        loop {
            let n = file.read(&mut buf)?;
            if n == 0 {
                break;
            }
            h.update(&buf[..n]);
        }
        Ok(hex(&h.finalize()))
    };
    println!("4 GiB + 777 bytes transferred in {:?}", start.elapsed());
    assert_eq!(digest(&src)?, digest(&out)?);
    if restore.is_none() {
        fs::remove_file(out)?;
        fs::remove_file(src)?;
    }
    rx.quit.store(true, Relaxed);
    Ok(())
}
#[test]
fn header_limits() {
    for h in [
        "GET /info HTTP/1.1\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\n",
        "GET /info HTTP/1.1\r\nTransfer-Encoding: chunked\r\nContent-Length: 1\r\n\r\n",
        "abcd",
    ] {
        assert!(wire::header(&mut h.as_bytes()).is_err())
    }
}

#[test]
fn portable_profile() -> Result<()> {
    let path = std::env::current_dir()?.join("target/smoke");
    let app = App::load(path.clone())?;
    {
        let mut cfg = app.cfg.get_lock();
        cfg.name = "本机界面测试".into();
        cfg.tray = false;
        // Keep the release smoke test off the physical LAN.
        cfg.adapter = "test-only".into();
    }
    app.save(false)?;
    let again = App::load(path)?;
    assert_eq!(again.identity.pin, app.identity.pin);
    assert_eq!(again.cfg.get_lock().name, "本机界面测试");
    assert!(!again.cfg.get_lock().tray);
    Ok(())
}
