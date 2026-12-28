use zeroize::Zeroizing;

/// One `key: value` line. A list of these (not a map) keeps file order and repeated keys.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GopassAttribute {
    pub key: String,
    pub value: String,
}

/// A parsed secret in gopass format.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GopassSecret {
    /// The primary password (first line of the secret file)
    pub password: String,
    /// Attributes (e.g. "login", "url", "otpauth") in file order. A bare `otpauth://` line
    /// is reported under the "otpauth" key.
    pub attributes: Vec<GopassAttribute>,
    /// Freeform notes or comments: every line that is not the password or an attribute
    pub notes: String,
}

impl GopassSecret {
    pub fn new(password: String) -> Self {
        Self {
            password,
            attributes: Vec::new(),
            notes: String::new(),
        }
    }
}

const SEPARATOR: &str = "--";
const OTP_KEY: &str = "otpauth";
const OTP_PREFIX: &str = "otpauth://";

/// Above this many cells the alignment falls back to pairing by position, to bound memory.
const MAX_ALIGN_CELLS: usize = 4_000_000;

enum Line<'a> {
    Attribute(&'a str, &'a str),
    /// A bare `otpauth://...` line
    Otp(&'a str),
    Separator,
    Text,
}

fn is_otp_uri(value: &str) -> bool {
    value
        .get(..OTP_PREFIX.len())
        .is_some_and(|p| p.eq_ignore_ascii_case(OTP_PREFIX))
}

/// Classifies one line after the password; `in_notes` is true past the `--` separator.
fn classify(line: &str, in_notes: bool) -> Line<'_> {
    let trimmed = line.trim();
    // gopass accepts the OTP URI anywhere in the body
    if is_otp_uri(trimmed) {
        return Line::Otp(trimmed);
    }
    if in_notes {
        return Line::Text;
    }
    if trimmed == SEPARATOR {
        return Line::Separator;
    }
    if let Some((key, value)) = line.split_once(':') {
        let key = key.trim();
        // No spaces in attribute keys, and `scheme://...` is a URI rather than an attribute
        if !key.is_empty() && !key.contains(' ') && !value.starts_with("//") {
            return Line::Attribute(key, value.trim());
        }
    }
    Line::Text
}

/// Drops the blank lines around a block of notes, keeping the indentation inside it.
fn trim_blank_lines<'a, 'b>(lines: &'a [&'b str]) -> &'a [&'b str] {
    match lines.iter().position(|l| !l.trim().is_empty()) {
        Some(start) => {
            let end = lines.iter().rposition(|l| !l.trim().is_empty()).unwrap_or(start);
            &lines[start..=end]
        }
        None => &[],
    }
}

/// Parses raw decrypted text into a structured GopassSecret.
pub fn parse_gopass_secret_internal(raw: &str) -> GopassSecret {
    let normalized = Zeroizing::new(raw.replace("\r\n", "\n"));
    let mut lines = normalized.lines();

    // Line 1 is the password
    let mut secret = GopassSecret::new(lines.next().unwrap_or("").to_string());

    let mut notes: Vec<&str> = Vec::new();
    let mut in_notes = false;
    for line in lines {
        let (key, value) = match classify(line, in_notes) {
            Line::Attribute(key, value) => (key, value),
            Line::Otp(uri) => (OTP_KEY, uri),
            Line::Separator => {
                in_notes = true;
                continue;
            }
            Line::Text => {
                notes.push(line);
                continue;
            }
        };
        secret.attributes.push(GopassAttribute {
            key: key.to_string(),
            value: value.to_string(),
        });
    }
    secret.notes = trim_blank_lines(&notes).join("\n");
    secret
}

/// Fields are single lines in the file.
fn single_line(value: &str) -> String {
    value.replace("\r\n", " ").replace(['\r', '\n'], " ")
}

/// Trimmed attributes ready to be written; entries without a key are dropped.
fn clean_attributes(attributes: &[GopassAttribute]) -> Vec<(String, Zeroizing<String>)> {
    attributes
        .iter()
        .map(|a| {
            let value = Zeroizing::new(single_line(&a.value).trim().to_string());
            (single_line(&a.key).trim().to_string(), value)
        })
        .filter(|(key, _)| !key.is_empty())
        .collect()
}

fn note_lines(notes: &str) -> Vec<&str> {
    let lines: Vec<&str> = notes.lines().collect();
    trim_blank_lines(&lines).to_vec()
}

/// Whether these lines would be read back as notes without a `--` in front of them.
fn reads_as_text(lines: &[&str]) -> bool {
    lines.iter().all(|l| matches!(classify(l, false), Line::Text))
}

