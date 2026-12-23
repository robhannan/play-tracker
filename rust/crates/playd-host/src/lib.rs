//! Playd's host. The embedding application supplies the listener and services.
mod icons;
mod pages;
pub mod receiver;
mod response;
mod storage;

use playd_core::{
    report::{html::SetupShown, server_panel::ServerStatus},
    zone::{Instant, Zone},
};
use playd_db::Db;
pub use response::Response;

pub trait Host: Send + Sync + 'static {
    fn db(&self) -> &Db;
    fn now(&self) -> Instant;
    fn zone(&self) -> Zone;
    /// Empty until provisioned. Read afresh for each request.
    fn receiver_token(&self) -> String;
    fn phone_token(&self) -> String;
    fn sign_in_by_code(&self) -> bool;
    fn expected_sources(&self) -> Vec<String>;
    /// Only the public and masked Settings values.
    fn setup_shown(&self) -> SetupShown;
    fn server_status(&self) -> Option<ServerStatus>;

    fn replay_cover(&self, _url: &str) -> Option<Response> {
        None
    }
    fn search(&self, title: &str) -> Result<String, ServiceError>;
    fn request_derive(&self);
}

pub enum ServiceError {
    Invalid(String),
    Failed,
}
