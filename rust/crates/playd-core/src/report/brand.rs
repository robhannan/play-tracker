//! `Brand` (generated in Kotlin by `generateBrand`): the brand SVGs of `brand/` (trimmed) and the report's base colours,
//! the `report_*` colours of the TV app's `values/colors.xml` (`LIGHT_*`) and `values-night/colors.xml` (`DARK_*`).
//! `build.rs` reads the same files.

include!(concat!(env!("OUT_DIR"), "/brand.rs"));
