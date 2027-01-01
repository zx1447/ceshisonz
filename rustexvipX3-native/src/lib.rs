//! Isolated ABI test only; does not implement VEssentials functionality.
use pumpkin_api_macros::plugin_impl;
#[plugin_impl]
pub struct Probe;
impl Probe { pub fn new() -> Self { Self } }
