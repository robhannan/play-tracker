mod common;
use playd_db::{
    Error,
    receiver::{export, page},
};
use serde_json::Value;

#[test]
fn page_survives_an_append_between_the_head_and_stream() {
    let scratch = common::Scratch::new("export");
    let db = scratch.open();
    let append = || {
        db.write(|tx| -> Result<(), Error> {
            tx.execute(
                "INSERT INTO observations(source, kind, observed_at, payload)
                 VALUES('mac', 'session', '2026-12-12T00:00:00Z', 'broken')",
                [],
            )?;
            Ok(())
        })
        .unwrap()
    };
    append();
    let p = db.read(|c| page(c, 0, 5000)).unwrap();
    assert_eq!((p.count, p.last, p.more), (1, 1, false));
    append();
    let mut out = vec![];
    db.read(|c| export(c, 0, p.last, &mut out)).unwrap();
    let row: Value = serde_json::from_slice(&out).unwrap();
    assert_eq!(row["id"], 1);
    assert_eq!(row["payload"], "broken");
    assert!(row["dedupe_key"].is_null());
    assert_eq!(db.read(|c| page(c, p.last, 1)).unwrap().last, 2);
}

#[test]
fn an_oversize_first_row_still_advances_the_cursor() {
    let scratch = common::Scratch::new("oversize");
    let db = scratch.open();
    db.write(|tx| -> Result<(), Error> {
        tx.execute_batch(
            "INSERT INTO observations(source,kind,observed_at,payload) VALUES
            ('mac','session','2026-12-12T00:00:00Z',hex(zeroblob(1048576))),
            ('mac','session','2026-12-12T00:00:00Z','{}')",
        )?;
        Ok(())
    })
    .unwrap();
    let p = db.read(|c| page(c, 0, 5000)).unwrap();
    assert_eq!((p.count, p.last, p.more), (1, 1, true));
}
