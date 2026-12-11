//! Building blocks of the real-time interpreter, shared by every platform.
//!
//! These are ports of the Android app's pure-Kotlin pieces (`TranslateQueue.kt`, and the fluid
//! mode's `StablePrefix`, `FluidPacer`, `FluidContextText` and `TextOverlap`), with the same behaviour and the
//! same unit tests, so the Rust core and the current app can be compared sentence by sentence.
//! Nothing here touches a model or a clock: callers pass times in, which keeps it testable.

mod context;
mod overlap;
mod pacer;
mod queue;
mod stable;
mod text;
mod trigger;

pub use context::{context_text, CONTEXT_MAX_CJK, CONTEXT_MAX_LATIN};
pub use overlap::strip_overlap;
pub use pacer::{FluidPacer, PacerChange};
pub use queue::{Entry, JobKind, Offer, TranslateQueue};
pub use stable::StablePrefix;
pub use text::{common_prefix, fluid_join, words};
pub use trigger::{FluidTrigger, FLUID_MIN_WORDS};
