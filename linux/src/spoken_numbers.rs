//! German spoken numbers and times as digits, plus local vocabulary
//! post-processing for engines without a decoder prompt (such as Parakeet).

/// Writes German times and larger numbers that speech recognition spelled out
/// as digits: `"zehn Uhr dreißig"` becomes `"10:30 Uhr"`, `"fünfundzwanzig"`
/// becomes `"25"`. Numbers up to twelve stay words (`"zwei Katzen"`) unless a
/// time, `"Prozent"`, `"Euro"` or `"Cent"` follows. Non-German text passes
/// unchanged because only German number words match.
pub fn written(text: &str) -> String {
    text.split('\n')
        .map(written_line)
        .collect::<Vec<_>>()
        .join("\n")
}

fn written_line(line: &str) -> String {
    let (body, cr) = match line.strip_suffix('\r') {
        Some(stripped) => (stripped, "\r"),
        None => (line, ""),
    };
    let tokens: Vec<&str> = body.split(' ').collect();
    let mut result = Vec::with_capacity(tokens.len());
    let mut index = 0;
    while index < tokens.len() {
        if let Some((formatted, used)) = time_at(&tokens, index) {
            result.push(formatted);
            index += used;
            continue;
        }
        let token = tokens[index];
        if let Some(word) = Word::parse(token) {
            let lowered = word.lowered();
            if lowered != "hundert" && lowered != "tausend" {
                if let Some(number) = value(&lowered) {
                    let next = tokens.get(index + 1).and_then(|t| Word::parse(t));
                    let unit_follows = next
                        .as_ref()
                        .is_some_and(|n| n.leading.is_empty() && is_unit(&n.lowered()));
                    // "von neun bis zehn Uhr": the start of a time span.
                    let span_follows = number <= 24
                        && word.trailing.is_empty()
                        && next
                            .as_ref()
                            .is_some_and(|n| n.is_bare() && n.text == "bis")
                        && time_at(&tokens, index + 2).is_some();
                    if number >= 13 || unit_follows || span_follows {
                        result.push(format!(
                            "{}{}{}",
                            word.leading,
                            grouped(number),
                            word.trailing
                        ));
                        index += 1;
                        continue;
                    }
                }
            }
        }
        result.push(token.to_string());
        index += 1;
    }
    let mut joined = result.join(" ");
    joined.push_str(cr);
    joined
}

fn time_at(tokens: &[&str], index: usize) -> Option<(String, usize)> {
    let hour_word = Word::parse(tokens.get(index)?)?;
    if !hour_word.trailing.is_empty() {
        return None;
    }
    let hour = number_or_word(&hour_word.lowered())?;
    if hour > 24 {
        return None;
    }
    let clock = Word::parse(tokens.get(index + 1)?)?;
    if !clock.leading.is_empty() || clock.text != "Uhr" {
        return None;
    }
    if clock.trailing.is_empty() {
        if let Some(minute_word) = tokens.get(index + 2).and_then(|t| Word::parse(t)) {
            let lowered = minute_word.lowered();
            let short_or_letters = minute_word.text.chars().count() <= 2
                || minute_word.text.chars().any(char::is_alphabetic);
            // "acht Uhr ein Meeting": "ein" is the article, a minute is said "eins".
            if minute_word.leading.is_empty()
                && short_or_letters
                && lowered != "ein"
                && !counts_noun(&minute_word, tokens, index + 3)
            {
                if let Some(minutes) = number_or_word(&lowered) {
                    if minutes <= 59 {
                        let mut trailing = minute_word.trailing;
                        let mut used = 3;
                        if trailing.is_empty() {
                            if let Some(again) = tokens.get(index + 3).and_then(|t| Word::parse(t))
                            {
                                if again.leading.is_empty() && again.text == "Uhr" {
                                    trailing = again.trailing;
                                    used = 4;
                                }
                            }
                        }
                        return Some((
                            format!(
                                "{}{}:{:02} Uhr{}",
                                hour_word.leading, hour, minutes, trailing
                            ),
                            used,
                        ));
                    }
                }
            }
        }
    }
    Some((
        format!("{}{} Uhr{}", hour_word.leading, hour, clock.trailing),
        2,
    ))
}

fn counts_noun(minute_word: &Word<'_>, tokens: &[&str], index: usize) -> bool {
    if !minute_word.trailing.is_empty() {
        return false;
    }
    let Some(noun) = tokens.get(index).and_then(|t| Word::parse(t)) else {
        return false;
    };
    if !noun.leading.is_empty() || noun.text == "Uhr" {
        return false;
    }
    is_unit(&noun.lowered()) || noun.text.chars().next().is_some_and(char::is_uppercase)
}

