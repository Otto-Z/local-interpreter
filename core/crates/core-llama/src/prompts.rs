//! Model-specific prompt builders.
//!
//! Hy-MT2 has no system prompt; it expects a single user message in one of the official templates
//! from <https://github.com/Tencent-Hunyuan/Hy-MT2> (README, "Prompt Templates"). Using them instead of a
//! custom system prompt plus "previous sentence" context is what the 2026-12-09 tablet run measured
//! as both faster (shorter prefill) and free of re-translating the previous sentence.

/// A glossary pair passed to the model as a terminology hint.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Term {
    pub source: String,
    pub target: String,
}

/// `(code, Chinese name, English name)` as listed in the Hy-MT2 README language table.
const LANGUAGES: &[(&str, &str, &str)] = &[
    ("zh", "中文", "Chinese"),
    ("en", "英语", "English"),
    ("fr", "法语", "French"),
    ("pt", "葡萄牙语", "Portuguese"),
    ("es", "西班牙语", "Spanish"),
    ("ja", "日语", "Japanese"),
    ("tr", "土耳其语", "Turkish"),
    ("ru", "俄语", "Russian"),
    ("ar", "阿拉伯语", "Arabic"),
    ("ko", "韩语", "Korean"),
    ("th", "泰语", "Thai"),
    ("it", "意大利语", "Italian"),
    ("de", "德语", "German"),
    ("vi", "越南语", "Vietnamese"),
    ("ms", "马来语", "Malay"),
    ("id", "印尼语", "Indonesian"),
    ("tl", "菲律宾语", "Filipino"),
    ("hi", "印地语", "Hindi"),
    ("zh-hant", "繁体中文", "Traditional Chinese"),
    ("pl", "波兰语", "Polish"),
    ("cs", "捷克语", "Czech"),
    ("nl", "荷兰语", "Dutch"),
    ("km", "高棉语", "Khmer"),
    ("my", "缅甸语", "Burmese"),
    ("fa", "波斯语", "Persian"),
    ("gu", "古吉拉特语", "Gujarati"),
    ("ur", "乌尔都语", "Urdu"),
    ("te", "泰卢固语", "Telugu"),
    ("mr", "马拉地语", "Marathi"),
    ("he", "希伯来语", "Hebrew"),
    ("bn", "孟加拉语", "Bengali"),
    ("ta", "泰米尔语", "Tamil"),
    ("uk", "乌克兰语", "Ukrainian"),
    ("bo", "藏语", "Tibetan"),
    ("kk", "哈萨克语", "Kazakh"),
    ("mn", "蒙古语", "Mongolian"),
    ("ug", "维吾尔语", "Uyghur"),
    ("yue", "粤语", "Cantonese"),
];

fn normalize(code: &str) -> String {
    let c = code.trim().to_ascii_lowercase().replace('_', "-");
    match c.as_str() {
        "zh-cn" | "zh-hans" | "zh-sg" | "cmn" => "zh".into(),
        "zh-tw" | "zh-hk" | "zh-mo" => "zh-hant".into(),
        "fil" => "tl".into(),
        "iw" => "he".into(),
        "in" => "id".into(),
        _ => c,
    }
}

fn lookup(code: &str) -> Option<&'static (&'static str, &'static str, &'static str)> {
    let c = normalize(code);
    LANGUAGES.iter().find(|(k, _, _)| *k == c).or_else(|| {
        // "en-us" -> "en", "pt-br" -> "pt"
        let base = c.split('-').next().unwrap_or("");
        LANGUAGES.iter().find(|(k, _, _)| *k == base)
    })
}

/// Chinese language name used inside the Chinese template (e.g. `en` -> `英语`).
pub fn hy_mt2_language_zh(code: &str) -> &'static str {
    lookup(code).map(|l| l.1).unwrap_or("英语")
}

/// English language name used inside the English template (e.g. `zh` -> `Chinese`).
pub fn hy_mt2_language_en(code: &str) -> &'static str {
    lookup(code).map(|l| l.2).unwrap_or("English")
}

fn is_chinese(code: &str) -> bool {
    matches!(normalize(code).as_str(), "zh" | "zh-hant" | "yue")
}

/// Builds the single user message for Hy-MT2 (the chat template wraps it).
///
/// The Chinese template is used whenever Chinese is on either side, as the official ZH<=>XX
/// examples do; other pairs use the English template. Glossary terms use the official
/// "terminology" variant; blank or duplicate pairs are skipped.
pub fn hy_mt2_translation(
    source_text: &str,
    src_lang: &str,
    target_lang: &str,
    terms: &[Term],
) -> String {
    let chinese = is_chinese(src_lang) || is_chinese(target_lang);
    let mut seen = std::collections::HashSet::new();
    let terms: Vec<&Term> = terms
        .iter()
        .filter(|t| !t.source.trim().is_empty() && !t.target.trim().is_empty())
        .filter(|t| seen.insert(t.source.trim().to_owned()))
        .collect();

    let mut out = String::new();
    if chinese {
        if !terms.is_empty() {
            out.push_str("参考下面的翻译：\n");
            for t in &terms {
                out.push_str(t.source.trim());
                out.push_str(" 翻译成 ");
                out.push_str(t.target.trim());
                out.push('\n');
            }
        }
        out.push_str("将以下文本翻译为");
        out.push_str(hy_mt2_language_zh(target_lang));
        out.push_str("，注意只需要输出翻译后的结果，不要额外解释：\n\n");
    } else {
        if !terms.is_empty() {
            out.push_str("Reference the following translations:\n");
            for t in &terms {
                out.push_str(t.source.trim());
                out.push_str(" translates to ");
                out.push_str(t.target.trim());
                out.push('\n');
            }
            out.push('\n');
            out.push_str("Translate the following text into ");
            out.push_str(hy_mt2_language_en(target_lang));
            out.push_str(". Note that you must ONLY output the translated result without any additional explanation:\n\n");
        } else {
            out.push_str("Translate the following text into ");
            out.push_str(hy_mt2_language_en(target_lang));
            out.push_str(". Note that you should only output the translated result without any additional explanation:\n\n");
        }
    }
    out.push_str(source_text.trim());
    out
}

