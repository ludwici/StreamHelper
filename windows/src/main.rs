#![windows_subsystem = "windows"]

use anyhow::{ensure, Result};
mod pairing;
mod trust;
use trust::{Trust, SharedTrust, random_token};
mod image;
use image::{ImageCorrection, ImageSettings};
use pairing::pairing;
use rustls::{ServerConfig, ServerConnection, StreamOwned};
use serde::Serialize;
use std::{
    ffi::c_void, io::{Read, Write}, net::{Ipv4Addr, TcpListener, TcpStream, UdpSocket},
    sync::{Arc, Mutex}, thread, time::{Duration, Instant},
};
use yuv::{yuv420_to_bgr, YuvPlanarImage, YuvRange, YuvStandardMatrix};

extern "C" {
    fn decoder_open(out: *mut *mut c_void, width: u32, height: u32, fps: u32) -> i32;
    fn decoder_frame(d: *mut c_void, data: *const u8, size: u32, planes: *mut u8) -> i32;
    fn decoder_close(d: *mut c_void);
    fn frame_start();
    fn frame_publish(pixels: *const u8, width: u32, height: u32);
    fn frame_clear();
    fn frame_compatibility(enabled: i32);
    #[cfg(test)]
    fn frame_test() -> i32;
    #[cfg(test)]
    fn frame_source_test() -> i32;
}

struct Decoder(*mut c_void, Vec<u8>);
impl Decoder {
    fn new(w: usize, h: usize, rate: u32) -> Result<Self> {
        let mut ptr = std::ptr::null_mut();
        let hr = unsafe { decoder_open(&mut ptr, w as u32, h as u32, rate) };
        ensure!(hr == 0, "Не удалось запустить Media Foundation · 0x{hr:08X}");
        Ok(Self(ptr, vec![0; w*h*3/2]))
    }
    fn decode(&mut self, packet: &[u8]) -> i32 {
        unsafe { decoder_frame(self.0, packet.as_ptr(), packet.len() as u32, self.1.as_mut_ptr()) }
    }
}
impl Drop for Decoder {
    fn drop(&mut self) {
        unsafe { decoder_close(self.0); }
    }
}

#[derive(Default, Serialize, Clone)]
struct Info {
    ips: Vec<String>,
    qr: String,
    message: String,
    mode: Option<i32>,
    fps: u32,
    revision: u32,
    available: u32,
    applying: bool,
    notice: String,
    remembered: bool,
}
#[derive(Default)]
struct Session {
    info: Info,
    change: Option<i32>,
    stop: bool,
    preview: bool,
    pixels: Vec<u8>,
    image: ImageSettings,
}
type Shared = Arc<Mutex<Session>>;

#[tauri::command]
fn status(state: tauri::State<Shared>, trust: tauri::State<SharedTrust>) -> Info {
    let mut info = state.lock().unwrap().info.clone();
    info.remembered = trust.lock().unwrap().remembered();
    info
}
#[tauri::command]
fn forget_phone(state: tauri::State<Shared>, trust: tauri::State<SharedTrust>) -> Result<(), String> {
    if state.lock().unwrap().info.mode.is_some() {
        return Err("Сначала отключи телефон".into());
    }
    trust.lock().unwrap().forget().map_err(|e| e.to_string())
}
#[tauri::command]
fn apply(state: tauri::State<Shared>, mode: i32) {
    let mut s = state.lock().unwrap();
    if s.info.mode.is_some() && (0..36).contains(&mode) && mode_supported(s.info.available, mode) {
        s.change = Some(mode);
        s.info.applying = true;
        s.info.notice.clear();
    }
}
#[tauri::command]
fn set_image(state: tauri::State<Shared>, settings: ImageSettings) {
    state.lock().unwrap().image = settings.clamped();
}
#[tauri::command]
fn set_compatibility(enabled: bool) {
    unsafe { frame_compatibility(i32::from(enabled)); }
}
#[tauri::command]
fn disconnect(state: tauri::State<Shared>) {
    state.lock().unwrap().stop = true;
}
#[tauri::command]
fn preview(state: tauri::State<Shared>, enabled: bool) -> tauri::ipc::Response {
    let mut s = state.lock().unwrap();
    s.preview = enabled;
    if !enabled {
        s.pixels.clear();
    }
    tauri::ipc::Response::new(std::mem::take(&mut s.pixels))
}

