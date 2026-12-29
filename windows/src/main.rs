#![windows_subsystem = "windows"]

use anyhow::{ensure, Result};
mod pairing;
use pairing::pairing;
use rand::Rng;
use rustls::{ServerConfig, ServerConnection, StreamOwned};
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::{
    ffi::c_void, io::{Read, Write}, net::{Ipv4Addr, TcpListener, TcpStream},
    sync::{Arc, Mutex}, thread, time::{Duration, Instant},
};
use yuv::{yuv420_to_bgr, YuvPlanarImage, YuvRange, YuvStandardMatrix};

#[link(name = "softcam")]
extern "C" {
    fn scCreateCamera(width: i32, height: i32, rate: f32) -> *mut c_void;
    fn scIsConnected(camera: *mut c_void) -> bool;
    fn scSendFrame(camera: *mut c_void, data: *const u8);
    fn scDeleteCamera(camera: *mut c_void);
}

extern "C" {
    fn decoder_open(out: *mut *mut c_void, width: u32, height: u32, fps: u32) -> i32;
    fn decoder_frame(d: *mut c_void, data: *const u8, size: u32, planes: *mut u8) -> i32;
    fn decoder_close(d: *mut c_void);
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

struct Camera(*mut c_void, Vec<u8>);
impl Drop for Camera {
    fn drop(&mut self) {
        self.1.fill(0);
        unsafe {
            scSendFrame(self.0, self.1.as_ptr());
            scDeleteCamera(self.0);
        }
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
}
#[derive(Default)]
struct Session {
    info: Info,
    change: Option<i32>,
    stop: bool,
    preview: bool,
    pixels: Vec<u8>,
}
type Shared = Arc<Mutex<Session>>;

#[tauri::command]
fn status(state: tauri::State<Shared>) -> Info {
    state.lock().unwrap().info.clone()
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

fn preview_frame(p: &mut Vec<u8>, bgr: &[u8], w: usize, h: usize) {
    let step = w.max(h).div_ceil(960);
    let pw = w.div_ceil(step);
    let ph = h.div_ceil(step);
    p.reserve(8 + pw * ph * 4);
    p.extend_from_slice(&(pw as u32).to_le_bytes());
    p.extend_from_slice(&(ph as u32).to_le_bytes());
    for row in bgr.chunks_exact(w*3).step_by(step) {
        for pixel in row.chunks_exact(3).step_by(step) {
            p.extend_from_slice(&[pixel[2], pixel[1], pixel[0], 255]);
        }
    }
}

fn receive(stream: TcpStream, config: Arc<ServerConfig>, pin: &str, state: &Shared) -> Result<()> {
    stream.set_nodelay(true)?;
    stream.set_read_timeout(Some(Duration::from_secs(6)))?;
    stream.set_write_timeout(Some(Duration::from_secs(3)))?;
    let mut tls = StreamOwned::new(ServerConnection::new(config)?, stream);
    let mut auth = [0u8; 32];
    tls.read_exact(&mut auth)?;
    if auth != pin.as_bytes() {
        tls.write_all(&[0])?;
        tls.flush()?;
        anyhow::bail!("Код устарел. Отсканируй новый QR-код");
    }
    tls.write_all(&[1])?;
    tls.flush()?;
    {
        let mut s = state.lock().unwrap();
        s.info.qr.clear();
        s.info.message = "Запуск камеры…".into();
    }
    tls.sock.set_read_timeout(Some(Duration::from_secs(20)))?;
    let result = video(&mut tls, state);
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
            // A portrait stream rotates the landscape sensor image before DirectShow.
            rotation = if mode >= 18 { if sensor_rotation == 270 { 270 } else { 90 } } else { 0 };
            let (ow, oh) = if rotation == 90 || rotation == 270 { (h,w) } else { (w,h) };
            rotated.resize(if rotation == 0 { 0 } else { w*h*3/2 }, 0);
            if output_dims != (ow, oh) || rate != requested_rate {
                rate = requested_rate;
                drop(active.take());
                let handle = unsafe { scCreateCamera(ow as i32, oh as i32, rate as f32) };
                ensure!(!handle.is_null(), "Виртуальная камера занята");
                active = Some((Camera(handle, vec![0; ow*oh*3]), Decoder::new(w, h, rate)?));
                output_dims = (ow, oh);
            } else if let Some((_, decoder)) = &mut active {
                *decoder = Decoder::new(w, h, rate)?;
            }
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
        let (cam, decoder) = active.as_mut().ok_or_else(|| anyhow::anyhow!("Нет параметров"))?;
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
        drop(s);
        let consumer = unsafe { scIsConnected(cam.0) };
        if !consumer && !draw {
            continue;
        }
        let planes = if rotation == 0 {
            &decoder.1
        } else {
            rotate_i420(&decoder.1, &mut rotated, w, h, rotation);
            &rotated
        };
        let (w,h) = output_dims;
        let (y, chroma) = planes.split_at(w*h);
        let (u,v) = chroma.split_at(w*h/4);
        let planar = YuvPlanarImage {
            y_plane: y, y_stride: w as u32,
            u_plane: u, u_stride: (w/2) as u32,
            v_plane: v, v_stride: (w/2) as u32,
            width: w as u32, height: h as u32,
        };
        yuv420_to_bgr(&planar, &mut cam.1, w as u32 * 3, YuvRange::Limited, YuvStandardMatrix::Bt709)?;
        if consumer || draw {
            unsafe { scSendFrame(cam.0, cam.1.as_ptr()); }
        }
        let mut s = state.lock().unwrap();
        if draw && s.preview {
            last = Instant::now();
            preview_frame(&mut s.pixels, &cam.1, w, h);
        }
    }
}

fn serve(state: &Shared) -> Result<()> {
    let cert = rcgen::generate_simple_self_signed(vec!["streamhelper.local".into()])?;
    let hash = format!("{:X}", Sha256::digest(cert.cert.der().as_ref()));
    let key = rustls::pki_types::PrivatePkcs8KeyDer::from(cert.key_pair.serialize_der());
    let config = Arc::new(ServerConfig::builder().with_no_client_auth()
        .with_single_cert(vec![cert.cert.der().clone()], key.into())?);
    let socket = TcpListener::bind((Ipv4Addr::UNSPECIFIED, 48721))?;
    let mut message = "Ожидаю телефон".to_string();
    loop {
        let pin = format!("{:032X}", rand::thread_rng().gen::<u128>());
        let interfaces = if_addrs::get_if_addrs()?;
        {
            let mut s = state.lock().unwrap();
            *s = Session::default();
            s.info.ips = interfaces.iter().filter_map(|i| match i.ip() {
                std::net::IpAddr::V4(ip) if ip.is_private() => Some(ip.to_string()),
                _ => None,
            }).collect();
            s.info.ips.truncate(16);
            s.info.qr = pairing(&s.info.ips, &hash, &pin)?;
            s.info.message = message;
        }
        let (stream, remote) = socket.accept()?;
        let local = stream.local_addr()?.ip();
        let lan = interfaces.iter().any(|i| match (&i.addr, remote.ip()) {
            (if_addrs::IfAddr::V4(a), std::net::IpAddr::V4(b)) =>
                i.ip() == local && b.is_private() && (u32::from(a.ip) ^ u32::from(b)) & u32::from(a.netmask) == 0,
            _ => false,
        });
        message = "Ожидаю телефон".into();
        if lan {
            if let Err(error) = receive(stream, config.clone(), &pin, state) {
                message = format!("Соединение закрыто · {error}");
            }
        }
    }
}

fn main() {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let state = Shared::default();
    let worker = state.clone();
    thread::spawn(move || {
        if let Err(e) = serve(&worker) {
            worker.lock().unwrap().info.message = e.to_string();
        }
    });
    tauri::Builder::default().manage(state)
        .invoke_handler(tauri::generate_handler![status, apply, disconnect, preview])
        .run(tauri::generate_context!()).expect("StreamHelper");
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustls::{ClientConfig, ClientConnection, RootCertStore};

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
    fn loopback_camera() -> Result<()> {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let cert = rcgen::generate_simple_self_signed(vec!["streamhelper.local".into()])?;
        let key = rustls::pki_types::PrivatePkcs8KeyDer::from(cert.key_pair.serialize_der());
        let mut roots = RootCertStore::empty();
        roots.add(cert.cert.der().clone())?;
        let server = ServerConfig::builder().with_no_client_auth()
            .with_single_cert(vec![cert.cert.der().clone()], key.into())?;
        let client = ClientConfig::builder().with_root_certificates(roots).with_no_client_auth();
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
        let address = listener.local_addr()?;
        let state = Shared::default();
        state.lock().unwrap().preview = true;
        let shared = state.clone();
        let task = thread::spawn(move || {
            let (tcp, _) = listener.accept().unwrap();
            receive(tcp, Arc::new(server), "13579001234567890123456789012345", &shared)
        });
        let tcp = TcpStream::connect(address)?;
        tcp.set_read_timeout(Some(Duration::from_secs(6)))?;
        let mut tls = StreamOwned::new(ClientConnection::new(Arc::new(client), "streamhelper.local".try_into()?)?, tcp);
        tls.write_all(b"13579001234567890123456789012345")?;
        let mut ok = [0];
        tls.read_exact(&mut ok)?;
        assert_eq!(ok, [1]);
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
        assert_eq!(u32::from_le_bytes(s.pixels[..4].try_into().unwrap()), 480);
        assert_eq!(u32::from_le_bytes(s.pixels[4..8].try_into().unwrap()), 640);
        assert_eq!(s.pixels.len(), 8+640*480*4);
        assert!(s.pixels[8] > 210 && s.pixels[10] < 40);
        Ok(())
    }
}
