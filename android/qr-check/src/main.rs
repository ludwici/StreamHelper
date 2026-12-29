#[path = "../../../windows/src/pairing.rs"]
mod pairing;

fn main() {
    let ips = ["192.168.1.2".into(), "10.0.0.1".into()];
    let bits = pairing::pairing(&ips, &"A".repeat(64), &"B".repeat(32)).unwrap();
    println!("{bits}");
}