fn sizes(mode: i32) -> Result<(usize, usize)> {
    ensure!((0..36).contains(&mode), "Неизвестный режим");
    Ok([(640, 480), (1280, 720), (1920, 1080)][mode as usize % 18 / 6])
}

fn mode_supported(mask: u32, mode: i32) -> bool {
    (0..36).contains(&mode) && mask & (1 << (mode % 18)) != 0
}

fn rotate_plane(src: &[u8], dst: &mut [u8], w: usize, h: usize, rotation: i32) {
    for y0 in (0..h).step_by(16) {
        for x0 in (0..w).step_by(16) {
            for y in y0..(y0 + 16).min(h) {
                for x in x0..(x0 + 16).min(w) {
                    let offset = match rotation {
                        90 => x*h + h-1-y,
                        270 => (w-1-x)*h + y,
                        180 => (h-1-y)*w + w-1-x,
                        _ => y*w+x,
                    };
                    dst[offset] = src[y*w+x];
                }
            }
        }
    }
}

fn rotate_i420(src: &[u8], dst: &mut [u8], w: usize, h: usize, rotation: i32) {
    let luma = w*h;
    let chroma = luma/4;
    rotate_plane(&src[..luma], &mut dst[..luma], w, h, rotation);
    rotate_plane(&src[luma..luma+chroma], &mut dst[luma..luma+chroma], w/2, h/2, rotation);
    rotate_plane(&src[luma+chroma..], &mut dst[luma+chroma..], w/2, h/2, rotation);
}

fn downsample_plane(src: &[u8], dst: &mut [u8], w: usize, h: usize) {
    for y in 0..h/2 {
        for x in 0..w/2 {
            let a = y*2*w + x*2;
            dst[y*(w/2)+x] = ((src[a] as u16 + src[a+1] as u16
                + src[a+w] as u16 + src[a+w+1] as u16 + 2)/4) as u8;
        }
    }
}

fn preview_frame(p: &mut Vec<u8>, planes: &[u8], w: usize, h: usize,
                 small: &mut Vec<u8>, bgr: &mut Vec<u8>) -> Result<()> {
    let (w, h, planes) = if w.max(h) > 960 {
        let area = w*h;
        small.resize(area*3/8, 0);
        let (y, uv) = small.split_at_mut(area/4);
        let (u, v) = uv.split_at_mut(area/16);
        downsample_plane(&planes[..area], y, w, h);
        downsample_plane(&planes[area..area*5/4], u, w/2, h/2);
        downsample_plane(&planes[area*5/4..], v, w/2, h/2);
        (w/2, h/2, small.as_slice())
    } else {
        (w, h, planes)
    };
    let (y, uv) = planes.split_at(w*h);
    let (u, v) = uv.split_at(w*h/4);
    let planar = YuvPlanarImage {
        y_plane: y, y_stride: w as u32,
        u_plane: u, u_stride: (w/2) as u32,
        v_plane: v, v_stride: (w/2) as u32,
        width: w as u32, height: h as u32,
    };
    bgr.resize(w*h*3, 0);
    yuv420_to_bgr(&planar, bgr, w as u32 * 3, YuvRange::Limited, YuvStandardMatrix::Bt709)?;
    p.clear();
    jpeg_encoder::Encoder::new(p, 80).encode(bgr, w as u16, h as u16, jpeg_encoder::ColorType::Bgr)?;
    Ok(())
}

fn receive(stream: TcpStream, config: Arc<ServerConfig>, pin: &str, state: &Shared, trust: &SharedTrust) -> Result<()> {
    stream.set_nodelay(true)?;
    stream.set_read_timeout(Some(Duration::from_secs(6)))?;
    stream.set_write_timeout(Some(Duration::from_secs(3)))?;
    let mut tls = StreamOwned::new(ServerConnection::new(config)?, stream);
    let mut auth = [0u8; 33];
    tls.read_exact(&mut auth)?;
    let token = {
        let mut trust = trust.lock().unwrap();
        match auth[0] {
            b'P' if &auth[1..] == pin.as_bytes() => Some(trust.pair()?),
            b'R' if trust.authenticate(&auth[1..]) => None,
            _ => {
                tls.write_all(&[0])?;
                tls.flush()?;
                anyhow::bail!("Телефон не доверен. Отсканируй QR-код");
            }
        }
    };
    tls.write_all(&[1])?;
    if let Some(token) = token {
        tls.write_all(token.as_bytes())?;
    }
    tls.flush()?;
    {
        let mut s = state.lock().unwrap();
        s.info.qr.clear();
        s.info.message = "Запуск камеры…".into();
    }
    tls.sock.set_read_timeout(Some(Duration::from_secs(20)))?;
    let result = video(&mut tls, state);
    unsafe { frame_clear(); }
    if let Err(error) = &result {
        let text = error.to_string();
        if text.len() <= 2048 {
            let mut message = (-1_i32).to_be_bytes().to_vec();
            message.extend_from_slice(&(text.len() as u16).to_be_bytes());
            message.extend_from_slice(text.as_bytes());
            let _ = tls.write_all(&message);
            tls.conn.send_close_notify();
            let _ = tls.flush();
        }
    }
    result
}