fn grouped(number: u64) -> String {
    if number < 10_000 {
        return number.to_string();
    }
    format!("{}.{:03}", grouped(number / 1_000), number % 1_000)
}

fn number_or_word(word: &str) -> Option<u64> {
    if !word.is_empty() && word.bytes().all(|b| b.is_ascii_digit()) {
        return word.parse().ok();
    }
    value(word)
}

fn is_unit(word: &str) -> bool {
    matches!(word, "prozent" | "euro" | "cent")
}

/// Parses a German number word below one million (`"zweitausendsechsundzwanzig"` -> `2026`).
pub fn value(word: &str) -> Option<u64> {
    if let Some((left, right)) = word.split_once("tausend") {
        let thousands = if left.is_empty() || left == "ein" {
            1
        } else {
            below_thousand(left)?
        };
        if thousands == 0 {
            return None;
        }
        return rest(right, below_thousand).map(|r| thousands * 1_000 + r);
    }
    below_thousand(word)
}

fn below_thousand(word: &str) -> Option<u64> {
    if let Some((left, right)) = word.split_once("hundert") {
        let hundreds = if left.is_empty() { 1 } else { digit(left)? };
        return rest(right, below_hundred).map(|r| hundreds * 100 + r);
    }
    below_hundred(word)
}

fn below_hundred(word: &str) -> Option<u64> {
    if let Some(n) = small(word).or_else(|| tens(word)) {
        return Some(n);
    }
    let (unit, ten) = word.split_once("und")?;
    Some(digit(unit)? + tens(ten)?)
}

fn rest(word: &str, parse: fn(&str) -> Option<u64>) -> Option<u64> {
    if word.is_empty() {
        return Some(0);
    }
    parse(word).filter(|&n| n > 0)
}

fn small(word: &str) -> Option<u64> {
    Some(match word {
        "null" => 0,
        "ein" | "eins" => 1,
        "zwei" => 2,
        "drei" => 3,
        "vier" => 4,
        "fünf" => 5,
        "sechs" => 6,
        "sieben" => 7,
        "acht" => 8,
        "neun" => 9,
        "zehn" => 10,
        "elf" => 11,
        "zwölf" => 12,
        "dreizehn" => 13,
        "vierzehn" => 14,
        "fünfzehn" => 15,
        "sechzehn" => 16,
        "siebzehn" => 17,
        "achtzehn" => 18,
        "neunzehn" => 19,
        _ => return None,
    })
}

fn tens(word: &str) -> Option<u64> {
    Some(match word {
        "zwanzig" => 20,
        "dreißig" | "dreissig" => 30,
        "vierzig" => 40,
        "fünfzig" => 50,
        "sechzig" => 60,
        "siebzig" => 70,
        "achtzig" => 80,
        "neunzig" => 90,
        _ => return None,
    })
}

fn digit(word: &str) -> Option<u64> {
    Some(match word {
        "ein" => 1,
        "zwei" => 2,
        "drei" => 3,
        "vier" => 4,
        "fünf" => 5,
        "sechs" => 6,
        "sieben" => 7,
        "acht" => 8,
        "neun" => 9,
        _ => return None,
    })
}

struct Word<'a> {
    leading: &'a str,
    text: &'a str,
    trailing: &'a str,
}

impl<'a> Word<'a> {
    fn parse(token: &'a str) -> Option<Self> {
        let first = token.find(is_word_char)?;
        let last_start = token.rfind(is_word_char)?;
        let last_end = last_start + token[last_start..].chars().next()?.len_utf8();
        let text = &token[first..last_end];
        if !text.chars().all(is_word_char) {
            return None;
        }
        Some(Self {
            leading: &token[..first],
            text,
            trailing: &token[last_end..],
        })
    }

    fn lowered(&self) -> String {
        self.text.to_lowercase()
    }

    fn is_bare(&self) -> bool {
        self.leading.is_empty() && self.trailing.is_empty()
    }
}

fn is_word_char(c: char) -> bool {
    c.is_alphabetic() || c.is_numeric()
}

/// Extracts the canonical target term from a vocabulary entry: `"wrong -> Right"`
/// yields `("wrong", "Right")`, while `"OpenDictate"` yields `("OpenDictate", "OpenDictate")`.
pub fn parse_vocabulary_entry(entry: &str) -> Option<(&str, &str)> {
    if let Some((from, to)) = entry.split_once("->") {
        let from = from.trim();
        let to = to.trim();
        if !from.is_empty() && !to.is_empty() {
            return Some((from, to));
        }
    }
    let trimmed = entry.trim();
    (!trimmed.is_empty()).then_some((trimmed, trimmed))
}

