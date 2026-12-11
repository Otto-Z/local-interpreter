//! Keeping translation on the big cores.
//!
//! Under load MIUI squeezed the app's translation threads onto 2–3 cores and decoding fell to
//! 6–11 tok/s (18–24 normally); pinning them to the performance cores fixed it (Android
//! `CpuTopology.performanceMask`, fluid v2). Threads inherit the affinity of the thread that
//! creates them, so pinning the translation thread before its first generation also pins the
//! llama.cpp compute threads it starts.
//!
//! That alone doesn't hold on the tablet: MIUI rewrites the masks later (li-bench printed "pinned
//! to cpu 3-7" while the thread read back 0-5,7 or 0-7). The app re-pins its OpenMP team before
//! every inference; [`pin_threads_named`] does the same here by name (the compute threads inherit
//! the name of the thread that started them) and counts how often a mask had been changed.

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

/// What [`pin_threads_named`] found and did.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct PinReport {
    /// Threads with the name (the caller and the compute threads it started).
    pub threads: usize,
    /// Of those, how many were allowed cores outside the asked set (someone changed the mask).
    /// A mask that only lacks some of the asked cores doesn't count: the kernel leaves out cores
    /// that are paused (Qualcomm's core_ctl parks idle big cores), so 3-7 can read back as 3,4,7.
    pub drifted: usize,
    /// How many could not be pinned.
    pub failed: usize,
}

/// Pins every thread of this process named `name` to `cpus` (thread names are cut to 15 bytes, as
/// Linux stores them). Nothing happens when `cpus` is empty.
pub fn pin_threads_named(name: &str, cpus: &[usize]) -> PinReport {
    let mut report = PinReport::default();
    if cpus.is_empty() {
        return report;
    }
    let name = &name.as_bytes()[..name.len().min(15)];
    let Ok(dir) = std::fs::read_dir("/proc/self/task") else {
        return report;
    };
    let mut want = cpus.to_vec();
    want.sort_unstable();
    want.dedup();
    for entry in dir.flatten() {
        let Some(tid) = entry
            .file_name()
            .to_str()
            .and_then(|t| t.parse::<i32>().ok())
        else {
            continue;
        };
        let Ok(comm) = std::fs::read(entry.path().join("comm")) else {
            continue;
        };
        if comm.strip_suffix(b"\n").unwrap_or(&comm) != name {
            continue;
        }
        report.threads += 1;
        // The task's own mask from /proc; the syscall's answer leaves out paused cores, so from
        // it only extra cores can be told apart from Qualcomm's core_ctl parking.
        let drifted = match std::fs::read_to_string(entry.path().join("status"))
            .ok()
            .and_then(|st| allowed_list(&st))
        {
            Some(have) => have != want,
            None => thread_cpus(tid).is_some_and(|have| widened(&have, &want)),
        };
        if drifted {
            report.drifted += 1;
        }
        if !pin_thread(tid, &want) {
            report.failed += 1;
        }
    }
    report
}

/// `Cpus_allowed_list` of a `/proc/<pid>/task/<tid>/status`, e.g. `0-4,6-7`.
fn allowed_list(status: &str) -> Option<Vec<usize>> {
    let list = status
        .lines()
        .find_map(|l| l.strip_prefix("Cpus_allowed_list:"))?
        .trim();
    let mut cpus = Vec::new();
    for part in list.split(',').filter(|p| !p.is_empty()) {
        match part.split_once('-') {
            Some((a, b)) => cpus.extend(a.trim().parse::<usize>().ok()?..=b.trim().parse().ok()?),
            None => cpus.push(part.trim().parse().ok()?),
        }
    }
    cpus.sort_unstable();
    cpus.dedup();
    Some(cpus)
}

/// Whether `have` allows a core outside the sorted `want`. Fewer cores is not a change: paused
/// cores are left out of what the kernel reports.
fn widened(have: &[usize], want: &[usize]) -> bool {
    have.iter().any(|c| want.binary_search(c).is_err())
}