fn video(tls: &mut StreamOwned<ServerConnection, TcpStream>, state: &Shared) -> Result<()> {
    let mut failures = 0;
    let mut waiting = true;
    let mut confirmed = false;
    let mut active = None;
    let mut dims = (0, 0);
    let mut rate = 0;
    let mut sensor_rotation = 90;
    let mut output_dims = (0, 0);
    let mut rotation = 0;
    let mut rotated = Vec::new();
    let mut correction = ImageCorrection::default();
    let mut bgr = Vec::new();
    let mut small = Vec::new();
    let mut preview_jpeg = Vec::new();
    let mut packet = Vec::new();
    let mut frames = 0;
    let mut mark = Instant::now();
    let mut last = mark;
    loop {
        let mut header = [0; 4];
        tls.read_exact(&mut header)?;
        let length = i32::from_be_bytes(header);
        if (-102..=-100).contains(&length) {
            let mut data = [0; 4];
            tls.read_exact(&mut data)?;
            let value = i32::from_be_bytes(data);
            let mut s = state.lock().unwrap();
            match length {
                -100 => {
                    ensure!((0..(1<<18)).contains(&value), "Ошибка списка режимов");
                    s.info.available = value as u32;
                }
                -101 => {
                    ensure!([0,90,180,270].contains(&value), "Ошибка ориентации");
                    sensor_rotation = value;
                }
                -102 => {
                    s.info.notice = if value >= 0 && value < 36 {
                        format!("Режим {} FPS недоступен. Использован доступный режим.", [15,30,60][value as usize / 2 % 3])
                    } else { String::new() };
                }
                _ => unreachable!(),
            }
            continue;
        }
        if length < 0 {
            ensure!(length >= -36, "Ошибка режима");
            let mode = -1 - length;
            let (w, h) = sizes(mode)?;
            let requested_rate = [15, 30, 60][mode as usize / 2 % 3];
            // Rotate before publishing to the system camera.
            rotation = if mode >= 18 { if sensor_rotation == 270 { 270 } else { 90 } } else { 0 };
            let (ow, oh) = if rotation == 90 || rotation == 270 { (h,w) } else { (w,h) };
            rotated.resize(if rotation == 0 { 0 } else { w*h*3/2 }, 0);
            rate = requested_rate;
            active = Some(Decoder::new(w, h, rate)?);
            output_dims = (ow, oh);
            dims = (w,h);
            let mut s = state.lock().unwrap();
            s.info.applying = false;
            if s.info.available == 0 {
                s.info.available = (1 << 18) - 1;
            }
            waiting = true;
            confirmed = false;
            failures = 0;
            s.info.mode = Some(mode);
            s.info.revision += 1;
            s.info.fps = 0;
            frames = 0;
            mark = Instant::now();
            s.info.message = "Ожидаю первый кадр".into();
            s.pixels.clear();
            continue;
        }
        ensure!((1..=4194304).contains(&length), "Ошибка размера кадра");
        packet.resize(length as usize, 0);
        tls.read_exact(&mut packet)?;
        {
            let mut s = state.lock().unwrap();
            ensure!(!s.stop, "Отключено");
            if let Some(mode) = s.change.take() {
                drop(s);
                tls.write_all(&mode.to_be_bytes())?;
                tls.flush()?;
            }
        }
        let decoder = active.as_mut().ok_or_else(|| anyhow::anyhow!("Нет параметров"))?;
        let (w, h) = dims;
        if waiting && !packet.windows(4).any(|p| p[..3] == [0,0,1] && p[3] & 31 == 5) {
            if mark.elapsed() > Duration::from_secs(8) {
                anyhow::bail!("Камера не передала ключевой кадр H.264");
            }
            continue;
        }
        waiting = false;
        let hr = decoder.decode(&packet);
        if hr < 0 {
            failures += 1;
            ensure!(failures <= 3, "Ошибка H.264 Media Foundation · 0x{hr:08X}");
            *decoder = Decoder::new(w, h, rate)?;
            waiting = true;
            mark = Instant::now();
            tls.write_all(&(-2_i32).to_be_bytes())?;
            tls.flush()?;
            continue;
        }
        if hr != 0 {
            ensure!(mark.elapsed() < Duration::from_secs(8), "Нет изображения от декодера");
            continue;
        }
        failures = 0;
        if !confirmed {
            tls.write_all(&(-3_i32).to_be_bytes())?;
            tls.flush()?;
            confirmed = true;
        }
        frames += 1;
        let mut s = state.lock().unwrap();
        if mark.elapsed() >= Duration::from_secs(1) {
            s.info.fps = (frames as f64 / mark.elapsed().as_secs_f64()).round() as u32;
            s.info.message = "Камера активна".into();
            frames = 0;
            mark = Instant::now();
        }
        let draw = s.preview && s.pixels.is_empty() && last.elapsed() >= Duration::from_millis(90);
        correction.update(s.image);
        drop(s);
        let planes = if rotation == 0 {
            &mut decoder.1
        } else {
            rotate_i420(&decoder.1, &mut rotated, w, h, rotation);
            &mut rotated
        };
        let (w,h) = output_dims;
        correction.apply(planes,w,h);
        unsafe { frame_publish(planes.as_ptr(), w as u32, h as u32); }
        if !draw {
            continue;
        }
        if preview_frame(&mut preview_jpeg, planes, w, h, &mut small, &mut bgr).is_ok() {
            let mut s = state.lock().unwrap();
            if s.preview {
                last = Instant::now();
                std::mem::swap(&mut s.pixels, &mut preview_jpeg);
            }
        }

    }
}

