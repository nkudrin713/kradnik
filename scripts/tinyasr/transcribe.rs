use std::{error::Error, fs, fmt::Write};
use tinyasr::{lid, Models, Transcription, Word};

const RATE: usize = 16_000;
const VAD: &str = "/opt/tinyasr/silero_vad.onnx";

fn main() -> Result<(), Box<dyn Error>> {
    let audio: Vec<f32> = fs::read("speech.pcm")?
        .chunks_exact(2)
        .map(|b| i16::from_le_bytes([b[0], b[1]]) as f32 / 32768.0)
        .collect();
    let mut detector = lid::Model::from_bytes(&fs::read("/opt/tinyasr/tinylid.bin")?)?;
    detector.set_vad(&fs::read(VAD)?)?;
    let (lang, _) = detector.detect(&audio, &["ru", "en"]).ok_or("No speech detected")?;
    drop(detector);

    let mut models = Models::load_file("/opt/tinyasr/en-ru-uk.tzf", VAD)?;
    models.set_threads(2);
    let mut file = Transcription::new(&models, &lang, 4)?;
    let mut words = Vec::new();
    for chunk in audio.chunks(RATE) {
        file.push(chunk);
        words.extend(file.by_ref().flatten());
    }
    file.finish();
    words.extend(file.flatten());
    fs::write("speech.srt", subtitles(&words))?;
    Ok(())
}

fn timestamp(seconds: f32) -> String {
    let ms = (seconds * 1000.0).round() as u64;
    format!("{:02}:{:02}:{:02},{:03}", ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000)
}

fn subtitles(mut words: &[Word]) -> String {
    let mut srt = String::new();
    let mut index = 1;
    while let Some(first) = words.first() {
        let mut text = first.text.clone();
        let mut end = first.end;
        words = &words[1..];
        while let Some(next) = words.first() {
            if next.start - end > 0.6 || next.end - first.start > 4.0
                || text.chars().count() + next.text.chars().count() >= 42 {
                break;
            }
            if !next.join {
                text.push(' ');
            }
            text.push_str(&next.text);
            end = next.end;
            words = &words[1..];
        }
        writeln!(srt, "{index}\n{} --> {}\n{text}\n", timestamp(first.start), timestamp(end)).unwrap();
        index += 1;
    }
    srt
}

#[cfg(test)]
mod tests {
    use super::*;

    fn word(text: &str, start: f32, end: f32) -> Word {
        Word { text: text.into(), start, end, join: false }
    }

    #[test]
    fn groups_words_across_buffers_and_breaks_on_pauses() {
        let words = [word("Привет,", 0.12, 0.9), word("мир!", 1.0, 1.5), word("Hello", 2.5, 3.0)];
        assert_eq!(subtitles(&words), "1\n00:00:00,120 --> 00:00:01,500\nПривет, мир!\n\n2\n00:00:02,500 --> 00:00:03,000\nHello\n\n");
        assert!(subtitles(&[]).is_empty());
    }

    #[test]
    fn limits_duration_and_counts_characters_not_bytes() {
        let text = "я".repeat(20);
        let words = [word(&text, 59.0, 60.0), word(&text, 60.0, 61.0), word("да", 61.0, 62.0),
                     word("нет", 62.0, 65.1)];
        let srt = subtitles(&words);
        assert!(srt.contains(&format!("00:00:59,000 --> 00:01:01,000\n{text} {text}")));
        assert_eq!(srt.matches(" --> ").count(), 3);
    }
}