/// Cores the calling thread may run on, as the kernel reports them now.
pub fn current_thread_cpus() -> Option<Vec<usize>> {
    thread_cpus(0)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn thread_cpus(tid: i32) -> Option<Vec<usize>> {
    // SAFETY: cpu_set_t is plain data filled in by the kernel.
    unsafe {
        let mut set: libc::cpu_set_t = std::mem::zeroed();
        if libc::sched_getaffinity(tid, std::mem::size_of::<libc::cpu_set_t>(), &mut set) != 0 {
            return None;
        }
        Some(
            (0..libc::CPU_SETSIZE as usize)
                .filter(|&c| libc::CPU_ISSET(c, &set))
                .collect(),
        )
    }
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn thread_cpus(_tid: i32) -> Option<Vec<usize>> {
    None
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn pin_thread(tid: i32, cpus: &[usize]) -> bool {
    // SAFETY: as in `pin`; another thread of this process may be given a mask by its id.
    unsafe {
        let mut set: libc::cpu_set_t = std::mem::zeroed();
        libc::CPU_ZERO(&mut set);
        for &c in cpus {
            if c < libc::CPU_SETSIZE as usize {
                libc::CPU_SET(c, &mut set);
            }
        }
        libc::sched_setaffinity(tid, std::mem::size_of::<libc::cpu_set_t>(), &set) == 0
    }
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn pin_thread(_tid: i32, _cpus: &[usize]) -> bool {
    false
}

/// The lowest "frequency cap / highest frequency" over the CPU clusters (1.0 = not capped).
/// Xiaomi's thermal limit shows up here (→ 0.5–0.6) while Android's thermal status stays 0.
/// The highest frequency is the top of `scaling_available_frequencies` where listed: the 8 Gen 2's
/// prime core reports `cpuinfo_max_freq` 3.19 GHz but normally runs capped at 2.96 GHz, which
/// against `cpuinfo_max_freq` read as 93% on a cool tablet. `None` when it can't be read.
pub fn cpu_cap_ratio() -> Option<f32> {
    let dir = std::fs::read_dir("/sys/devices/system/cpu/cpufreq").ok()?;
    let read = |p: &std::path::Path, f: &str| -> Option<String> {
        std::fs::read_to_string(p.join(f)).ok()
    };
    let num = |s: Option<String>| -> Option<u64> { s?.trim().parse().ok() };
    dir.flatten()
        .filter(|e| e.file_name().to_string_lossy().starts_with("policy"))
        .filter_map(|e| {
            let p = e.path();
            let cap = num(read(&p, "scaling_max_freq"))?;
            let top = read(&p, "scaling_available_frequencies")
                .and_then(|l| {
                    l.split_whitespace()
                        .filter_map(|f| f.parse::<u64>().ok())
                        .max()
                })
                .or_else(|| num(read(&p, "cpuinfo_max_freq")))
                .filter(|&t| t > 0)?;
            Some((cap as f32 / top as f32).min(1.0))
        })
        .min_by(f32::total_cmp)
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

    #[test]
    fn threads_are_found_by_name_and_drift_is_counted() {
        if !cfg!(target_os = "linux") {
            return;
        }
        let all: Vec<usize> = current_thread_cpus().unwrap();
        let one = vec![all[0]];
        let (go, wait) = std::sync::mpsc::channel::<()>();
        let (ready_tx, ready) = std::sync::mpsc::channel::<()>();
        let worker = std::thread::Builder::new()
            .name("li-pin-test-thread-long".into())
            .spawn(move || {
                // The new thread names itself as it starts: only look it up once it runs.
                ready_tx.send(()).unwrap();
                let _ = wait.recv();
                current_thread_cpus()
            })
            .unwrap();
        ready.recv().unwrap();
        // The kernel keeps 15 bytes of the name.
        let r = pin_threads_named("li-pin-test-thread-long", &one);
        assert_eq!(
            r,
            PinReport {
                threads: 1,
                drifted: usize::from(all.len() > 1),
                failed: 0
            }
        );
        let again = pin_threads_named("li-pin-test-thread-long", &one);
        assert_eq!(again.drifted, 0);
        go.send(()).unwrap();
        assert_eq!(worker.join().unwrap(), Some(one));
        assert_eq!(pin_threads_named("li-pin-nobody", &all).threads, 0);
        assert_eq!(
            pin_threads_named("li-pin-test-thread-long", &[]),
            PinReport::default()
        );
    }

    #[test]
    fn reads_the_allowed_list_from_task_status() {
        let st = "Name:\tfluid-translate\nCpus_allowed:\tf8\nCpus_allowed_list:\t3-7\n";
        assert_eq!(allowed_list(st), Some(vec![3, 4, 5, 6, 7]));
        let st = "Cpus_allowed_list:\t0-4,6-7\nMems_allowed:\t1\n";
        assert_eq!(allowed_list(st), Some(vec![0, 1, 2, 3, 4, 6, 7]));
        assert_eq!(allowed_list("Cpus_allowed_list:\t5\n"), Some(vec![5]));
        assert_eq!(allowed_list("Name:\tx\n"), None);
        if cfg!(target_os = "linux") {
            let me = std::fs::read_to_string("/proc/thread-self/status").unwrap();
            assert_eq!(allowed_list(&me), current_thread_cpus());
        }
    }

    #[test]
    fn parked_cores_are_not_a_changed_mask() {
        let want = [3, 4, 5, 6, 7];
        // core_ctl paused cpu5 and cpu6: the read-back is smaller, nobody changed the mask.
        assert!(!widened(&[3, 4, 7], &want));
        assert!(!widened(&want, &want));
        // MIUI moved the thread to little cores.
        assert!(widened(&[0, 1, 2, 3, 4, 7], &want));
    }

    #[test]
    fn cap_ratio_is_a_fraction_when_readable() {
        if let Some(r) = cpu_cap_ratio() {
            assert!(r > 0.0 && r <= 1.01, "{r}");
        }
    }
}