fn discover(hash: String) {
    let Ok(socket) = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 48722)) else { return };
    let request = format!("SH4?{hash}");
    let reply = format!("SH4!{hash}");
    let mut bytes = [0; 128];
    while let Ok((n, remote)) = socket.recv_from(&mut bytes) {
        if &bytes[..n] != request.as_bytes() { continue; }
        let std::net::IpAddr::V4(ip) = remote.ip() else { continue };
        if !ip.is_private() { continue; }
        let Ok(interfaces) = if_addrs::get_if_addrs() else { continue };
        if interfaces.iter().any(|i| match &i.addr {
            if_addrs::IfAddr::V4(a) => a.ip.is_private() &&
                (u32::from(a.ip)^u32::from(ip)) & u32::from(a.netmask) == 0,
            _ => false,
        }) {
            let _ = socket.send_to(reply.as_bytes(), remote);
        }
    }
}

fn local_addresses() -> Result<Vec<String>> {
    let mut ips: Vec<String> = if_addrs::get_if_addrs()?.iter().filter_map(|i| match i.ip() {
        std::net::IpAddr::V4(ip) if ip.is_private() => Some(ip.to_string()),
        _ => None,
    }).collect();
    ips.sort();
    ips.dedup();
    ips.truncate(16);
    Ok(ips)
}

fn serve(state: &Shared, trust: &SharedTrust, config: Arc<ServerConfig>, hash: String) -> Result<()> {
    let socket = TcpListener::bind((Ipv4Addr::UNSPECIFIED, 48721))?;
    socket.set_nonblocking(true)?;
    let discovery_hash = hash.clone();
    thread::spawn(move || discover(discovery_hash));
    let mut message = "Ожидаю телефон".to_string();
    loop {
        let pin = random_token();
        let mut ips = local_addresses()?;
        {
            let mut s = state.lock().unwrap();
            let image = s.image;
            *s = Session::default();
            s.image = image;
            s.info.qr = pairing(&ips, &hash, &pin)?;
            s.info.ips = ips.clone();
            s.info.message = message;
        }
        let mut checked = Instant::now();
        let (stream, remote) = loop {
            match socket.accept() {
                Ok(connection) => break connection,
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    if checked.elapsed() >= Duration::from_secs(2) {
                        checked = Instant::now();
                        if let Ok(current) = local_addresses() {
                            if current != ips {
                                let mut s = state.lock().unwrap();
                                s.info.qr = pairing(&current, &hash, &pin)?;
                                s.info.ips = current.clone();
                                ips = current;
                            }
                        }
                    }
                    thread::sleep(Duration::from_millis(100));
                }
                Err(e) => return Err(e.into()),
            }
        };
        stream.set_nonblocking(false)?;
        let local = stream.local_addr()?.ip();
        let interfaces = if_addrs::get_if_addrs()?;
        let lan = interfaces.iter().any(|i| match (&i.addr, remote.ip()) {
            (if_addrs::IfAddr::V4(a), std::net::IpAddr::V4(b)) =>
                i.ip() == local && b.is_private() && (u32::from(a.ip) ^ u32::from(b)) & u32::from(a.netmask) == 0,
            _ => false,
        });
        message = "Ожидаю телефон".into();
        if lan {
            if let Err(error) = receive(stream, config.clone(), &pin, state, trust) {
                message = format!("Соединение закрыто · {error}");
            }
        }
    }
}

