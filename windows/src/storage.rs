use super::*;
use std::os::windows::ffi::OsStrExt;
use windows_sys::Win32::Storage::FileSystem::*;

pub fn wide(p: impl AsRef<Path>) -> Vec<u16> {
    p.as_ref()
        .as_os_str()
        .encode_wide()
        .chain(Some(0))
        .collect()
}
pub fn atomic(path: &Path, data: &[u8]) -> Result<()> {
    let tmp = path.with_extension(format!("{}.tmp", id()));
    File::create_new(&tmp)?.write_all(data)?;
    // The portable data directory itself may be deeply nested. The Windows
    // std implementation handles long paths for both names during replacement.
    if let Err(e) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(tmp);
        return Err(e.into());
    }
    Ok(())
}
// Check the directory handle without creating a probe file. Use the volume
// serial rather than the drive letter (mount points may share a drive).
pub fn destination_volume(dir: &Path, creating_inbox: bool) -> Result<u32> {
    use std::os::windows::io::AsRawHandle;
    let access = if creating_inbox {
        FILE_ADD_SUBDIRECTORY
    } else {
        FILE_ADD_FILE
    };
    let f = File::options()
        .access_mode(FILE_READ_ATTRIBUTES | access)
        .share_mode(FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE)
        .custom_flags(FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT)
        .open(dir)
        .context("目录不可写，请更换接收目录")?;
    let mut info = BY_HANDLE_FILE_INFORMATION::default();
    ensure!(
        unsafe { GetFileInformationByHandle(f.as_raw_handle(), &mut info) } != 0
            && info.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)
                == FILE_ATTRIBUTE_DIRECTORY,
        "接收目录不可用，请重新选择"
    );
    Ok(info.dwVolumeSerialNumber)
}
pub fn available(dir: &Path) -> Result<u64> {
    let mut bytes = 0;
    ensure!(
        unsafe {
            GetDiskFreeSpaceExW(
                wide(dir).as_ptr(),
                &mut bytes,
                std::ptr::null_mut(),
                std::ptr::null_mut(),
            )
        } != 0,
        "无法读取目标磁盘空间"
    );
    Ok(bytes)
}
pub fn part_len(n: u64, offset: u64) -> Result<u64> {
    ensure!(
        offset <= n && offset.is_multiple_of(BLOCK) && n <= 16 << 40,
        "断点无效"
    );
    let rest = n - offset;
    Ok(rest + 32 * (rest.div_ceil(BLOCK) + 1 + u64::from(offset > 0)))
}
#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Meta {
    pub id: String,
    pub name: String,
    pub folder: String,
    pub size: u64,
    pub source: String,
    pub mime_type: String,
    pub digest: String,
}
fn segment(s: &str) -> bool {
    !s.trim().is_empty()
        && s.len() <= 240
        && !s.ends_with([' ', '.'])
        && !s.chars().any(|c| {
            c.is_control() || "\\/:*?\"<>|".contains(c) || ('\u{202a}'..='\u{202e}').contains(&c)
        })
}
fn safe_name(s: &str) -> String {
    let stem = s.split('.').next().unwrap().trim().to_ascii_uppercase();
    if matches!(
        stem.as_str(),
        "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$"
    ) || (stem.starts_with("COM") || stem.starts_with("LPT"))
        && stem.chars().count() == 4
        && stem.ends_with(|c: char| "0123456789¹²³".contains(c))
    {
        format!("_{s}")
    } else {
        s.to_string()
    }
}
impl Meta {
    pub fn path(&self) -> String {
        if self.folder.is_empty() {
            self.name.clone()
        } else {
            format!("{}/{}", self.folder, self.name)
        }
    }
    pub fn check(&self) -> Result<()> {
        ensure!(
            is_id(&self.id)
                && segment(&self.name)
                && self.size <= 16 << 40
                && pin(&self.source)
                && self.digest.is_empty()
                && self.folder.len() <= 1024
                && (self.folder.is_empty() || self.folder.split('/').all(segment)),
            "文件名、大小或协议不支持：{}",
            self.name
        );
        Ok(())
    }
}
#[derive(Clone, Debug)]
pub struct Source {
    pub path: PathBuf,
    pub meta: Meta,
    pub cached: bool,
}
fn plain(m: &fs::Metadata) -> bool {
    m.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT == 0
}
fn source_key(p: &Path, m: &fs::Metadata) -> String {
    sha(format!(
        "{}|{}|{}|{}",
        p.display(),
        m.len(),
        m.creation_time(),
        m.last_write_time()
    ))
}
pub fn scan(paths: Vec<PathBuf>, cached: bool) -> Result<Vec<Source>> {
    let mut list = Vec::new();
    let mut stack: Vec<_> = paths
        .into_iter()
        .rev()
        .map(|p| (p, String::new()))
        .collect();
    while let Some((p, folder)) = stack.pop() {
        let name = p
            .file_name()
            .and_then(|s| s.to_str())
            .context("请选择具体文件或子目录")?
            .to_owned();
        ensure!(
            folder.len() <= 1024,
            "相对目录超过 1024 字节，请选择更下级的文件夹发送"
        );
        ensure!(name.len() <= 240, "文件或目录名超过 240 字节，请缩短名称");
        ensure!(segment(&name), "文件或目录名包含不支持的字符：{name}");
        let m = fs::symlink_metadata(&p).with_context(|| format!("无法读取 {}", p.display()))?;
        ensure!(plain(&m), "无法发送链接或云端占位符：{name}");
        if m.is_dir() {
            let sub = if folder.is_empty() {
                name
            } else {
                format!("{folder}/{name}")
            };
            let mut children = fs::read_dir(p)?.collect::<std::io::Result<Vec<_>>>()?;
            children.sort_by_key(|x| x.file_name());
            stack.extend(children.into_iter().rev().map(|x| (x.path(), sub.clone())));
            continue;
        }
        ensure!(m.is_file() && list.len() < 2000, "单批最多 2000 个普通文件");
        let mime = match p
            .extension()
            .unwrap_or_default()
            .to_string_lossy()
            .to_lowercase()
            .as_str()
        {
            "jpg" | "jpeg" | "jfif" => "image/jpeg",
            "bmp" => "image/bmp",
            "png" => "image/png",
            "webp" => "image/webp",
            "gif" => "image/gif",
            "heic" => "image/heic",
            "mp4" => "video/mp4",
            "mov" => "video/quicktime",
            "mkv" => "video/x-matroska",
            "mp3" => "audio/mpeg",
            "wav" => "audio/wav",
            "pdf" => "application/pdf",
            "txt" => "text/plain",
            "apk" => "application/vnd.android.package-archive",
            "zip" => "application/zip",
            _ => "application/octet-stream",
        };
        let meta = Meta {
            id: id(),
            name,
            folder,
            size: m.len(),
            source: source_key(&p, &m),
            mime_type: mime.into(),
            digest: String::new(),
        };
        meta.check()?;
        list.push(Source {
            meta,
            path: p,
            cached,
        });
    }
    ensure!(!list.is_empty(), "目录中没有文件");
    Ok(list)
}
// Re-queue a specific regular file, never a directory that has replaced it.
pub fn from_record(record: &engine::Record) -> Result<Vec<Source>> {
    ensure!(
        record.text.is_none() && !record.path.as_os_str().is_empty(),
        "没有可用的本地文件"
    );
    let path = &record.path;
    let meta = fs::symlink_metadata(path).context("原文件已移动、删除或缓存已清理")?;
    ensure!(
        plain(&meta) && meta.is_file(),
        "原路径已变化，请重新选择文件"
    );
    ensure!(
        meta.len() == record.size,
        "文件大小已变化，请核对后重新选择"
    );
    let files = scan(vec![path.clone()], false)?;
    ensure!(
        files.len() == 1 && files[0].path == *path && files[0].meta.size == record.size,
        "文件已变化，请核对后重新选择"
    );
    Ok(files)
}
fn block(
    input: &mut impl Read,
    mut dest: impl Write,
    job: &Job,
    start: u64,
    n: u64,
    buf: &mut [u8],
    progress: bool,
) -> Result<[u8; 32]> {
    let mut hash = Sha256::new();
    let mut pos = 0;
    while pos < n {
        job.check()?;
        let len = (n - pos).min(buf.len() as u64) as usize;
        let data = &mut buf[..len];
        input.read_exact(data)?;
        hash.update(&*data);
        dest.write_all(data)?;
        pos += len as u64;
        if progress {
            job.bytes.store(start + pos, Relaxed)
        }
    }
    Ok(hash.finalize().into())
}
pub fn send(src: &Source, job: &Job, offset: u64, out: &mut impl Write) -> Result<String> {
    part_len(src.meta.size, offset)?;
    let mut f = File::options()
        .read(true)
        .share_mode(FILE_SHARE_READ)
        .open(&src.path)?;
    let check = |f: &File| -> Result<()> {
        ensure!(
            source_key(&src.path, &f.metadata()?) == src.meta.source,
            "源文件已改变，请重新选择"
        );
        Ok(())
    };
    check(&f)?;
    let mut root = Sha256::new();
    let mut buf = vec![0; 262144];
    if offset > 0 {
        f.seek(SeekFrom::Start(offset - BLOCK))?;
        let h = block(&mut f, std::io::sink(), job, 0, BLOCK, &mut buf, false)?;
        out.write_all(&h)?;
        root.update(h)
    }
    let mut pos = offset;
    while pos < src.meta.size {
        let n = BLOCK.min(src.meta.size - pos);
        let h = block(&mut f, &mut *out, job, pos, n, &mut buf, true)?;
        out.write_all(&h)?;
        root.update(h);
        pos += n
    }
    check(&f)?;
    job.check()?;
    let end = root.finalize();
    out.write_all(&end)?;
    Ok(hex(&end))
}

