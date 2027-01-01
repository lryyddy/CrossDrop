use super::*;
use std::collections::VecDeque;
use windows_sys::Win32::Storage::FileSystem::{FILE_ATTRIBUTE_REPARSE_POINT, GetDriveTypeW};

// Never enlarge the original. Independent width/height clamps distort tall screenshots.
pub(super) fn fit(w: u32, h: u32, max_w: u32, max_h: u32) -> (u32, u32) {
    let scale = (max_w as f64 / w as f64)
        .min(max_h as f64 / h as f64)
        .min(1.);
    (
        ((w as f64 * scale).round() as u32).max(1),
        ((h as f64 * scale).round() as u32).max(1),
    )
}

// A clipboard event can still be queued when the window closes.
pub(super) struct PendingShot(pub Option<Source>);
impl Drop for PendingShot {
    fn drop(&mut self) {
        if let Some(src) = self.0.take() {
            let _ = fs::remove_file(src.path);
        }
    }
}
pub(super) enum Paste {
    Text(String),
    Files(Vec<PathBuf>),
    Photo(PendingShot, image::RgbaImage),
}
pub(super) fn read_paste(cache: PathBuf) -> Result<Paste> {
    let mut clipboard = arboard::Clipboard::new()?;
    if let Ok(files) = clipboard.get().file_list()
        && !files.is_empty()
    {
        return Ok(Paste::Files(files));
    }
    let Ok(image) = clipboard.get_image() else {
        return Ok(Paste::Text(
            clipboard.get_text().context("剪贴板没有可用内容")?,
        ));
    };
    drop(clipboard);
    let img = image::RgbaImage::from_raw(
        image.width as u32,
        image.height as u32,
        image.bytes.into_owned(),
    )
    .context("无效的剪贴板图像")?;
    let (w, h) = fit(img.width(), img.height(), 850, 500);
    let preview = image::imageops::thumbnail(&img, w, h);
    fs::create_dir_all(&cache)?;
    let path = cache.join(format!("截图_{}.png", &id()[..12]));
    let result = img
        .save(&path)
        .map_err(anyhow::Error::from)
        .and_then(|_| storage::scan(vec![path.clone()], true))
        .map(|mut sources| Paste::Photo(PendingShot(Some(sources.remove(0))), preview));
    if result.is_err() {
        let _ = fs::remove_file(path);
    }
    result
}

// Only local JPEG/PNG sources supplied by the user. No remote metadata, history or file cache.
fn decode(src: &Source) -> Option<image::RgbaImage> {
    decode_image(src, false)
}
fn decode_image(src: &Source, full: bool) -> Option<image::RgbaImage> {
    let input_limit = if full { 48u64 << 20 } else { 12u64 << 20 };
    let name = shown(&src.path);
    let drive = name.as_bytes().get(..3)?;
    if !drive[0].is_ascii_alphabetic() || &drive[1..] != b":\\" {
        return None;
    }
    let root = storage::wide(&name[..3]);
    if !matches!(unsafe { GetDriveTypeW(root.as_ptr()) }, 2 | 3) {
        return None;
    }
    let meta = fs::symlink_metadata(&src.path).ok()?;
    if !meta.is_file()
        || meta.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0
        || meta.len() > input_limit
    {
        return None;
    }
    let mut reader = image::ImageReader::new(BufReader::new(
        File::open(&src.path).ok()?.take(input_limit),
    ))
    .with_guessed_format()
    .ok()?;
    if !matches!(
        reader.format(),
        Some(
            image::ImageFormat::Jpeg
                | image::ImageFormat::Png
                | image::ImageFormat::Gif
                | image::ImageFormat::WebP
                | image::ImageFormat::Bmp
        )
    ) {
        return None;
    }
    let mut limits = image::Limits::default();
    let edge = if full { 16384 } else { 8192 };
    limits.max_image_width = Some(edge);
    limits.max_image_height = Some(edge);
    limits.max_alloc = Some(if full { 176 << 20 } else { 64 << 20 });
    reader.limits(limits);
    use image::ImageDecoder;
    let mut decoder = reader.into_decoder().ok()?;
    let (w, h) = decoder.dimensions();
    if w == 0
        || h == 0
        || u64::from(w) * u64::from(h) > if full { 36_000_000 } else { 13_000_000 }
        || decoder.total_bytes() > if full { 148 << 20 } else { 52 << 20 }
    {
        return None;
    }
    let orientation = decoder.orientation().ok();
    let image = image::DynamicImage::from_decoder(decoder).ok()?;
    let (x, y) = if full {
        fit(w, h, 2048, 2048)
    } else {
        fit(w, h, 100, 80)
    };
    let mut image = if x == w && y == h {
        image
    } else {
        image.thumbnail(x, y)
    };
    if let Some(o) = orientation {
        image.apply_orientation(o)
    }
    Some(image.into_rgba8())
}