fn main() {
    unsafe { frame_start(); }
    let _ = rustls::crypto::ring::default_provider().install_default();
    let state = Shared::default();
    tauri::Builder::default().manage(state)
        .setup(|app| {
            use tauri::Manager;
            let dir = app.path().app_local_data_dir()?;
            let (config, hash) = trust::identity(&dir)?;
            let trust = Arc::new(Mutex::new(Trust::open(&dir)?));
            app.manage(trust.clone());
            let worker = app.state::<Shared>().inner().clone();
            thread::spawn(move || {
                if let Err(e) = serve(&worker, &trust, config, hash) {
                    worker.lock().unwrap().info.message = e.to_string();
                }
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![status, apply, set_image, set_compatibility, disconnect, preview, forget_phone])
        .run(tauri::generate_context!()).expect("StreamHelper");
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustls::{ClientConfig, ClientConnection, RootCertStore};

    #[test]
    fn broker_video_formats() {
        assert_eq!(unsafe { frame_test() }, 0);
        let hr = unsafe { frame_source_test() };
        assert_eq!(hr, 0, "virtual camera source error 0x{hr:08X}");
    }

    #[test]
    fn generates_pairing_matrix() {
        let qr = pairing(&["192.168.1.2".into(), "10.0.0.1".into()], &"A".repeat(64), &"B".repeat(32)).unwrap();
        let side = (qr.len() as f64).sqrt() as usize;
        assert_eq!(side * side, qr.len());
        assert!(qr.starts_with("1111111"));
    }

    #[test]
    fn decode_hd() -> Result<()> {
        for (w, h, data) in [
            (1280, 720, include_bytes!("1280x720.h264").as_slice()),
            (1920, 1080, include_bytes!("1920x1080.h264").as_slice()),
        ] {
            let mut decoder = Decoder::new(w, h, 30)?;
            for _ in 0..6 {
                let hr = decoder.decode(data);
                assert!(hr >= 0, "{w}x{h} MF error 0x{hr:08X}");
                if hr == 0 {
                    break;
                }
            }
            assert!(decoder.1[0] > 40 && decoder.1[w*h*5/4] > 190, "missing red frame at {w}x{h}");
        }
        Ok(())
    }

    #[test]
    fn portrait_pixels_and_modes() {
        let src = [1,2,3,4,5,6];
        let mut dst = [0; 6];
        rotate_plane(&src, &mut dst, 3, 2, 90);
        assert_eq!(dst, [4,1,5,2,6,3]);
        rotate_plane(&src, &mut dst, 3, 2, 270);
        assert_eq!(dst, [3,6,2,5,1,4]);
        assert!(mode_supported(1<<8, 26));
        assert!(!mode_supported(1<<8, 28));
    }

    #[test]
    fn modes_match_android() {
        for mode in 0..36 {
            assert_eq!(sizes(mode).unwrap(), [(640,480),(1280,720),(1920,1080)][mode as usize % 18 / 6]);
        }
        assert!(sizes(36).is_err() && sizes(-1).is_err());
    }

    #[test]
    fn hd_preview_is_small() -> Result<()> {
        let (w, h) = (1920, 1080);
        let mut planes = vec![128; w*h*3/2];
        planes[..w*h].fill(80);
        let mut jpeg = Vec::new();
        preview_frame(&mut jpeg, &planes, w, h, &mut Vec::new(), &mut Vec::new())?;
        let mut decoder = jpeg_decoder::Decoder::new(jpeg.as_slice());
        let _ = decoder.decode()?;
        let info = decoder.info().unwrap();
        assert_eq!((info.width, info.height), (960, 540));
        assert!(jpeg.len() < 960*540);
        Ok(())
    }

    #[test]
    fn loopback_camera() -> Result<()> {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let cert = rcgen::generate_simple_self_signed(vec!["streamhelper.local".into()])?;
        let key = rustls::pki_types::PrivatePkcs8KeyDer::from(cert.key_pair.serialize_der());
        let mut roots = RootCertStore::empty();
        roots.add(cert.cert.der().clone())?;
        let server = Arc::new(ServerConfig::builder().with_no_client_auth()
            .with_single_cert(vec![cert.cert.der().clone()], key.into())?);
        let client = Arc::new(ClientConfig::builder().with_root_certificates(roots).with_no_client_auth());
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
        let address = listener.local_addr()?;
        let state = Shared::default();
        state.lock().unwrap().preview = true;
        let shared = state.clone();
        let dir = std::env::temp_dir().join(format!("streamhelper-loopback-{}", random_token()));
        let trust = Arc::new(Mutex::new(Trust::open(&dir)?));
        let worker_trust = trust.clone();
        let worker_server = server.clone();
        let task = thread::spawn(move || {
            let (tcp, _) = listener.accept().unwrap();
            receive(tcp, worker_server, "13579001234567890123456789012345", &shared, &worker_trust)
        });
        let tcp = TcpStream::connect(address)?;
        tcp.set_read_timeout(Some(Duration::from_secs(6)))?;
        let mut tls = StreamOwned::new(ClientConnection::new(client.clone(), "streamhelper.local".try_into()?)?, tcp);
        tls.write_all(b"P13579001234567890123456789012345")?;
        let mut ok = [0];
        tls.read_exact(&mut ok)?;
        assert_eq!(ok, [1]);
        let mut token = [0u8;32];
        tls.read_exact(&mut token)?;
        assert!(trust.lock().unwrap().authenticate(&token));
        for value in [-100_i32, 1<<2 | 1<<8, -101, 90, -102, -1, -21] {
            tls.write_all(&value.to_be_bytes())?;
        }
        let frame = include_bytes!("red.h264");
        for _ in 0..4 {
            thread::sleep(Duration::from_millis(100));
            tls.write_all(&(frame.len() as i32).to_be_bytes())?;
            tls.write_all(frame)?;
            tls.flush()?;
        }
        let mut ack = [0; 4];
        tls.read_exact(&mut ack)?;
        assert_eq!(i32::from_be_bytes(ack), -3);
        state.lock().unwrap().change = Some(8);
        tls.write_all(&(frame.len() as i32).to_be_bytes())?;
        tls.write_all(frame)?;
        let mut command = [0; 4];
        tls.read_exact(&mut command)?;
        assert_eq!(i32::from_be_bytes(command), 8);
        drop(tls);
        assert!(task.join().unwrap().is_err());
        let s = state.lock().unwrap();
        assert_eq!(s.info.mode, Some(20));
        assert_eq!(s.info.available, 1<<2 | 1<<8);
        let mut jpeg = jpeg_decoder::Decoder::new(s.pixels.as_slice());
        let rgb = jpeg.decode()?;
        let info = jpeg.info().unwrap();
        assert_eq!((info.width, info.height), (480, 640));
        assert!(s.pixels.len() < 640*480);
        assert!(rgb[0] > 210 && rgb[2] < 40);
        drop(s);

        // Start another connection with a different QR PIN and the persisted phone token.
        let restored = Arc::new(Mutex::new(Trust::open(&dir)?));
        for (credential, expected) in [(token,1u8), ([b'0';32],0u8)] {
            let listener = TcpListener::bind((Ipv4Addr::LOCALHOST,0))?;
            let address = listener.local_addr()?;
            let shared = state.clone();
            let worker_trust = restored.clone();
            let worker_server = server.clone();
            let task = thread::spawn(move || {
                let (tcp, _) = listener.accept().unwrap();
                receive(tcp, worker_server, "99999999999999999999999999999999", &shared, &worker_trust)
            });
            let tcp = TcpStream::connect(address)?;
            tcp.set_read_timeout(Some(Duration::from_secs(6)))?;
            let mut tls = StreamOwned::new(ClientConnection::new(client.clone(), "streamhelper.local".try_into()?)?, tcp);
            tls.write_all(b"R")?;
            tls.write_all(&credential)?;
            tls.flush()?;
            let mut ack = [0];
            tls.read_exact(&mut ack)?;
            assert_eq!(ack,[expected]);
            drop(tls);
            assert!(task.join().unwrap().is_err());
        }
        std::fs::remove_dir_all(dir)?;
        Ok(())
    }
}
