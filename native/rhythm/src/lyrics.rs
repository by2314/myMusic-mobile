use jni::objects::{JClass, JObject, JString};
use jni::sys::jobjectArray;
use jni::JNIEnv;

struct Line {
    time_ms: i64,
    text: String,
    words: Vec<(i64, i64, String)>,
    translation: String,
    romanization: String,
}

#[derive(Clone, Copy)]
struct Tag {
    start: usize,
    end: usize,
    minutes: i64,
    seconds: i64,
    frac: u32,
    slash: bool,
}

fn parse_digits(b: &[u8], i: &mut usize, min_len: usize, max_len: usize) -> Option<i64> {
    let begin = *i;
    let mut n: i64 = 0;
    while *i < b.len() && b[*i].is_ascii_digit() && *i - begin < max_len {
        n = n * 10 + (b[*i] - b'0') as i64;
        *i += 1;
    }
    if *i - begin < min_len { None } else { Some(n) }
}

fn calc_ms(minutes: i64, seconds: i64, digits: i64, width: u32, offset: i64) -> i64 {
    let frac_ms = match width {
        1 => digits * 100,
        2 => digits * 10,
        3 => digits,
        _ => 0,
    };
    (minutes * 60_000 + seconds * 1_000 + frac_ms + offset).max(0)
}

fn tag_ms(t: &Tag, offset: i64) -> i64 {
    calc_ms(t.minutes, t.seconds, (t.frac & 0x00FF_FFFF) as i64, (t.frac >> 24) as u32, offset)
}

fn scan_line_tags(line: &str) -> Vec<Tag> {
    let b = line.as_bytes();
    let mut out = Vec::new();
    let mut i = 0;
    while i < b.len() {
        if b[i] != b'[' { i += 1; continue; }
        let mut p = i + 1;
        if let Some(minutes) = parse_digits(b, &mut p, 1, 3) {
            if p < b.len() && b[p] == b':' {
                p += 1;
                if let Some(seconds) = parse_digits(b, &mut p, 1, 2) {
                    let mut frac: u32 = 0;
                    if p < b.len() && (b[p] == b'.' || b[p] == b':') {
                        let save = p;
                        p += 1;
                        let dstart = p;
                        if let Some(d) = parse_digits(b, &mut p, 1, 3) {
                            let w = (p - dstart) as u32;
                            frac = ((w as u32) << 24) | d as u32;
                        } else {
                            p = save;
                        }
                    }
                    if p < b.len() && b[p] == b']' {
                        out.push(Tag { start: i, end: p + 1, minutes, seconds, frac, slash: false });
                        i = p + 1;
                        continue;
                    }
                }
            }
        }
        i += 1;
    }
    out
}

fn scan_word_tags(content: &str) -> Vec<Tag> {
    let b = content.as_bytes();
    let mut out = Vec::new();
    let mut i = 0;
    while i < b.len() {
        if b[i] != b'<' { i += 1; continue; }
        let mut p = i + 1;
        let mut slash = false;
        if p < b.len() && b[p] == b'/' { slash = true; p += 1; }
        if let Some(minutes) = parse_digits(b, &mut p, 1, 3) {
            if p < b.len() && b[p] == b':' {
                p += 1;
                if let Some(seconds) = parse_digits(b, &mut p, 1, 2) {
                    let mut frac: u32 = 0;
                    if p < b.len() && (b[p] == b'.' || b[p] == b':') {
                        let save = p;
                        p += 1;
                        let dstart = p;
                        if let Some(d) = parse_digits(b, &mut p, 1, 3) {
                            let w = (p - dstart) as u32;
                            frac = (w << 24) | d as u32;
                        } else {
                            p = save;
                        }
                    }
                    if p < b.len() && b[p] == b'>' {
                        out.push(Tag { start: i, end: p + 1, minutes, seconds, frac, slash });
                        i = p + 1;
                        continue;
                    }
                }
            }
        }
        i += 1;
    }
    out
}

fn parse_offset(raw: &str) -> i64 {
    let lower = raw.to_lowercase();
    let b = lower.as_bytes();
    let mut i = 0;
    while i + 8 <= b.len() {
        if &b[i..i + 8] == b"[offset:" {
            let mut p = i + 8;
            let mut neg = false;
            if p < b.len() && (b[p] == b'+' || b[p] == b'-') {
                neg = b[p] == b'-';
                p += 1;
            }
            let dstart = p;
            let mut val: i64 = 0;
            while p < b.len() && b[p].is_ascii_digit() {
                val = val.saturating_mul(10).saturating_add((b[p] - b'0') as i64);
                p += 1;
            }
            if p > dstart && p < b.len() && b[p] == b']' {
                return if neg { -val } else { val };
            }
        }
        i += 1;
    }
    0
}

