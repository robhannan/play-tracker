//! Playd's host. The embedding application supplies the listener and services.
mod pages;
pub mod receiver;
mod response;

use playd_core::{
    model::Observation,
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
    /// The service owns the transaction, Android run record and derive scheduling.
    fn ingest(&self, rows: Vec<Observation>) -> Result<Ingest, ServiceError>;
}

pub struct Ingest {
    pub stored: usize,
    pub duplicates: usize,
}

pub enum ServiceError {
    Invalid(String),
    Failed,
}