/// Canonical prompt terms sent to remote transcription providers (`prompt` field).
pub fn prompt_terms(vocabulary: &[String]) -> Vec<&str> {
    vocabulary
        .iter()
        .filter_map(|entry| parse_vocabulary_entry(entry).map(|(_, target)| target))
        .collect()
}

/// Applies explicit vocabulary entries on word boundaries after local speech
/// recognition. Longer multi-word entries win before shorter ones, and
/// surrounding punctuation on the first and last matched token is preserved.
pub fn apply_vocabulary(text: &str, vocabulary: &[String]) -> String {
    if vocabulary.is_empty() || text.is_empty() {
        return text.to_string();
    }
    let mut rules: Vec<(Vec<String>, &str)> = vocabulary
        .iter()
        .filter_map(|entry| {
            let (from, to) = parse_vocabulary_entry(entry)?;
            let pattern: Vec<String> = from
                .split_whitespace()
                .map(|part| part.to_lowercase())
                .collect();
            (!pattern.is_empty() && pattern.iter().all(|p| p.chars().all(is_vocab_token_char)))
                .then_some((pattern, to))
        })
        .collect();
    if rules.is_empty() {
        return text.to_string();
    }
    rules.sort_by_key(|a| std::cmp::Reverse(a.0.len()));

    text.split('\n')
        .map(|line| apply_vocabulary_line(line, &rules))
        .collect::<Vec<_>>()
        .join("\n")
}

fn is_vocab_token_char(c: char) -> bool {
    is_word_char(c) || matches!(c, '-' | '_' | '.')
}

fn match_vocab_token<'a>(token: &'a str, pat: &str) -> Option<(&'a str, &'a str)> {
    let first = token.find(is_vocab_token_char)?;
    let last_start = token.rfind(is_vocab_token_char)?;
    let last_end = last_start + token[last_start..].chars().next()?.len_utf8();
    let mut core_end = last_end;
    if !pat.ends_with('.') {
        while core_end > first && token[first..core_end].ends_with('.') {
            core_end -= 1;
        }
    }
    if core_end <= first {
        return None;
    }
    let core = &token[first..core_end];
    if !core.chars().all(is_vocab_token_char) || core.to_lowercase() != pat {
        return None;
    }
    Some((&token[..first], &token[core_end..]))
}

