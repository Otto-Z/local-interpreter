//! Live interpretation sessions on the local engines (sherpa-onnx recognition through
//! `core-asr`, llama.cpp translation through `core-llama`), built from the pure-logic pieces in
//! `core-live`. The same session runs in the `li-bench fluid` benchmark and, through `core-ffi`,
//! in the apps, so what the benchmark measures is what the listener sees.

mod cpu;
mod fluid;
pub mod splitter;

pub use cpu::{
    cpu_cap_ratio, current_thread_cpus, performance_cpus, pin_current_thread, pin_threads_named,
    PinReport,
};
pub use fluid::{
    guess_lang, CutReason, Draft, FinalTranslation, FluidEngines, FluidEvent, FluidOptions,
    FluidSession, FluidSink, FluidSummary, FLUID_MAX_TOKENS, SAMPLE_RATE, TRANSLATE_THREAD,
};