/// Serializes a new secret into the standard gopass text format. To change an existing file use
/// [`update_gopass_secret_internal`], which keeps what the model does not describe.
pub fn serialize_gopass_secret_internal(secret: &GopassSecret) -> String {
    let attributes = clean_attributes(&secret.attributes);
    let notes = note_lines(&secret.notes);

    let mut output = single_line(&secret.password);
    output.push('\n');
    for (key, value) in &attributes {
        output.push_str(key);
        output.push_str(": ");
        output.push_str(value);
        output.push('\n');
    }
    if !notes.is_empty() {
        if !attributes.is_empty() || !reads_as_text(&notes) {
            output.push_str("--\n");
        }
        for line in notes {
            output.push_str(line);
            output.push('\n');
        }
    }
    output
}

/// Order-preserving alignment of two sequences that maximizes the total `score`; a score of zero
/// means "cannot be paired". Returns, for each element of `new`, the index of its partner in `old`.
fn align<A, B>(old: &[A], new: &[B], score: impl Fn(&A, &B) -> u64) -> Vec<Option<usize>> {
    let (n, m) = (old.len(), new.len());
    let mut pairs = vec![None; m];
    if (n + 1).saturating_mul(m + 1) > MAX_ALIGN_CELLS {
        for i in 0..n.min(m) {
            if score(&old[i], &new[i]) > 0 {
                pairs[i] = Some(i);
            }
        }
        return pairs;
    }

    let width = m + 1;
    let mut best = vec![0u64; (n + 1) * width];
    for i in (0..n).rev() {
        for j in (0..m).rev() {
            let paired = match score(&old[i], &new[j]) {
                0 => 0,
                s => s + best[(i + 1) * width + j + 1],
            };
            best[i * width + j] = paired
                .max(best[(i + 1) * width + j])
                .max(best[i * width + j + 1]);
        }
    }

    let (mut i, mut j) = (0, 0);
    while i < n && j < m {
        let s = score(&old[i], &new[j]);
        if s > 0 && best[i * width + j] == s + best[(i + 1) * width + j + 1] {
            pairs[j] = Some(i);
            i += 1;
            j += 1;
        } else if best[i * width + j] == best[(i + 1) * width + j] {
            i += 1;
        } else {
            j += 1;
        }
    }
    pairs
}

#[derive(Clone, Copy, PartialEq)]
enum Kind {
    Attribute,
    Separator,
    Text,
}

type OutputLine = (Kind, Zeroizing<String>);

fn output_line(kind: Kind, text: impl Into<String>) -> OutputLine {
    (kind, Zeroizing::new(text.into()))
}

/// Applies edits to the attribute lines, leaving every other line where it is.
fn apply_attributes(body: &[&str], edited: &[(String, Zeroizing<String>)]) -> Vec<OutputLine> {
    let mut kinds = Vec::with_capacity(body.len());
    // (line index, key, value, is a bare URI)
    let mut old: Vec<(usize, &str, &str, bool)> = Vec::new();
    let mut separator = None;
    for (index, line) in body.iter().enumerate() {
        kinds.push(match classify(line, separator.is_some()) {
            Line::Attribute(key, value) => {
                old.push((index, key, value, false));
                Kind::Attribute
            }
            Line::Otp(uri) => {
                old.push((index, OTP_KEY, uri, true));
                Kind::Attribute
            }
            Line::Separator => {
                separator = Some(index);
                Kind::Separator
            }
            Line::Text => Kind::Text,
        });
    }
    // Attributes written past the separator would be read back as notes
    let header_end = separator.unwrap_or(body.len());

    let pairs = align(&old, edited, |(_, key, value, _), (new_key, new_value)| {
        if *key == new_key.as_str() && *value == new_value.as_str() {
            1_000_000
        } else if *key == new_key.as_str() {
            1_000
        } else if !value.is_empty() && *value == new_value.as_str() {
            500
        } else {
            // Renamed and changed at once: still reuse the line when nothing else claims it
            1
        }
    });

    let mut replaced: Vec<Option<OutputLine>> = (0..body.len()).map(|_| None).collect();
    // inserted[p] goes before original line p; inserted[body.len()] goes at the end
    let mut inserted: Vec<Vec<OutputLine>> = (0..=body.len()).map(|_| Vec::new()).collect();
    let mut previous: Option<usize> = None;

    for (j, (key, value)) in edited.iter().enumerate() {
        let formatted = output_line(Kind::Attribute, format!("{key}: {}", value.as_str()));
        if let Some(i) = pairs[j] {
            let (index, old_key, old_value, bare) = old[i];
            let unchanged = old_key == key.as_str() && old_value == value.as_str();
            let stays_bare = bare && key.eq_ignore_ascii_case(OTP_KEY) && is_otp_uri(value);
            if unchanged {
                replaced[index] = Some(output_line(Kind::Attribute, body[index]));
            } else if stays_bare {
                replaced[index] = Some(output_line(Kind::Attribute, value.as_str()));
            } else if index < header_end {
                replaced[index] = Some(formatted);
            } else {
                inserted[header_end].push(formatted);
                continue;
            }
            previous = Some(index);
        } else {
            let position = match previous {
                Some(index) => index + 1,
                // Before the next surviving attribute, else where the attributes used to be
                None => pairs[j + 1..]
                    .iter()
                    .flatten()
                    .next()
                    .map(|&i| old[i].0)
                    .or_else(|| old.first().map(|a| a.0))
                    .unwrap_or(0),
            };
            inserted[position.min(header_end)].push(formatted);
        }
    }

    let mut output = Vec::new();
    for (index, line) in body.iter().enumerate() {
        output.append(&mut inserted[index]);
        if kinds[index] == Kind::Attribute {
            output.extend(replaced[index].take());
        } else {
            output.push(output_line(kinds[index], *line));
        }
    }
    output.append(&mut inserted[body.len()]);
    output
}

