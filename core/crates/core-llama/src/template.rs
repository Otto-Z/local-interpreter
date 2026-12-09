//! Chat prompt formatting.
//!
//! GGUF files carry the model's Hugging Face chat template (Jinja). Rendering it with minijinja the
//! way `transformers` does (`trim_blocks` + `lstrip_blocks`, python string methods) gives the exact
//! prompt the model was trained on, which is what the Android JNI build got from llama.cpp's
//! `common_chat_templates`. If the template cannot be rendered we fall back to llama.cpp's built-in
//! template detection, and finally to ChatML.

use minijinja::{context, Environment, Error, ErrorKind, Value};
use serde::Serialize;

/// How a prompt was formatted; decides whether llama.cpp should add BOS while tokenizing.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PromptFormat {
    /// Rendered from the GGUF's Jinja template. The template places BOS itself if it wants one.
    Jinja,
    /// llama.cpp's built-in template (`llama_chat_apply_template`), detected from the template text.
    Builtin,
    /// Hard-coded ChatML fallback.
    ChatMl,
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct Message<'a> {
    pub role: &'a str,
    pub content: &'a str,
}

pub(crate) struct JinjaTemplate {
    env: Environment<'static>,
    bos: String,
    eos: String,
}

impl JinjaTemplate {
    pub fn new(source: &str, bos: &str, eos: &str) -> Result<Self, Error> {
        let mut env = Environment::new();
        env.set_trim_blocks(true);
        env.set_lstrip_blocks(true);
        env.set_unknown_method_callback(minijinja_contrib::pycompat::unknown_method_callback);
        env.add_function("raise_exception", |msg: String| -> Result<Value, Error> {
            Err(Error::new(ErrorKind::InvalidOperation, msg))
        });
        // Some templates print today's date; an empty string keeps them renderable offline and
        // deterministic (and keeps the prompt prefix stable for KV-cache reuse).
        env.add_function("strftime_now", |_fmt: String| String::new());
        env.add_template_owned("chat", source.to_owned())?;
        // Render once so a template that only fails at render time is rejected at load time.
        let this = Self {
            env,
            bos: bos.to_owned(),
            eos: eos.to_owned(),
        };
        this.render(&[Message {
            role: "user",
            content: "ping",
        }])?;
        Ok(this)
    }

    pub fn render(&self, messages: &[Message<'_>]) -> Result<String, Error> {
        let tmpl = self.env.get_template("chat")?;
        tmpl.render(context! {
            messages => messages,
            add_generation_prompt => true,
            bos_token => self.bos.as_str(),
            eos_token => self.eos.as_str(),
            enable_thinking => false,
        })
    }
}

pub(crate) fn chatml(messages: &[Message<'_>]) -> String {
    let mut out = String::new();
    for m in messages {
        out.push_str("<|im_start|>");
        out.push_str(m.role);
        out.push('\n');
        out.push_str(m.content);
        out.push_str("<|im_end|>\n");
    }
    out.push_str("<|im_start|>assistant\n");
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    // Trimmed-down shape of a Qwen-style template: loops, conditionals, string methods.
    const QWEN_LIKE: &str = "{%- for message in messages %}\n    {%- if message.role == 'system' %}\n{{- '<|im_start|>system\\n' + message.content.strip() + '<|im_end|>\\n' }}\n    {%- else %}\n{{- '<|im_start|>' + message.role + '\\n' + message.content + '<|im_end|>\\n' }}\n    {%- endif %}\n{%- endfor %}\n{%- if add_generation_prompt %}\n{{- '<|im_start|>assistant\\n' }}\n{%- endif %}\n";

    #[test]
    fn renders_hf_style_template() {
        let t = JinjaTemplate::new(QWEN_LIKE, "", "<|im_end|>").unwrap();
        let out = t
            .render(&[
                Message {
                    role: "system",
                    content: "  sys  ",
                },
                Message {
                    role: "user",
                    content: "你好",
                },
            ])
            .unwrap();
        assert_eq!(
            out,
            "<|im_start|>system\nsys<|im_end|>\n<|im_start|>user\n你好<|im_end|>\n<|im_start|>assistant\n"
        );
    }

    #[test]
    fn bos_token_variable_is_available() {
        let t = JinjaTemplate::new(
            "{{ bos_token }}{% for m in messages %}<u>{{ m.content }}{% endfor %}<a>",
            "<s>",
            "</s>",
        )
        .unwrap();
        assert_eq!(
            t.render(&[Message {
                role: "user",
                content: "x"
            }])
            .unwrap(),
            "<s><u>x<a>"
        );
    }

    #[test]
    fn raise_exception_fails_the_render() {
        let src = "{% if messages[0].role != 'user' %}{{ raise_exception('bad') }}{% endif %}ok";
        let t = JinjaTemplate::new(src, "", "").unwrap();
        assert!(t
            .render(&[Message {
                role: "assistant",
                content: "x"
            }])
            .is_err());
    }

    #[test]
    fn chatml_fallback() {
        assert_eq!(
            chatml(&[Message {
                role: "user",
                content: "hi"
            }]),
            "<|im_start|>user\nhi<|im_end|>\n<|im_start|>assistant\n"
        );
    }
}
