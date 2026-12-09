//! Replays the space-slip split over text: reads one text before a typed
//! space per line on stdin and prints `word<TAB>split` for each whose last
//! word the strip would split, so a change to the rule can be compared on a
//! real log: `cargo run --example splits -- DICT... < befores.txt`.

use hexkeys::dictionary::Dictionary;
use hexkeys::{Keyboard, space_middle, suggest};
use std::io::BufRead;

fn main() {
    let lexicon = suggest::Lexicon::new(
        std::env::args().skip(1).map(|path| Dictionary::new(std::fs::read(path).expect("read")).expect("parse")).collect(),
    );
    let keyboard = Keyboard::new(space_middle(), 1008.0, 1.0, 400);
    let layout = keyboard.letter_layout().clone();
    let substitution = |typed: char, meant: char| layout.substitution(typed, meant);
    for line in std::io::stdin().lock().lines() {
        let before = line.expect("read");
        let strip = suggest::strip(&lexicon, &before, &substitution).expect("strip");
        if let Some(fix) = strip.fix.filter(|fix| fix.contains(' ')) {
            let word = before.rsplit(' ').next().unwrap_or_default();
            println!("{word}\t{fix}");
        }
    }
}