// Directory handles prevent junction replacement while creating or publishing files.
fn directory(base: &Path, folder: &str, create: bool) -> Result<(PathBuf, Vec<File>)> {
    let mut p = base.to_owned();
    let mut guards = vec![];
    for segment in std::iter::once("").chain(folder.split('/').filter(|s| !s.is_empty())) {
        if !segment.is_empty() {
            p.push(safe_name(segment));
            if create && let Err(e) = fs::create_dir(&p) {
                ensure!(
                    e.kind() == std::io::ErrorKind::AlreadyExists,
                    "无法创建接收目录：{e}"
                )
            }
        }
        let g = File::options()
            .access_mode(FILE_READ_ATTRIBUTES)
            .share_mode(FILE_SHARE_READ | FILE_SHARE_WRITE)
            .custom_flags(FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT)
            .open(&p)?;
        let m = g.metadata()?;
        ensure!(plain(&m) && m.is_dir(), "接收路径包含目录链接");
        guards.push(g);
    }
    Ok((p, guards))
}
fn regular(file: &File) -> Result<()> {
    let m = file.metadata()?;
    ensure!(plain(&m) && m.is_file(), "断点文件类型异常");
    use std::os::windows::io::AsRawHandle;
    let mut info = BY_HANDLE_FILE_INFORMATION::default();
    ensure!(
        unsafe { GetFileInformationByHandle(file.as_raw_handle(), &mut info) } != 0
            && info.nNumberOfLinks == 1,
        "断点文件存在链接"
    );
    Ok(())
}
pub struct Target {
    pub meta: Meta,
    pub offset: u64,
    pub key: String,
    folder: PathBuf,
    part: PathBuf,
    ledger: PathBuf,
    handle: Option<File>,
    boundary: [u8; 32],
    _guards: Vec<File>,
}
impl Target {
    pub fn key(base: &Path, pin: &str, m: &Meta) -> String {
        sha(format!(
            "{}|{pin}|{}|{}|{}",
            base.display(),
            m.source,
            m.path(),
            m.size
        ))
    }
    pub fn prepare(base: &Path, cache: &Path, pin: &str, m: Meta, job: &Job) -> Result<Self> {
        m.check()?;
        let key = Self::key(base, pin, &m);
        // A preview may be rejected or moved. Only an existing checkpoint
        // needs to open the destination tree before actual receipt.
        let mut folder = base.to_owned();
        let mut guards = Vec::new();
        let ledger = cache.join(format!("{key}.resume"));
        let mut prefix = [0u8; 32];
        let mut off = 0;
        let mut handle = None;
        let mut token = id();
        if ledger.try_exists()?
            && let Some(existing) = match directory(base, &m.folder, false) {
                Ok(path) => Some(path),
                Err(e)
                    if e.downcast_ref::<std::io::Error>()
                        .is_some_and(|e| e.kind() == std::io::ErrorKind::NotFound) =>
                {
                    None
                }
                Err(e) => return Err(e),
            }
        {
            (folder, guards) = existing;
            let mut log = File::open(&ledger)?;
            log.read_exact(&mut prefix)?;
            token = String::from_utf8(prefix.to_vec())?;
            ensure!(is_id(&token));
            let mut f = File::options()
                .read(true)
                .write(true)
                .share_mode(0)
                .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
                .open(folder.join(format!(".{token}.part")));
            if let Err(e) = &f {
                if e.kind() != std::io::ErrorKind::NotFound {
                    bail!("无法读取断点：{e}")
                }
            }
            if let Ok(ref mut f) = f {
                regular(f)?;
                let mut buf = vec![0; 262144];
                let limit = m.size.min(f.metadata()?.len());
                while off + BLOCK <= limit {
                    let mut digest = [0; 32];
                    if log.read_exact(&mut digest).is_err() {
                        break;
                    }
                    let hash = block(f, std::io::sink(), job, off, BLOCK, &mut buf, false)?;
                    if hash != digest {
                        break;
                    }
                    prefix = hash;
                    off += BLOCK;
                }
                f.seek(SeekFrom::Start(off))?;
            }
            handle = f.ok();
        }
        let part = folder.join(format!(".{token}.part"));
        Ok(Self {
            meta: m,
            offset: off,
            key,
            folder,
            part,
            ledger,
            handle,
            boundary: prefix,
            _guards: guards,
        })
    }
    pub fn discard(&mut self) {
        drop(self.handle.take());
        if !self._guards.is_empty() && self.ledger.exists() {
            let _ = fs::remove_file(&self.part);
            let _ = fs::remove_file(&self.ledger);
        }
    }
    pub fn receive(&mut self, input: &mut impl Read, job: &Job) -> Result<(String, PathBuf)> {
        let mut root = Sha256::new();
        let mut pos = self.offset;
        if pos > 0 {
            let h = read_hash(input)?;
            if h != self.boundary {
                self.discard();
                bail!("断点不匹配，请重新发送")
            }
            root.update(h)
        }
        let mut f = if let Some(f) = self.handle.take() {
            f
        } else {
            if self._guards.is_empty() {
                let (folder, guards) = directory(&self.folder, &self.meta.folder, true)?;
                self.part = folder.join(self.part.file_name().context("缺少临时文件名")?);
                self.folder = folder;
                self._guards = guards;
            }
            let f = File::options()
                .create_new(true)
                .write(true)
                .share_mode(0)
                .open(&self.part)?;
            let token = self
                .part
                .file_stem()
                .unwrap()
                .to_str()
                .unwrap()
                .trim_start_matches('.');
            if let Err(e) = atomic(&self.ledger, token.as_bytes()) {
                drop(f);
                let _ = fs::remove_file(&self.part);
                return Err(e);
            }
            f
        };
        f.set_len(pos)?;
        let mut ledger = File::options().write(true).open(&self.ledger)?;
        ledger.set_len(32 + 32 * (pos / BLOCK))?;
        ledger.seek(SeekFrom::End(0))?;
        let mut buf = vec![0; 262144];
        while pos < self.meta.size {
            let n = BLOCK.min(self.meta.size - pos);
            let h = block(input, &mut f, job, pos, n, &mut buf, true)?;
            ensure!(read_hash(input)? == h, "分块校验失败，请重试");
            if n == BLOCK {
                ledger.write_all(&h)?
            }
            root.update(h);
            pos += n;
        }
        let trailer = read_hash(input)?;
        ensure!(root.finalize()[..] == trailer, "最终校验失败");
        job.check()?;
        f.flush()?;
        ensure!(f.metadata()?.len() == self.meta.size);
        drop(f);
        drop(ledger);
        let name = safe_name(&self.meta.name);
        for i in 0..10000 {
            let mut p = self.folder.clone();
            if i == 0 {
                p.push(&name)
            } else {
                let x = Path::new(&name);
                let mut n = format!("{} ({i})", x.file_stem().unwrap().to_string_lossy());
                if let Some(ext) = x.extension() {
                    n.push('.');
                    n.push_str(&ext.to_string_lossy())
                }
                p.push(n)
            }
            if unsafe { MoveFileExW(wide(&self.part).as_ptr(), wide(&p).as_ptr(), 0) } != 0 {
                let _ = fs::remove_file(&self.ledger);
                return Ok((hex(&trailer), p));
            }
            let e = std::io::Error::last_os_error();
            if e.kind() != std::io::ErrorKind::AlreadyExists {
                return Err(e.into());
            }
        }
        bail!("同名文件过多")
    }
}
fn read_hash(input: &mut impl Read) -> Result<[u8; 32]> {
    let mut h = [0u8; 32];
    input.read_exact(&mut h)?;
    Ok(h)
}