fn parse_words(content: &str, offset: i64) -> Vec<(i64, i64, String)> {
    let matches = scan_word_tags(content);
    if matches.is_empty() { return Vec::new(); }
    let mut words = Vec::new();
    if matches[0].start > 0 {
        let prefix = content[..matches[0].start].trim();
        if !prefix.is_empty() {
            let start = tag_ms(&matches[0], offset) - 400;
            words.push((start.max(0), start + 400, prefix.to_string()));
        }
    }
    let mut word_start: i64 = -1;
    let mut text_start = 0usize;
    for m in &matches {
        let time = tag_ms(m, offset);
        let text = &content[text_start..m.start];
        if word_start >= 0 && !text.is_empty() {
            words.push((word_start, time.max(word_start + 1), text.to_string()));
        }
        word_start = if m.slash { -1 } else { time };
        text_start = m.end;
    }
    if word_start >= 0 {
        let text = &content[text_start..];
        if !text.is_empty() {
            words.push((word_start, word_start + 5_000, text.to_string()));
        }
    }
    words
}

fn parse_inline_words(source_line: &str, timestamps: &[Tag], offset: i64) -> Option<Vec<(i64, i64, String)>> {
    if timestamps.len() < 2 { return None; }
    if !source_line[..timestamps[0].start].trim().is_empty() { return None; }
    let mut interleaved = false;
    for i in 1..timestamps.len() {
        if !source_line[timestamps[i - 1].end..timestamps[i].start].trim().is_empty() {
            interleaved = true;
            break;
        }
    }
    if !interleaved { return None; }
    let starts: Vec<i64> = timestamps.iter().map(|t| tag_ms(t, offset)).collect();
    let mut words = Vec::new();
    for (i, t) in timestamps.iter().enumerate() {
        let text_end = if i + 1 < timestamps.len() { timestamps[i + 1].start } else { source_line.len() };
        let text = &source_line[t.end..text_end];
        if text.trim().is_empty() { continue; }
        let start = starts[i];
        let end = if i + 1 < timestamps.len() { starts[i + 1] } else { start + 5_000 };
        words.push((start, end.max(start + 1), text.to_string()));
    }
    Some(words)
}

fn strip_tags(s: &str, word_tags: bool) -> String {
    let tags = if word_tags { scan_word_tags(s) } else { scan_line_tags(s) };
    let mut out = String::with_capacity(s.len());
    let mut cur = 0;
    for t in tags {
        out.push_str(&s[cur..t.start]);
        cur = t.end;
    }
    out.push_str(&s[cur..]);
    out
}

