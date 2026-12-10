//! Keeping translation on the big cores.
//!
//! Under load MIUI squeezed the app's translation threads onto 2–3 cores and decoding fell to
//! 6–11 tok/s (18–24 normally); pinning them to the performance cores fixed it (Android
//! `CpuTopology.performanceMask`, fluid v2). Threads inherit the affinity of the thread that
//! creates them, so pinning the translation thread before its first generation also pins the
//! llama.cpp compute threads it starts.

/// Performance cores (big + prime) by `cpu_capacity`, the same rule as the app: every core with at
/// least 60% of the largest capacity. Empty when the topology can't be read or all cores are alike
/// (pinning would then change nothing).
pub fn performance_cpus() -> Vec<usize> {
    let mut capacity = Vec::new();
    for cpu in 0..64 {
        let dir = format!("/sys/devices/system/cpu/cpu{cpu}");
        if !std::path::Path::new(&dir).is_dir() {
            break;
        }
        match std::fs::read_to_string(format!("{dir}/cpu_capacity"))
            .ok()
            .and_then(|s| s.trim().parse::<u64>().ok())
        {
            Some(c) => capacity.push(c),
            None => return Vec::new(),
        }
    }
    select_performance(&capacity)
}

pub(crate) fn select_performance(capacity: &[u64]) -> Vec<usize> {
    let Some(&max) = capacity.iter().max() else {
        return Vec::new();
    };
    let big: Vec<usize> = capacity
        .iter()
        .enumerate()
        .filter(|(_, &c)| c as f64 >= max as f64 * 0.6)
        .map(|(i, _)| i)
        .collect();
    if big.len() == capacity.len() {
        Vec::new()
    } else {
        big
    }
}

/// Restricts the calling thread to `cpus`. Returns false if that isn't supported or failed.
pub fn pin_current_thread(cpus: &[usize]) -> bool {
    if cpus.is_empty() {
        return false;
    }
    pin(cpus)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn pin(cpus: &[usize]) -> bool {
    // SAFETY: cpu_set_t is plain data; sched_setaffinity(0, ..) only affects the calling thread.
    unsafe {
        let mut set: libc::cpu_set_t = std::mem::zeroed();
        libc::CPU_ZERO(&mut set);
        for &c in cpus {
            if c < libc::CPU_SETSIZE as usize {
                libc::CPU_SET(c, &mut set);
            }
        }
        libc::sched_setaffinity(0, std::mem::size_of::<libc::cpu_set_t>(), &set) == 0
    }
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn pin(_cpus: &[usize]) -> bool {
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapdragon_8_gen_2_picks_cpu3_to_7() {
        // 3 little + 4 big + 1 prime cores (illustrative capacities); the app gets 0xF8 there.
        let caps = [325, 325, 325, 829, 829, 829, 829, 1024];
        assert_eq!(select_performance(&caps), vec![3, 4, 5, 6, 7]);
    }

    #[test]
    fn uniform_or_unknown_topology_pins_nothing() {
        assert!(select_performance(&[1024, 1024, 1024, 1024]).is_empty());
        assert!(select_performance(&[]).is_empty());
    }

    #[test]
    fn pinning_to_every_allowed_cpu_succeeds_on_linux() {
        if cfg!(target_os = "linux") {
            let all: Vec<usize> =
                (0..std::thread::available_parallelism().unwrap().get()).collect();
            let ok = std::thread::spawn(move || pin_current_thread(&all))
                .join()
                .unwrap();
            assert!(ok);
        }
        assert!(!pin_current_thread(&[]));
    }
}
