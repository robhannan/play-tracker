//! PhoneIcons and the server's ImageIO boundary.
use crate::{Host, Response, receiver::body};
use flate2::{Compression, write::ZlibEncoder};
use playd_core::{
    ach::gpg::is_package,
    receiver::{Head, matches_token},
};
use playd_db::receiver as db;
use serde_json::json;
use std::io::{Cursor, Read, Write};

pub(crate) fn reencode(bytes: &[u8]) -> Option<Vec<u8>> {
    let mut decoder = png::Decoder::new(Cursor::new(bytes));
    decoder.set_ignore_text_chunk(true);
    decoder.set_ignore_iccp_chunk(true);
    if decoder.read_header_info().ok()?.size() != (144, 144) {
        return None;
    }
    let mut reader = decoder.read_info().ok()?;
    let mut pixels = vec![0; reader.output_buffer_size()?];
    let frame = reader.next_frame(&mut pixels).ok()?;
    let mut out = Vec::new();
    let mut encoder = png::Encoder::new(&mut out, 144, 144);
    encoder.set_color(frame.color_type);
    encoder.set_depth(frame.bit_depth);
    if let Some(palette) = &reader.info().palette {
        encoder.set_palette(palette.as_ref())
    }
    if let Some(alpha) = &reader.info().trns {
        encoder.set_trns(alpha.as_ref())
    }
    // ImageIO uses unfiltered rows for direct colour, zlib level four and 32 KiB IDATs.
    // A detailed phone icon can fill three chunks even though the dimensions are fixed.
    if frame.color_type == png::ColorType::Indexed {
        encoder.set_filter(png::Filter::Adaptive);
        encoder.set_deflate_compression(png::DeflateCompression::Level(4));
        encoder
            .write_header()
            .ok()?
            .write_image_data(&pixels[..frame.buffer_size()])
            .ok()?;
    } else {
        let mut data = ZlibEncoder::new(Vec::new(), Compression::new(4));
        for row in pixels[..frame.buffer_size()].chunks_exact(frame.line_size) {
            data.write_all(&[0]).ok()?;
            data.write_all(row).ok()?;
        }
        let mut writer = encoder.write_header().ok()?;
        for part in data.finish().ok()?.chunks(32768) {
            writer.write_chunk(png::chunk::IDAT, part).ok()?;
        }
        writer.finish().ok()?;
    }
    Some(out)
}

pub fn route(head: &Head, input: &mut impl Read, host: &dyn Host, pkg: &str) -> Result<Response, Response> {
    let empty = |code| Response::json(code, json!({}));
    if pkg.len() > 255 || !is_package(pkg) {
        return Err(empty(400));
    }
    match head.method.as_str() {
        "GET" => {
            if !head.session(&host.receiver_token()) {
                return Err(empty(401));
            }
            let png = host
                .db()
                .read(|c| db::read_icon(c, pkg))
                .map_err(|_| empty(500))?
                .ok_or_else(|| empty(404))?;
            Ok(Response::new(200, "image/png", png)
                .cache("private, max-age=3600")
                .header("X-Content-Type-Options", "nosniff"))
        }
        "POST" => {
            if !matches_token(&host.phone_token(), head.bearer()) {
                return Err(empty(401));
            }
            if head.header("content-type") != Some("image/png") {
                return Err(empty(400));
            }
            let max = 96 * 1024;
            if head.length(max).map_err(|e| empty(e.0))? == 0 {
                return Err(empty(411));
            }
            let bytes = body(head, input, max)?;
            if !host.db().read(|c| db::known_package(c, pkg)).map_err(|_| empty(500))? {
                return Err(empty(400));
            }
            let png = host.reencode_icon(&bytes).ok_or_else(|| empty(400))?;
            host.db()
                .write(|tx| db::save_icon(tx, pkg, &png))
                .map_err(|_| empty(500))?;
            Ok(Response::json(200, json!({"stored":1})))
        }
        _ => Err(empty(404)),
    }
}
