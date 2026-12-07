//! Writes every word of `.dict` files with its frequency, one `word<TAB>frequency`
//! per line: `cargo run --example words -- FILE...`.

use hexkeys::dictionary::Dictionary;
use std::io::Write;

fn main() {
    let mut out = std::io::BufWriter::new(std::io::stdout().lock());
    for path in std::env::args().skip(1) {
        let dictionary = Dictionary::new(std::fs::read(&path).expect("read")).expect("parse");
        dictionary.for_each_word(|word, frequency| { let _ = writeln!(out, "{word}\t{frequency}"); }).expect("read");
    }
}