/// Most glossary pairs put into one prompt (as the app).
pub const MAX_TERMS: usize = 8;

/// The glossary pairs that occur in `text`, at most [`MAX_TERMS`], in glossary order (port of the
/// app's `HyMt2Prompt.termsFor`).
///
/// A course glossary is written in the course's language; when the translation runs the other
/// way (the text holds the translation), the pair is turned around. Matching ignores case, and
/// one-character entries are ignored because they match almost anywhere.
pub fn terms_in(text: &str, glossary: &[Term]) -> Vec<Term> {
    if text.trim().is_empty() {
        return Vec::new();
    }
    let hay = text.to_lowercase();
    let found = |s: &str| s.chars().count() >= 2 && hay.contains(&s.to_lowercase());
    let mut out = Vec::new();
    for t in glossary {
        let (source, target) = (t.source.trim(), t.target.trim());
        if source.is_empty() || target.is_empty() {
            continue;
        }
        if found(source) {
            out.push(Term {
                source: source.to_owned(),
                target: target.to_owned(),
            });
        } else if found(target) {
            out.push(Term {
                source: target.to_owned(),
                target: source.to_owned(),
            });
        }
        if out.len() >= MAX_TERMS {
            break;
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn term(s: &str, t: &str) -> Term {
        Term {
            source: s.into(),
            target: t.into(),
        }
    }

    #[test]
    fn terms_in_picks_pairs_found_in_the_text() {
        let glossary = vec![
            term("梯度下降", "gradient descent"),
            term("损失函数", "loss function"),
            term("x", "叉"),
            term(" ", "空"),
        ];
        assert_eq!(
            terms_in("用梯度下降最小化", &glossary),
            vec![term("梯度下降", "gradient descent")]
        );
        // The other direction: the text holds the translation, so the pair is turned around.
        assert_eq!(
            terms_in("Minimise the Loss Function by gradient descent", &glossary),
            vec![
                term("gradient descent", "梯度下降"),
                term("loss function", "损失函数")
            ]
        );
        assert!(terms_in("x marks the spot", &glossary).is_empty());
        assert!(terms_in("  ", &glossary).is_empty());
        let many: Vec<Term> = (0..12).map(|i| term(&format!("词{i}"), "w")).collect();
        let text: String = (0..12).map(|i| format!("词{i} ")).collect();
        assert_eq!(terms_in(&text, &many).len(), MAX_TERMS);
    }

    #[test]
    fn chinese_default_template() {
        assert_eq!(
            hy_mt2_translation("今天天气真好。", "zh", "en", &[]),
            "将以下文本翻译为英语，注意只需要输出翻译后的结果，不要额外解释：\n\n今天天气真好。"
        );
        assert_eq!(
            hy_mt2_translation(" Hello. ", "en", "zh", &[]),
            "将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释：\n\nHello."
        );
    }

    #[test]
    fn english_template_for_non_chinese_pairs() {
        assert_eq!(
            hy_mt2_translation("Bonjour", "fr", "en-US", &[]),
            "Translate the following text into English. Note that you should only output the translated result without any additional explanation:\n\nBonjour"
        );
    }

    #[test]
    fn terminology_variant_skips_blank_and_duplicate_terms() {
        let terms = vec![
            Term {
                source: "梯度下降".into(),
                target: "gradient descent".into(),
            },
            Term {
                source: "梯度下降".into(),
                target: "GD".into(),
            },
            Term {
                source: " ".into(),
                target: "x".into(),
            },
            Term {
                source: "损失函数".into(),
                target: "loss function".into(),
            },
        ];
        assert_eq!(
            hy_mt2_translation("用梯度下降最小化损失函数", "zh", "en", &terms),
            "参考下面的翻译：\n梯度下降 翻译成 gradient descent\n损失函数 翻译成 loss function\n将以下文本翻译为英语，注意只需要输出翻译后的结果，不要额外解释：\n\n用梯度下降最小化损失函数"
        );
    }

    #[test]
    fn language_names() {
        assert_eq!(hy_mt2_language_zh("zh-TW"), "繁体中文");
        assert_eq!(hy_mt2_language_zh("ja"), "日语");
        assert_eq!(hy_mt2_language_en("pt_BR"), "Portuguese");
        assert_eq!(hy_mt2_language_en("xx"), "English");
    }
}