/// Appends notes to a file that has none, adding `--` when needed to keep them notes.
fn append_notes(lines: &mut Vec<OutputLine>, notes: &[&str]) {
    if notes.is_empty() {
        return;
    }
    let has_separator = lines.iter().any(|l| l.0 == Kind::Separator);
    let has_attributes = lines.iter().any(|l| l.0 == Kind::Attribute);
    if !has_separator && (has_attributes || !reads_as_text(notes)) {
        lines.push(output_line(Kind::Separator, SEPARATOR));
    }
    lines.extend(notes.iter().map(|l| output_line(Kind::Text, *l)));
}

/// Applies edited notes line by line, so unchanged lines stay where they are.
fn apply_notes(lines: Vec<OutputLine>, notes: &[&str]) -> Vec<OutputLine> {
    let is_content = |l: &OutputLine| l.0 == Kind::Text && !l.1.trim().is_empty();
    let (Some(first), Some(last)) = (
        lines.iter().position(is_content),
        lines.iter().rposition(is_content),
    ) else {
        let mut lines = lines;
        append_notes(&mut lines, notes);
        return lines;
    };

    let old: Vec<usize> = (first..=last).filter(|&i| lines[i].0 == Kind::Text).collect();
    let pairs = align(&old, notes, |&i, new| {
        if lines[i].1.as_str() == *new {
            3
        } else {
            1
        }
    });

    let mut replaced: Vec<Option<&str>> = vec![None; lines.len()];
    let mut inserted: Vec<Vec<&str>> = vec![Vec::new(); lines.len() + 1];
    let mut previous: Option<usize> = None;
    for (j, note) in notes.iter().enumerate() {
        match pairs[j] {
            Some(i) => {
                replaced[old[i]] = Some(*note);
                previous = Some(old[i]);
            }
            None => inserted[previous.map_or(first, |i| i + 1)].push(*note),
        }
    }

    let mut output = Vec::new();
    let end = lines.len();
    for (index, line) in lines.into_iter().enumerate() {
        output.extend(inserted[index].iter().map(|l| output_line(Kind::Text, *l)));
        if line.0 == Kind::Text && old.binary_search(&index).is_ok() {
            output.extend(replaced[index].map(|l| output_line(Kind::Text, l)));
        } else {
            output.push(line);
        }
    }
    output.extend(inserted[end].iter().map(|l| output_line(Kind::Text, *l)));
    output
}

fn join(password: &str, lines: &[OutputLine], trailing_newline: bool) -> String {
    let mut output = String::from(password);
    for (_, line) in lines {
        output.push('\n');
        output.push_str(line);
    }
    if trailing_newline {
        output.push('\n');
    }
    output
}

