use super::*;
use std::ptr::{null, null_mut};
use storage::wide;
use windows_sys::{
    Win32::{
        Foundation::*,
        System::{LibraryLoader::GetModuleHandleW, Power::*, Registry::*},
        UI::{Shell::*, WindowsAndMessaging::*},
    },
    core::w,
};
pub fn alert(s: &str) {
    unsafe {
        MessageBoxW(
            null_mut(),
            wide(s).as_ptr(),
            w!("极速互传"),
            MB_OK | MB_ICONWARNING,
        );
    }
}
pub fn elevated() -> bool {
    use windows_sys::Win32::{
        Security::{GetTokenInformation, TOKEN_ELEVATION, TOKEN_QUERY, TokenElevation},
        System::Threading::{GetCurrentProcess, OpenProcessToken},
    };
    unsafe {
        let mut token = null_mut();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut token) == 0 {
            return false;
        }
        let mut info = TOKEN_ELEVATION::default();
        let mut len = 0;
        let ok = GetTokenInformation(
            token,
            TokenElevation,
            (&mut info as *mut TOKEN_ELEVATION).cast(),
            std::mem::size_of_val(&info) as u32,
            &mut len,
        );
        CloseHandle(token);
        ok != 0 && info.TokenIsElevated != 0
    }
}
pub fn awake(active: bool) {
    unsafe {
        SetThreadExecutionState(ES_CONTINUOUS | if active { ES_SYSTEM_REQUIRED } else { 0 });
    }
}
const RUN: *const u16 = w!("Software\\Microsoft\\Windows\\CurrentVersion\\Run");
const KEY: *const u16 = w!("FastDropPC");
fn startup_value() -> Result<Vec<u16>> {
    Ok(wide(format!(
        "\"{}\" --tray",
        std::env::current_exe()?.display()
    )))
}
pub fn startup() -> bool {
    let mut buf = [0u16; 512];
    let mut n = 1024;
    let err = unsafe {
        RegGetValueW(
            HKEY_CURRENT_USER,
            RUN,
            KEY,
            RRF_RT_REG_SZ,
            null_mut(),
            buf.as_mut_ptr().cast(),
            &mut n,
        )
    };
    err == 0 && startup_value().is_ok_and(|v| buf[..n as usize / 2] == v)
}
pub fn set_startup(enable: bool) -> Result<()> {
    let value = startup_value()?;
    ensure!(value.len() <= 260, "路径过长，无法添加登录启动项");
    let rc = unsafe {
        if enable {
            RegSetKeyValueW(
                HKEY_CURRENT_USER,
                RUN,
                KEY,
                REG_SZ,
                value.as_ptr().cast(),
                (value.len() * 2) as u32,
            )
        } else {
            RegDeleteKeyValueW(HKEY_CURRENT_USER, RUN, KEY)
        }
    };
    ensure!(rc == 0 || (!enable && rc == 2), "更改启动项失败 ({rc})");
    Ok(())
}
pub fn open(path: &Path) -> Result<()> {
    ensure!(path.exists(), "文件或文件夹已移动");
    let rc = unsafe {
        ShellExecuteW(
            null_mut(),
            w!("open"),
            wide(path).as_ptr(),
            null(),
            null(),
            SW_SHOWNORMAL,
        )
    };
    ensure!(rc as usize > 32, "系统无法打开此文件");
    Ok(())
}
pub fn diagnostic(app: &App) -> Result<String> {
    use std::os::windows::process::CommandExt;
    let (ip, port, udp) = {
        let n = app.network.get_lock();
        (
            n.ip.context("当前没有局域网 IPv4 地址，检查网卡选择或热点连接。")?,
            n.port,
            n.udp,
        )
    };
    let mut report = format!(
        "出站与监听  {ip}:{port}    UDP 53318  {}\n",
        if udp {
            "已监听"
        } else {
            "端口不可用，可手动连接"
        }
    );
    let script = r#"
$ErrorActionPreference='Stop'
[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false)
$idx=(Get-NetIPAddress -IPAddress $env:FD_IP | Select-Object -First 1).InterfaceIndex
$profile=(Get-NetConnectionProfile -InterfaceIndex $idx | Select-Object -First 1).NetworkCategory.ToString()
$mask=switch($profile){'Private'{2} 'Public'{4} 'DomainAuthenticated'{1} default{throw 'Unknown profile'}}
$fw=New-Object -ComObject HNetCfg.FwPolicy2
"网络配置  $profile"
if(!$fw.FirewallEnabled($mask)){'当前配置的防火墙未启用';exit}
$rules=@($fw.Rules | Where-Object {$_.Enabled -and $_.Direction -eq 1 -and ($_.Profiles -band $mask) -and (!$_.ApplicationName -or [Environment]::ExpandEnvironmentVariables($_.ApplicationName) -eq $env:FD_PATH) -and (!$_.ServiceName -or $_.ServiceName -eq '*')})
foreach($pair in @(@(6,[int]$env:FD_PORT,'TCP'),@(17,53318,'UDP'))){
 $allow=$false
 $deny=$false
 foreach($r in $rules){
 if($r.Protocol -notin @($pair[0],256)){continue}
 $matchesPort=!$r.LocalPorts -or $r.LocalPorts -eq '*'
 foreach($v in ($r.LocalPorts -split ',')){
 if($v -match '^(\d+)(?:-(\d+))?$' -and ([int]$Matches[1] -eq $pair[1] -or ($Matches[2] -and [int]$Matches[1] -le $pair[1] -and [int]$Matches[2] -ge $pair[1]))){$matchesPort=$true}
 }
 if($matchesPort){if($r.Action -eq 0){$deny=$true}else{$allow=$true}}
 }
 $status=if($deny){'发现可能阻止入站的规则'}elseif($allow){'发现允许规则，未见明确阻止'}else{'未发现明确放行规则，可能受默认策略限制'}
 "$($pair[2])  $status"
}
"#;
    let path = PathBuf::from(std::env::var_os("SystemRoot").context("Windows 目录不可用")?)
        .join("System32/WindowsPowerShell/v1.0/powershell.exe");
    let out = std::process::Command::new(path)
        .creation_flags(0x08000000)
        .args(["-NonInteractive", "-NoProfile", "-Command", script])
        .env("FD_PATH", std::env::current_exe()?)
        .env("FD_IP", ip.to_string())
        .env("FD_PORT", port.to_string())
        .output()?;
    if out.status.success() {
        report.push_str(&String::from_utf8_lossy(&out.stdout))
    } else {
        report.push_str("网络配置或防火墙规则无法读取，可能权限不足。\n")
    }
    report.push_str("只读检查无法确认双向可达，请用手动连接验证对端。");
    Ok(report)
}
static SHOW: AtomicBool = AtomicBool::new(false);
static EXIT: AtomicBool = AtomicBool::new(false);
const TRAY: u32 = WM_APP + 80;
const WAKE: u32 = WM_APP + 81;
unsafe extern "system" fn handler(hwnd: HWND, msg: u32, wp: WPARAM, lp: LPARAM) -> LRESULT {
    unsafe {
        if msg == WAKE {
            SHOW.store(true, Relaxed);
            return 0;
        }
        if msg == TRAY {
            match lp as u32 {
                WM_LBUTTONUP | NIN_BALLOONUSERCLICK => SHOW.store(true, Relaxed),
                WM_RBUTTONUP => {
                    let m = CreatePopupMenu();
                    let mut p = POINT::default();
                    GetCursorPos(&mut p);
                    AppendMenuW(m, MF_STRING, 1, w!("打开极速互传"));
                    AppendMenuW(m, MF_STRING, 2, w!("退出"));
                    SetForegroundWindow(hwnd);
                    match TrackPopupMenu(
                        m,
                        TPM_RETURNCMD | TPM_RIGHTBUTTON,
                        p.x,
                        p.y,
                        0,
                        hwnd,
                        null(),
                    ) {
                        1 => SHOW.store(true, Relaxed),
                        2 => EXIT.store(true, Relaxed),
                        _ => {}
                    }
                    DestroyMenu(m);
                    PostMessageW(hwnd, WM_NULL, 0, 0);
                }
                _ => {}
            }
            return 0;
        }
        DefWindowProcW(hwnd, msg, wp, lp)
    }
}
pub struct Tray {
    data: NOTIFYICONDATAW,
}
fn copy<const N: usize>(dst: &mut [u16; N], text: &str) {
    dst.fill(0);
    for (a, c) in dst.iter_mut().take(N - 1).zip(text.encode_utf16()) {
        *a = c
    }
}
impl Tray {
    pub fn wake(title: &str) -> bool {
        unsafe {
            let hwnd = FindWindowW(w!("CrossDrop.Tray.v1"), wide(title).as_ptr());
            !hwnd.is_null() && PostMessageW(hwnd, WAKE, 0, 0) != 0
        }
    }
    pub fn new(title: &str) -> Result<Self> {
        unsafe {
            let class = w!("CrossDrop.Tray.v1");
            let module = GetModuleHandleW(null());
            let wc = WNDCLASSW {
                lpfnWndProc: Some(handler),
                hInstance: module,
                lpszClassName: class,
                ..Default::default()
            };
            RegisterClassW(&wc);
            let hwnd = CreateWindowExW(
                0,
                class,
                wide(title).as_ptr(),
                0,
                0,
                0,
                0,
                0,
                null_mut(),
                null_mut(),
                module,
                null(),
            );
            ensure!(!hwnd.is_null(), "托盘窗口创建失败");
            let mut data = NOTIFYICONDATAW {
                cbSize: std::mem::size_of::<NOTIFYICONDATAW>() as u32,
                hWnd: hwnd,
                uID: 1,
                uCallbackMessage: TRAY,
                hIcon: LoadIconW(module, 1usize as _),
                uFlags: NIF_ICON | NIF_TIP | NIF_MESSAGE,
                ..Default::default()
            };
            copy(&mut data.szTip, "极速互传");
            ensure!(Shell_NotifyIconW(NIM_ADD, &data) != 0, "托盘图标不可用");
            Ok(Self { data })
        }
    }
    pub fn poll(&self) -> (bool, bool) {
        (SHOW.swap(false, Relaxed), EXIT.swap(false, Relaxed))
    }
    pub fn notify(&mut self, s: &str) {
        unsafe {
            self.data.uFlags = NIF_INFO;
            copy(&mut self.data.szInfoTitle, "极速互传");
            copy(&mut self.data.szInfo, s);
            self.data.dwInfoFlags = NIIF_INFO | NIIF_NOSOUND | NIIF_RESPECT_QUIET_TIME;
            Shell_NotifyIconW(NIM_MODIFY, &self.data);
        }
    }
}
impl Drop for Tray {
    fn drop(&mut self) {
        unsafe {
            Shell_NotifyIconW(NIM_DELETE, &self.data);
            DestroyWindow(self.data.hWnd);
        }
    }
}