// A single decoder and a bounded output slot. Skip superseded requests on rapid navigation.
pub(super) struct Gallery {
    requests: mpsc::Sender<Source>,
    ready: mpsc::Receiver<(String, Option<image::RgbaImage>)>,
    pub(super) current: String,
}
impl Gallery {
    pub(super) fn new() -> Self {
        let (requests, rx) = mpsc::channel::<Source>();
        let (tx, ready) = mpsc::sync_channel(1);
        thread::spawn(move || {
            while let Ok(first) = rx.recv() {
                let source = rx.try_iter().last().unwrap_or(first);
                let frame = decode_image(&source, true);
                if tx.send((source.meta.id, frame)).is_err() {
                    break;
                }
            }
        });
        Self {
            requests,
            ready,
            current: String::new(),
        }
    }
    pub(super) fn load(&mut self, source: &Source) {
        self.current = source.meta.id.clone();
        let _ = self.requests.send(source.clone());
    }
    pub(super) fn tick(&self, w: &MainWindow) {
        while let Ok((key, result)) = self.ready.try_recv() {
            if key != self.current {
                continue;
            }
            match result {
                Some(img) => {
                    w.set_preview(rgba(&img, img.width(), img.height()));
                    w.set_photo_status("".into());
                }
                None => w.set_photo_status("无法预览，图片过大、格式不支持或文件已失效".into()),
            }
        }
    }
}

type ResultRow = (String, Option<image::RgbaImage>);
#[derive(Default)]
pub(super) struct Thumbnails {
    cache: VecDeque<(String, Image)>,
    pending: Option<mpsc::Receiver<ResultRow>>,
    generation: Arc<AtomicU64>,
    range: (usize, usize),
    tried: HashSet<String>,
}
impl Thumbnails {
    pub fn interrupt(&mut self) {
        self.generation.fetch_add(1, Relaxed);
        self.range = (0, 0);
    }
    pub fn reset(&mut self) {
        self.interrupt();
        self.tried.clear();
        self.cache.clear();
    }
    pub fn tick(&mut self, w: &MainWindow, queue: &[Source], busy: bool) {
        let first = (w.get_first_row().max(0) as usize).min(queue.len());
        let end = (first + w.get_visible_rows().clamp(1, 64) as usize).min(queue.len());
        let range =
            if busy || w.get_page() != 0 || !w.get_modal().is_empty() || !w.window().is_visible() {
                (0, 0)
            } else {
                (first, end)
            };
        if self.range != range {
            self.range = range;
            self.generation.fetch_add(1, Relaxed);
        }
        let model = w.get_queue();
        if let Some(rx) = &self.pending {
            loop {
                match rx.try_recv() {
                    Ok((id, Some(bitmap))) => {
                        if let Some(i) = queue.iter().position(|s| s.meta.id == id)
                            && let Some(mut row) = model.row_data(i)
                            && row.key == id
                        {
                            row.picture = rgba(&bitmap, bitmap.width(), bitmap.height());
                            self.cache.push_back((id, row.picture.clone()));
                            model.set_row_data(i, row);
                        }
                    }
                    Ok((id, None)) => {
                        self.tried.insert(id);
                    }
                    Err(mpsc::TryRecvError::Empty) => return,
                    Err(mpsc::TryRecvError::Disconnected) => {
                        self.pending = None;
                        break;
                    }
                }
            }
        }
        // Each cached bitmap uses at most 100 x 80 x 4 bytes. The model shares that allocation.
        while self.cache.len() > 128 {
            if let Some((id, _)) = self.cache.pop_front()
                && let Some(i) = queue.iter().position(|s| s.meta.id == id)
                && let Some(mut row) = model.row_data(i)
                && row.key == id
            {
                row.picture = Image::default();
                model.set_row_data(i, row);
            }
        }
        if range.0 == range.1 {
            return;
        }
        let mut work = Vec::new();
        for (i, s) in queue.iter().enumerate().take(end).skip(first) {
            if !matches!(
                s.meta.mime_type.as_str(),
                "image/jpeg" | "image/png" | "image/gif" | "image/bmp" | "image/webp"
            ) || s.meta.size > 12 << 20
                || self.tried.contains(&s.meta.id)
            {
                continue;
            }
            if let Some(row) = model.row_data(i)
                && row.picture.size().width == 0
            {
                work.push(s.clone());
            }
        }
        if work.is_empty() {
            return;
        }
        let generation = self.generation.clone();
        let tag = generation.load(Relaxed);
        let (tx, rx) = mpsc::channel();
        self.pending = Some(rx);
        thread::spawn(move || {
            for s in work {
                if generation.load(Relaxed) != tag {
                    break;
                }
                let bitmap = decode(&s);
                if tx.send((s.meta.id, bitmap)).is_err() {
                    break;
                }
            }
        });
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn proportional_preview() {
        assert_eq!(fit(1080, 2400, 850, 500), (225, 500));
        assert_eq!(fit(3400, 400, 850, 500), (850, 100));
        assert_eq!(fit(24, 32, 850, 500), (24, 32));
    }
    #[test]
    fn bounded_local_thumbnail() -> Result<()> {
        let p = std::env::current_dir()?
            .join("target")
            .join(format!("{}.png", id()));
        image::RgbaImage::new(600, 300).save(&p)?;
        let s = storage::scan(vec![p.clone()], false)?.remove(0);
        assert_eq!(decode(&s).unwrap().dimensions(), (100, 50));
        fs::write(&p, b"not a png")?;
        assert!(decode(&s).is_none());
        fs::remove_file(p)?;
        Ok(())
    }
}