fn apply_vocabulary_line(line: &str, rules: &[(Vec<String>, &str)]) -> String {
    let tokens: Vec<&str> = line.split(' ').collect();
    let mut out = Vec::with_capacity(tokens.len());
    let mut i = 0;
    'tokens: while i < tokens.len() {
        for (pattern, replacement) in rules {
            let len = pattern.len();
            if i + len > tokens.len() {
                continue;
            }
            let Some((first_lead, first_trail)) = match_vocab_token(tokens[i], &pattern[0]) else {
                continue;
            };
            if len == 1 {
                out.push(format!("{first_lead}{replacement}{first_trail}"));
                i += 1;
                continue 'tokens;
            }
            if !first_trail.is_empty() {
                continue;
            }
            let mut matched = true;
            let mut final_trail = "";
            for offset in 1..len {
                let Some((lead, trail)) = match_vocab_token(tokens[i + offset], &pattern[offset])
                else {
                    matched = false;
                    break;
                };
                if !lead.is_empty() {
                    matched = false;
                    break;
                }
                if offset + 1 < len && !trail.is_empty() {
                    matched = false;
                    break;
                }
                final_trail = trail;
            }
            if matched {
                out.push(format!("{first_lead}{replacement}{final_trail}"));
                i += len;
                continue 'tokens;
            }
        }
        out.push(tokens[i].to_string());
        i += 1;
    }
    out.join(" ")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn times_become_digits() {
        for (spoken, expected) in [
            (
                "von zehn Uhr dreißig bis elf Uhr vierzig ein.",
                "von 10:30 Uhr bis 11:40 Uhr ein.",
            ),
            ("bis elf Uhr vierzig Uhr ein.", "bis 11:40 Uhr ein."),
            ("Treffen um acht Uhr.", "Treffen um 8 Uhr."),
            ("um ein Uhr", "um 1 Uhr"),
            ("um 10 Uhr fünfzehn", "um 10:15 Uhr"),
            ("um zwölf Uhr fünf", "um 12:05 Uhr"),
            ("von neun bis zehn Uhr", "von 9 bis 10 Uhr"),
            ("(zehn Uhr dreissig)", "(10:30 Uhr)"),
            ("zehn Uhr dreißig.", "10:30 Uhr."),
            ("um acht Uhr ein Meeting", "um 8 Uhr ein Meeting"),
            ("um zehn Uhr eins", "um 10:01 Uhr"),
            ("um zehn Uhr zwei Termine", "um 10 Uhr zwei Termine"),
            ("um zehn Uhr zwei.", "um 10:02 Uhr."),
            ("um zehn Uhr zwei Uhr", "um 10:02 Uhr"),
            ("ab 18 Uhr 20 Euro", "ab 18 Uhr 20 Euro"),
            (
                "um acht Uhr zwanzig Prozent Rabatt",
                "um 8 Uhr 20 Prozent Rabatt",
            ),
            (
                "um acht Uhr zwanzig Minuten zu spät",
                "um 8 Uhr 20 Minuten zu spät",
            ),
            ("um zehn Uhr dreißig kommt Anna", "um 10:30 Uhr kommt Anna"),
        ] {
            assert_eq!(written(spoken), expected, "{spoken}");
        }
    }

    #[test]
    fn larger_numbers_amounts_and_multiline_breaks_become_digits() {
        for (spoken, expected) in [
            ("zweihundertfünfzig Leute kamen", "250 Leute kamen"),
            ("Im Jahr zweitausendsechsundzwanzig", "Im Jahr 2026"),
            ("Zwanzig Minuten später", "20 Minuten später"),
            ("Das kostet fünfundzwanzig Euro.", "Das kostet 25 Euro."),
            ("Das kostet fünf Euro.", "Das kostet 5 Euro."),
            ("dreiundzwanzig Prozent", "23 Prozent"),
            ("fünfzigtausend Euro", "50.000 Euro"),
            ("zehn Uhr, dreißig Leute", "10 Uhr, 30 Leute"),
            (
                "fünfundzwanzig\nLeute um zehn Uhr dreißig",
                "25\nLeute um 10:30 Uhr",
            ),
        ] {
            assert_eq!(written(spoken), expected, "{spoken}");
        }
    }

    #[test]
    fn small_counts_and_other_languages_stay_unchanged() {
        for text in [
            "Ich habe zwei Katzen und ein Haus.",
            "Tausend Dank, hundert Leute",
            "eine Uhr",
            "the elf said eleven",
            "um 10.30 Uhr",
            "Im Jahrhundert und Jahrtausend",
            "von neun bis zehn",
            "",
        ] {
            assert_eq!(written(text), text);
        }
        assert_eq!(value("neunundneunzig"), Some(99));
        assert_eq!(value("hunderteins"), Some(101));
        assert_eq!(value("eintausend"), Some(1000));
        assert_eq!(value("dreihundertzwölftausendvierhundert"), Some(312_400));
        assert_eq!(value("einhundertnull"), None);
        assert_eq!(value("Hund"), None);
        assert_eq!(value("undzwanzig"), None);
    }

    #[test]
    fn vocabulary_normalizes_casing_and_explicit_replacements_on_word_boundaries() {
        let vocab = vec![
            "OpenDictate".to_string(),
            "Pull Request".to_string(),
            "pull equist -> Pull Request".to_string(),
            "open dictate -> OpenDictate".to_string(),
            "Kubernetes".to_string(),
        ];
        assert_eq!(
            apply_vocabulary(
                "Kannst du den pull equist für opendictate auf kubernetes prüfen?",
                &vocab
            ),
            "Kannst du den Pull Request für OpenDictate auf Kubernetes prüfen?"
        );
        assert_eq!(
            apply_vocabulary("Wir nutzen open dictate, echt gut.", &vocab),
            "Wir nutzen OpenDictate, echt gut."
        );
        // Substrings inside larger words are never altered.
        assert_eq!(
            apply_vocabulary("opendictatetest bleibt unverändert.", &vocab),
            "opendictatetest bleibt unverändert."
        );
    }

    #[test]
    fn vocabulary_matches_dotted_abbreviations_without_breaking_sentence_dots() {
        let vocab = vec!["z.b. -> z. B.".to_string(), "OpenDictate".to_string()];
        assert_eq!(
            apply_vocabulary("Das gilt z.b. heute bei opendictate.", &vocab),
            "Das gilt z. B. heute bei OpenDictate."
        );
    }
}
