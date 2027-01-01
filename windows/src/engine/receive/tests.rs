use super::*;
use crate::tests::{dummy, folder, wait};

#[test]
fn slow_checkpoint_check_does_not_use_up_human_confirmation_time() {
    let secs = Duration::from_secs;
    assert_eq!(confirmation_budget(0, Duration::ZERO), secs(115));
    assert_eq!(confirmation_budget(4 << 30, secs(130)), secs(245));
    assert_eq!(confirmation_budget(256 << 20, secs(900)), secs(885));
    assert_eq!(confirmation_budget(1, secs(900)), secs(165));
}

fn file(name: &str, size: u64) -> Meta {
    Meta {
        id: id(),
        name: name.into(),
        folder: "相册/这次旅行".into(),
        size,
        source: sha(name),
        ..Default::default()
    }
}
fn request(files: Vec<Meta>) -> Offer {
    Offer {
        sender_id: sha("other user"),
        sender_name: "手机".into(),
        sender_brand: "Android".into(),
        text_bytes: if files.is_empty() { 5 } else { 0 },
        files,
        batch: id(),
    }
}
fn trusted(offer: &Offer) -> Result<Arc<App>> {
    let app = App::load(folder())?;
    app.cfg
        .get_lock()
        .trusted
        .insert(offer.sender_id.clone(), (offer.sender_name.clone(), true));
    Ok(app)
}
fn pair() -> Result<(TcpStream, TcpStream)> {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
    let client = TcpStream::connect(listener.local_addr()?)?;
    Ok((client, listener.accept()?.0))
}
#[test]
fn full_disk_falls_back_and_only_receives_selection() -> Result<()> {
    let dir = folder();
    let big = file("large.bin", storage::available(&dir)? + (1 << 30));
    let small = file("small.bin", 40);
    let offer = request(vec![big.clone(), small.clone()]);
    offer.validate(&offer.sender_id)?;
    let app = trusted(&offer)?;
    app.cfg.get_lock().dir = dir.clone();
    let (client, server) = pair()?;
    let rx = app.clone();
    let worker = thread::spawn(move || rx.accept_offer(offer, Ipv4Addr::LOCALHOST, &server));
    wait(|| {
        app.prompt
            .get_lock()
            .as_ref()
            .is_some_and(|p| p.space.is_some())
    });
    {
        let mut guard = app.prompt.get_lock();
        let p = guard.as_mut().unwrap();
        let cap = p.space.as_ref().unwrap();
        assert!(cap.error.is_none() && cap.shortage(big.size + small.size) > 0);
        assert_eq!(cap.shortage(small.size), 0);
        assert!(!dir.join("相册").exists());
        assert!(app.sessions.get_lock().is_empty());
        p.tx.send(Some(Decision {
            chosen: HashSet::from([small.id.clone()]),
            dir: dir.clone(),
            trust: false,
            auto_receive: false,
        }))
        .unwrap();
    }
    let result = worker.join().unwrap()?;
    drop(client);
    assert_eq!(result["offsets"][&small.id], 0);
    assert!(result["offsets"].get(&big.id).is_none());
    assert_eq!(app.jobs.get_lock().len(), 1);
    assert!(!dir.join("相册").exists());
    Ok(())
}
#[test]
fn unavailable_destination_can_change_for_one_batch_and_text_never_checks_disk() -> Result<()> {
    let m = file("abc.bin", 12);
    let offer = request(vec![m.clone()]);
    let app = trusted(&offer)?;
    let bad = folder().join("missing");
    app.cfg.get_lock().dir = bad.clone();
    let (_client, s) = pair()?;
    assert_eq!(
        app.accept_offer(request(vec![]), Ipv4Addr::LOCALHOST, &s)?["accepted"],
        true
    );
    let rx = app.clone();
    let worker = thread::spawn(move || rx.accept_offer(offer, Ipv4Addr::LOCALHOST, &s));
    wait(|| {
        app.prompt
            .get_lock()
            .as_ref()
            .is_some_and(|p| p.space.is_some())
    });
    let other = folder();
    {
        let mut guard = app.prompt.get_lock();
        let p = guard.as_mut().unwrap();
        assert!(p.space.take().unwrap().error.is_some());
        p.dir = other.clone();
    }
    wait(|| {
        app.prompt
            .get_lock()
            .as_ref()
            .is_some_and(|p| p.space.is_some())
    });
    {
        let guard = app.prompt.get_lock();
        let p = guard.as_ref().unwrap();
        assert!(p.space.as_ref().unwrap().error.is_none());
        p.tx.send(Some(Decision {
            chosen: HashSet::from([m.id.clone()]),
            dir: other.clone(),
            trust: false,
            auto_receive: false,
        }))
        .unwrap();
    }
    let result = worker.join().unwrap()?;
    assert_eq!(result["accepted"], true);
    assert_eq!(app.inbox(), bad);
    assert!(!bad.exists());
    let sessions = app.sessions.get_lock();
    let session = &sessions[result["sessionId"].as_str().unwrap()];
    assert_eq!(
        session.files[&m.id].key.as_ref().unwrap(),
        &Target::key(&other.canonicalize()?, &sha("other user"), &m)
    );
    Ok(())
}
#[test]
fn reservations_follow_active_bytes_and_reject_overcommit() -> Result<()> {
    let m = file("moving.bin", 4 * BLOCK);
    let offer = request(vec![m.clone()]);
    let app = trusted(&offer)?;
    let dir = folder();
    app.cfg.get_lock().dir = dir.clone();
    let (_peer, s) = pair()?;
    let answer = app.accept_offer(offer, Ipv4Addr::LOCALHOST, &s)?;
    let sid = answer["sessionId"].as_str().unwrap();
    let volume = storage::destination_volume(&dir, false)?;
    let mut sessions = app.sessions.get_lock();
    assert_eq!(reserved(&sessions, volume), RESERVE + m.size);
    assert_eq!(reserved(&sessions, volume.wrapping_add(1)), RESERVE);
    let entry = sessions.get_mut(sid).unwrap().files.get_mut(&m.id).unwrap();
    let _worker = entry.target.take();
    entry.job.bytes.store(BLOCK, Relaxed);
    assert_eq!(reserved(&sessions, volume), RESERVE + 3 * BLOCK);
    drop(sessions);
    let n = file("other", storage::available(&dir)? - RESERVE - 1024);
    let o = request(vec![n.clone()]);
    let mut plan = app.plan(&o, &dir)?;
    let selected = Decision {
        chosen: HashSet::from([n.id]),
        dir,
        trust: false,
        auto_receive: false,
    };
    assert!(app.register(&o, &selected, &mut plan)?.is_none());
    assert_eq!(app.sessions.get_lock().len(), 1);
    Ok(())
}
#[test]
fn preview_reuses_verified_resume_and_keeps_old_folder() -> Result<()> {
    let src = folder().join("image.bin");
    fs::write(&src, vec![42u8; BLOCK as usize + 512])?;
    let source = storage::scan(vec![src], false)?.remove(0);
    let m = &source.meta;
    let offer = request(vec![m.clone()]);
    let app = trusted(&offer)?;
    let dir = folder();
    let j = dummy();
    let mut data = vec![];
    storage::send(&source, &j, 0, &mut data)?;
    let mut t = Target::prepare(
        &dir.canonicalize()?,
        &app.root.join("resume"),
        &offer.sender_id,
        m.clone(),
        &j,
    )?;
    assert!(t.receive(&mut &data[..BLOCK as usize + 32], &j).is_err());
    drop(t);
    let mut plan = None;
    let first = app.preview(&offer, &dir, &mut plan)?;
    assert_eq!(first.offsets[&m.id], BLOCK);
    let again = app.preview(&offer, &dir, &mut plan)?;
    assert!(Arc::ptr_eq(&first.offsets, &again.offsets));
    let other = folder();
    assert!(app.preview(&offer, &other, &mut plan)?.offsets.is_empty());
    assert_eq!(app.preview(&offer, &dir, &mut plan)?.offsets[&m.id], BLOCK);
    let d = Decision {
        chosen: HashSet::from([m.id.clone()]),
        dir,
        trust: false,
        auto_receive: false,
    };
    let resp = app.register(&offer, &d, plan.as_mut().unwrap())?.unwrap();
    assert_eq!(resp["offsets"][&m.id], BLOCK);
    Ok(())
}