/// Applies the edited model onto the original file text: only the lines of the fields that
/// changed are touched, so free text, order, repeated keys and bare URIs survive an edit.
pub fn update_gopass_secret_internal(raw: &str, edited: &GopassSecret) -> String {
    let normalized = Zeroizing::new(raw.replace("\r\n", "\n"));
    let original = parse_gopass_secret_internal(&normalized);
    let trailing_newline = normalized.ends_with('\n');
    let content = normalized.strip_suffix('\n').unwrap_or(&normalized);
    let mut split = content.split('\n');
    let first_line = split.next().unwrap_or("");
    let body: Vec<&str> = split.collect();

    let new_password = Zeroizing::new(single_line(&edited.password));
    let password = if edited.password == original.password {
        first_line
    } else {
        new_password.as_str()
    };

    let mut lines = apply_attributes(&body, &clean_attributes(&edited.attributes));

    let notes = note_lines(&edited.notes);
    if notes != note_lines(&original.notes) {
        lines = apply_notes(lines, &notes);
        let written = Zeroizing::new(join(password, &lines, trailing_newline));
        if parse_gopass_secret_internal(&written).notes != notes.join("\n") {
            // Some new line would be read as an attribute where it landed: keep all notes after `--`
            lines.retain(|l| l.0 == Kind::Attribute);
            lines.push(output_line(Kind::Separator, SEPARATOR));
            lines.extend(notes.iter().map(|l| output_line(Kind::Text, *l)));
        }
    }

    join(password, &lines, trailing_newline)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn attr(key: &str, value: &str) -> GopassAttribute {
        GopassAttribute {
            key: key.to_string(),
            value: value.to_string(),
        }
    }

    /// Parses, lets `edit` change the model, and writes it back onto the original.
    fn edit(raw: &str, edit: impl FnOnce(&mut GopassSecret)) -> String {
        let mut secret = parse_gopass_secret_internal(raw);
        edit(&mut secret);
        update_gopass_secret_internal(raw, &secret)
    }

    const BARE_OTP: &str = "otpauth://totp/GitHub:me?secret=JBSWY3DPEHPK3PXP&issuer=GitHub";

    #[test]
    fn test_parse_and_serialize_gopass_secret() {
        let raw = "SecretP@ssw0rd!123\nlogin: admin\nurl: https://example.com\n--\nImportant account note";
        let parsed = parse_gopass_secret_internal(raw);

        assert_eq!(parsed.password, "SecretP@ssw0rd!123");
        assert_eq!(
            parsed.attributes,
            vec![attr("login", "admin"), attr("url", "https://example.com")]
        );
        assert_eq!(parsed.notes, "Important account note");

        let serialized = serialize_gopass_secret_internal(&parsed);
        assert_eq!(parse_gopass_secret_internal(&serialized), parsed);
    }

    #[test]
    fn test_parse_simple_password_only() {
        let parsed = parse_gopass_secret_internal("just_a_simple_password");

        assert_eq!(parsed.password, "just_a_simple_password");
        assert!(parsed.attributes.is_empty());
        assert!(parsed.notes.is_empty());
    }

    #[test]
    fn test_unedited_update_preserves_content() {
        for raw in [
            "",
            "pw",
            "pw\n",
            "pw\n\n\n",
            "pw\n--\n",
            "pw\nzone: z\naccount:a\n  api :  x  \n--\n\n  indented note\n\nkey: in notes\n\n",
            "pw\nfree text first\nlogin: me\nmore text\n\nurl: a\nurl: b\n",
            "pw\nhttps://example.com/reset\nurl: https://example.com:8443/a:b\n",
            "pw\notpauth://totp/GitHub:me?secret=JBSWY3DPEHPK3PXP\nempty:\n",
            "pw\n--\nnote\notpauth://totp/x?secret=JBSWY3DPEHPK3PXP\nafter",
            "pw\n: no key\n--\n--\n",
        ] {
            assert_eq!(edit(raw, |_| {}), raw, "raw: {raw:?}");
        }
        assert_eq!(edit("pw\r\nlogin: me\r\n", |_| {}), "pw\nlogin: me\n");
    }

    #[test]
    fn test_uri_lines_are_not_attributes() {
        let parsed = parse_gopass_secret_internal("pw\nhttps://example.com/reset\nurl: https://a\n");
        assert_eq!(parsed.attributes, vec![attr("url", "https://a")]);
        assert_eq!(parsed.notes, "https://example.com/reset");
    }

    #[test]
    fn test_bare_otpauth_line_is_an_otp_attribute_and_stays_bare() {
        let raw = format!("pw\n{BARE_OTP}\nlogin: me\n");
        let parsed = parse_gopass_secret_internal(&raw);
        assert_eq!(parsed.attributes[0], attr("otpauth", BARE_OTP));

        assert_eq!(
            edit(&raw, |s| s.password = "new".into()),
            format!("new\n{BARE_OTP}\nlogin: me\n")
        );
        let other = "otpauth://totp/Other?secret=JBSWY3DPEHPK3PXP";
        assert_eq!(
            edit(&raw, |s| s.attributes[0].value = other.into()),
            format!("pw\n{other}\nlogin: me\n")
        );
    }

    const MIXED: &str = "pw\nfree text\nurl: a\n\nlogin: me\nurl: b\n--\nnote one\nnote two\n";

    #[test]
    fn test_editing_one_field_changes_only_its_line() {
        assert_eq!(
            edit(MIXED, |s| s.password = "other".into()),
            MIXED.replacen("pw", "other", 1)
        );
        assert_eq!(
            edit(MIXED, |s| s.attributes[2].value = "c:d".into()),
            MIXED.replace("url: b", "url: c:d")
        );
        assert_eq!(
            edit(MIXED, |s| s.attributes[1].value = "you".into()),
            MIXED.replace("login: me", "login: you")
        );
        assert_eq!(
            edit(MIXED, |s| s.notes = s.notes.replace("note one", "note 1")),
            MIXED.replace("note one", "note 1")
        );
    }

    #[test]
    fn test_deleted_and_renamed_attributes() {
        assert_eq!(
            edit(MIXED, |s| {
                s.attributes.remove(0);
            }),
            MIXED.replace("url: a\n", "")
        );
        assert_eq!(
            edit(MIXED, |s| {
                s.attributes.remove(2);
            }),
            MIXED.replace("url: b\n", "")
        );
        assert_eq!(
            edit(MIXED, |s| s.attributes[1].key = "user".into()),
            MIXED.replace("login: me", "user: me")
        );
        // A row with its key erased is dropped
        assert_eq!(
            edit(MIXED, |s| s.attributes[1].key = " ".into()),
            MIXED.replace("login: me\n", "")
        );
        // Renamed and changed at once: still in the same place
        assert_eq!(
            edit(MIXED, |s| s.attributes[1] = attr("email", "x@y")),
            MIXED.replace("login: me", "email: x@y")
        );
    }

    #[test]
    fn test_added_attributes_follow_the_previous_one() {
        assert_eq!(
            edit(MIXED, |s| s.attributes.push(attr("url", "c"))),
            MIXED.replace("url: b\n", "url: b\nurl: c\n")
        );
        assert_eq!(
            edit("pw\n--\nnote\n", |s| s.attributes.push(attr("login", "me"))),
            "pw\nlogin: me\n--\nnote\n"
        );
        assert_eq!(
            edit("pw", |s| s.attributes.push(attr("login", "me"))),
            "pw\nlogin: me"
        );
        // Never past the separator, even when the previous attribute is a bare URI down there
        let raw = format!("pw\n--\n{BARE_OTP}\n");
        assert_eq!(
            edit(&raw, |s| s.attributes.push(attr("login", "me"))),
            format!("pw\nlogin: me\n--\n{BARE_OTP}\n")
        );
    }

    #[test]
    fn test_editing_notes() {
        assert_eq!(
            edit(MIXED, |s| s.notes.push_str("\nnote three")),
            format!("{MIXED}note three\n")
        );
        assert_eq!(
            edit(MIXED, |s| s.notes.clear()),
            "pw\nurl: a\nlogin: me\nurl: b\n--\n"
        );
        assert_eq!(
            edit("pw\nlogin: me\n", |s| s.notes = "hello".into()),
            "pw\nlogin: me\n--\nhello\n"
        );
        assert_eq!(edit("pw\n", |s| s.notes = "hello".into()), "pw\nhello\n");
        assert_eq!(edit("pw\n", |s| s.notes = "PIN: 1".into()), "pw\n--\nPIN: 1\n");
    }

    #[test]
    fn test_notes_that_look_like_attributes_stay_notes() {
        for raw in [MIXED, "pw\ntext\nlogin: me\n"] {
            for added in ["PIN: 1234", "--"] {
                let mut wanted = parse_gopass_secret_internal(raw);
                wanted.notes = format!("{added}\n{}", wanted.notes);
                let written = update_gopass_secret_internal(raw, &wanted);
                assert_eq!(parse_gopass_secret_internal(&written), wanted, "{written:?}");
            }
        }
    }

    #[test]
    fn test_new_secret_notes_that_look_like_attributes() {
        let mut secret = GopassSecret::new("pw".into());
        secret.notes = "PIN: 1234".into();
        let written = serialize_gopass_secret_internal(&secret);
        assert_eq!(parse_gopass_secret_internal(&written), secret);
    }
}
