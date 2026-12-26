//! The report (`core/report/`, WP16 R3): the pages, one module per Kotlin file. R3a ports the shared groundwork and the
//! main page ([`html::render`]); modules that hold only part of their Kotlin file say which part.
//!
//! The pages' scripts ([`web_scripts`]) and brand files ([`brand`]) are built from the Kotlin app's own sources by
//! `build.rs`; class-path resources (platform logos, app icons) are embedded from their Kotlin paths.

pub mod ach_filter;
pub mod ach_icon;
pub mod ach_view;
pub mod art_view;
pub mod brand;
pub mod bulk_played_view;
pub mod continue_playing;
pub mod discover_view;
pub mod favicon;
pub mod game_filter;
pub mod game_header;
pub mod game_key;
pub mod game_page;
pub mod goal_view;
pub mod heatmap;
pub mod hero;
pub mod html;
pub mod igdb_view;
pub mod jvm_json;
pub mod library_icons;
pub mod library_spotlight;
pub mod motion;
pub mod overview;
pub mod phone_pair;
pub mod platform_charts;
pub mod platform_icons;
pub mod platform_logos;
pub mod play_shelves;
pub mod played_choice;
pub mod played_platforms;
pub mod plays;
pub mod qr;
pub mod rating_prompt;
pub mod replay;
mod replay_art;
pub mod replay_page;
pub mod report_data;
pub mod report_link;
pub mod resolve;
pub mod server_panel;
pub mod share_card;
pub mod story_view;
pub mod tv_status;
pub mod want_to_play;
pub mod web_app;
pub mod web_scripts;
