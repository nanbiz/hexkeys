//! Replays every held letter in a debug build's gesture log that typed an
//! accent: `cargo run --release --example accent_holds -- LOG FILE[,FILE...]`
//! with the dictionaries in use. The accent meant is the one typed in its
//! place right after deleting it, or else the one kept; prints how often
//! the accent the hold offers first, for the text before it, is that one.
//! With SHOW set, each hold where it is not is listed with its text.

use hexkeys::dictionary::Dictionary;
use hexkeys::suggest::Lexicon;
use serde_json::Value;

fn commits(record: &Value) -> Vec<String> {
    record["actions"].as_array().into_iter().flatten().filter(|a| a["kind"] == "commit").filter_map(|a| a["text"].as_str().map(str::to_owned)).collect()
}

fn deletes(record: &Value) -> bool {
    record["actions"].as_array().is_some_and(|actions| actions.iter().any(|a| a["kind"] == "delete" || a["kind"] == "backspace"))
}

fn main() {
    let mut args = std::env::args().skip(1);
    let log = args.next().expect("usage: accent_holds LOG FILE[,FILE...]");
    let paths = args.next().expect("dictionaries");
    let mut lexicon = Lexicon::new(paths.split(',').map(|path| Dictionary::new(std::fs::read(path).expect("read")).expect("parse")).collect());
    let text = std::fs::read_to_string(log).expect("read log");
    let mut records: Vec<Value> = text.lines().filter_map(|line| serde_json::from_str(line).ok()).filter(|r: &Value| r["points"].is_array()).collect();
    records.sort_by_key(|r| r["time"].as_u64().unwrap_or(0));
    let plain = |c: char| hexkeys::suggest::plain(c);
    let (mut holds, mut first_right, mut was_right) = (0, 0, 0);
    let mut misses = std::collections::BTreeMap::<String, u32>::new();
    for (i, record) in records.iter().enumerate() {
        let typed = commits(record);
        let [typed] = typed.as_slice() else { continue };
        let mut chars = typed.chars();
        let (Some(c), None) = (chars.next(), chars.next()) else { continue };
        let Some(base) = plain(c) else { continue };
        let Some(before) = record["before"].as_str() else { continue };
        // Held: the popup opened, which the log shows as a redraw before the commit.
        let held = record["actions"].as_array().is_some_and(|a| a.first().is_some_and(|a| a["kind"] == "redraw"));
        if !held {
            continue;
        }
        let mut meant = c;
        if let (Some(next), Some(after)) = (records.get(i + 1), records.get(i + 2))
            && deletes(next)
            && let [again] = commits(after).as_slice()
            && let Some(other) = again.chars().next()
            && again.chars().count() == 1
            && plain(other) == Some(base)
        {
            meant = other;
        }
        holds += 1;
        if meant == c {
            was_right += 1;
        }
        lexicon.set_context(before);
        let accents = lexicon.accents_in_context().expect("accents");
        let first = accents.get(&base.to_lowercase().next().unwrap_or(base)).and_then(|list| list.first()).copied();
        let first = first.map(|f| if c.is_uppercase() { f.to_uppercase().next().unwrap_or(f) } else { f });
        if first == Some(meant) {
            first_right += 1;
        } else {
            *misses.entry(format!("{meant} offered {}", first.map(String::from).unwrap_or_default())).or_default() += 1;
            if std::env::var_os("SHOW").is_some() {
                let tail: String = before.chars().rev().take(45).collect::<Vec<_>>().into_iter().rev().collect();
                println!("    {tail:?} meant {meant}, language {:?}", lexicon.language());
            }
        }
    }
    println!("{holds} holds that typed an accent; first offered on the phone was meant {was_right}, now {first_right}");
    for (miss, n) in misses {
        println!("  meant {miss}: {n}");
    }
}