fn parse_lyrics(raw: &str) -> Vec<Line> {
    if raw.trim().is_empty() { return Vec::new(); }
    let offset = parse_offset(raw);
    let mut lines: Vec<Line> = Vec::new();
    for source_line in raw.lines() {
        let timestamps = scan_line_tags(source_line);
        if timestamps.is_empty() { continue; }
        if let Some(inline) = parse_inline_words(source_line, &timestamps, offset) {
            let display = inline.iter().map(|w| w.2.as_str()).collect::<String>();
            let display_trim = display.trim().to_string();
            if !display_trim.is_empty() {
                lines.push(Line { time_ms: tag_ms(&timestamps[0], offset), text: display_trim, words: inline, translation: String::new(), romanization: String::new() });
            }
            continue;
        }
        let content = strip_tags(source_line, false);
        let content_trim = content.trim();
        if content_trim.is_empty() { continue; }
        let words = parse_words(content_trim, offset);
        let joined: String = words.iter().map(|w| w.2.as_str()).collect();
        let mut display = joined.trim().to_string();
        if display.is_empty() {
            display = strip_tags(content_trim, true).trim().to_string();
        }
        let first_time = tag_ms(&timestamps[0], offset);
        for ts in &timestamps {
            let time = tag_ms(ts, offset);
            let delta = time - first_time;
            let shifted = if words.is_empty() { Vec::new() } else {
                words.iter().map(|(s, e, t)| (s + delta, e + delta, t.clone())).collect()
            };
            lines.push(Line { time_ms: time, text: display.clone(), words: shifted, translation: String::new(), romanization: String::new() });
        }
    }
    lines.retain(|l| !l.text.trim().is_empty());
    lines.sort_by_key(|l| l.time_ms);
    if lines.is_empty() { return lines; }

    let mut merged: Vec<Line> = Vec::with_capacity(lines.len());
    let mut i = 0;
    while i < lines.len() {
        let head = &lines[i];
        let mut j = i + 1;
        while j < lines.len() && lines[j].time_ms == head.time_ms { j += 1; }
        let original = head.text.trim();
        let extra = if j - i > 1 { lines[j - 1].text.trim() } else { "" };
        let middle = if j - i > 2 { lines[i + 1].text.trim() } else { "" };
        merged.push(Line {
            time_ms: head.time_ms,
            text: head.text.clone(),
            words: head.words.clone(),
            translation: if !extra.is_empty() && extra != original { extra.to_string() } else { String::new() },
            romanization: if !middle.is_empty() && middle != original && middle != extra { middle.to_string() } else { String::new() },
        });
        i = j;
    }
    for idx in 0..merged.len() {
        if let Some(next) = merged.get(idx + 1).map(|l| l.time_ms) {
            for w in &mut merged[idx].words {
                if w.1 > next { w.1 = next.max(w.0 + 1); }
            }
        }
    }
    merged
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_ui_LyricNative_parse(
    mut env: JNIEnv,
    _class: JClass,
    raw: JString,
) -> jobjectArray {
    let raw_str: String = match env.get_string(&raw) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let lines = parse_lyrics(&raw_str);
    let total_words: usize = lines.iter().map(|l| l.words.len()).sum();
    let mut meta = Vec::with_capacity(2 + lines.len() * 2 + total_words * 2);
    let mut texts: Vec<String> = Vec::with_capacity(lines.len() * 3 + total_words);
    meta.push(lines.len() as i64);
    meta.push(total_words as i64);
    for l in &lines {
        meta.push(l.time_ms);
        meta.push(l.words.len() as i64);
        texts.push(l.text.clone());
        texts.push(l.translation.clone());
        texts.push(l.romanization.clone());
    }
    for l in &lines {
        for w in &l.words {
            meta.push(w.0);
            meta.push(w.1);
            texts.push(w.2.clone());
        }
    }

    let meta_arr = match env.new_long_array(meta.len() as i32) { Ok(a) => a, Err(_) => return std::ptr::null_mut() };
    if env.set_long_array_region(&meta_arr, 0, &meta).is_err() { return std::ptr::null_mut(); }

    let str_cls = match env.find_class("java/lang/String") { Ok(c) => c, Err(_) => return std::ptr::null_mut() };
    let text_arr = match env.new_object_array(texts.len() as i32, &str_cls, JObject::null()) { Ok(a) => a, Err(_) => return std::ptr::null_mut() };
    for (i, t) in texts.iter().enumerate() {
        let js = match env.new_string(t) { Ok(s) => s, Err(_) => return std::ptr::null_mut() };
        let jo = JObject::from(js);
        let ok = env.set_object_array_element(&text_arr, i as i32, &jo).is_ok();
        let _ = env.delete_local_ref(jo);
        if !ok { return std::ptr::null_mut(); }
    }

    let obj_cls = match env.find_class("java/lang/Object") { Ok(c) => c, Err(_) => return std::ptr::null_mut() };
    let pair = match env.new_object_array(2, &obj_cls, JObject::null()) { Ok(a) => a, Err(_) => return std::ptr::null_mut() };
    if env.set_object_array_element(&pair, 0, JObject::from(meta_arr)).is_err() { return std::ptr::null_mut(); }
    if env.set_object_array_element(&pair, 1, text_arr).is_err() { return std::ptr::null_mut(); }
    pair.into_raw()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn plain_and_offset() {
        let l = parse_lyrics("[offset:+100]\n[00:01.50]你好\n[00:03.00]世界");
        assert_eq!(l.len(), 2);
        assert_eq!(l[0].time_ms, 1600);
        assert_eq!(l[1].time_ms, 3100);
    }

    #[test]
    fn three_layers_and_words() {
        let raw = "[00:10.00]<00:10.00>爱<00:10.50>你\n[00:10.00]ai ni\n[00:10.00]love you\n[00:15.00]下一行";
        let l = parse_lyrics(raw);
        assert_eq!(l.len(), 2);
        assert_eq!(l[0].text, "爱你");
        assert_eq!(l[0].romanization, "ai ni");
        assert_eq!(l[0].translation, "love you");
        assert_eq!(l[0].words.len(), 2);
        assert_eq!(l[0].words[1].0, 10500);
        assert_eq!(l[0].words[1].1, 15000);
    }
}
