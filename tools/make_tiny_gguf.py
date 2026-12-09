#!/usr/bin/env python3
"""Writes a tiny random-weight Qwen2 GGUF for engine tests (no download needed).

It reuses the tokenizer and chat template from llama.cpp's bundled vocab file
(models/ggml-vocab-qwen2.gguf), so tokenization, the Jinja chat template, BOS/EOS handling and
Chinese text behave like a real Qwen model; the output text itself is meaningless.

    python3 tools/make_tiny_gguf.py /tmp/tiny-qwen2.gguf

Needs numpy. Uses the vendored gguf-py, so no pip install of `gguf` is required.
"""

import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LLAMA = ROOT / "android" / "vendor" / "llama.cpp"
sys.path.insert(0, str(LLAMA / "gguf-py"))

import numpy as np  # noqa: E402
import gguf  # noqa: E402

N_EMBD = 64
N_FF = 128
N_HEAD = 4
N_HEAD_KV = 2
N_LAYER = 2
N_CTX = 4096


def main() -> None:
    out = Path(sys.argv[1] if len(sys.argv) > 1 else "tiny-qwen2.gguf")
    vocab = gguf.GGUFReader(str(LLAMA / "models" / "ggml-vocab-qwen2.gguf"))
    fields = vocab.fields

    tokens = [bytes(fields["tokenizer.ggml.tokens"].parts[i]).decode("utf-8", "replace")
              for i in fields["tokenizer.ggml.tokens"].data]
    token_types = [int(fields["tokenizer.ggml.token_type"].parts[i][0])
                   for i in fields["tokenizer.ggml.token_type"].data]
    merges = [bytes(fields["tokenizer.ggml.merges"].parts[i]).decode("utf-8", "replace")
              for i in fields["tokenizer.ggml.merges"].data]
    n_vocab = len(tokens)

    w = gguf.GGUFWriter(str(out), "qwen2")
    w.add_name("tiny-qwen2-test")
    w.add_block_count(N_LAYER)
    w.add_context_length(N_CTX)
    w.add_embedding_length(N_EMBD)
    w.add_feed_forward_length(N_FF)
    w.add_head_count(N_HEAD)
    w.add_head_count_kv(N_HEAD_KV)
    w.add_rope_freq_base(1_000_000.0)
    w.add_layer_norm_rms_eps(1e-6)
    w.add_file_type(gguf.LlamaFileType.ALL_F32)

    w.add_tokenizer_model("gpt2")
    w.add_tokenizer_pre("qwen2")
    w.add_token_list(tokens)
    w.add_token_types(token_types)
    w.add_token_merges(merges)
    w.add_eos_token_id(int(fields["tokenizer.ggml.eos_token_id"].contents()))
    w.add_bos_token_id(int(fields["tokenizer.ggml.bos_token_id"].contents()))
    w.add_pad_token_id(int(fields["tokenizer.ggml.padding_token_id"].contents()))
    w.add_add_bos_token(False)
    w.add_chat_template(fields["tokenizer.chat_template"].contents())

    rng = np.random.default_rng(1234)

    def rand(*shape: int) -> np.ndarray:
        return (rng.standard_normal(shape) * 0.02).astype(np.float32)

    n_embd_kv = N_EMBD // N_HEAD * N_HEAD_KV
    w.add_tensor("token_embd.weight", rand(n_vocab, N_EMBD))
    w.add_tensor("output_norm.weight", np.ones(N_EMBD, dtype=np.float32))
    for i in range(N_LAYER):
        p = f"blk.{i}."
        w.add_tensor(p + "attn_norm.weight", np.ones(N_EMBD, dtype=np.float32))
        w.add_tensor(p + "attn_q.weight", rand(N_EMBD, N_EMBD))
        w.add_tensor(p + "attn_q.bias", np.zeros(N_EMBD, dtype=np.float32))
        w.add_tensor(p + "attn_k.weight", rand(n_embd_kv, N_EMBD))
        w.add_tensor(p + "attn_k.bias", np.zeros(n_embd_kv, dtype=np.float32))
        w.add_tensor(p + "attn_v.weight", rand(n_embd_kv, N_EMBD))
        w.add_tensor(p + "attn_v.bias", np.zeros(n_embd_kv, dtype=np.float32))
        w.add_tensor(p + "attn_output.weight", rand(N_EMBD, N_EMBD))
        w.add_tensor(p + "ffn_norm.weight", np.ones(N_EMBD, dtype=np.float32))
        w.add_tensor(p + "ffn_gate.weight", rand(N_FF, N_EMBD))
        w.add_tensor(p + "ffn_up.weight", rand(N_FF, N_EMBD))
        w.add_tensor(p + "ffn_down.weight", rand(N_EMBD, N_FF))

    w.write_header_to_file()
    w.write_kv_data_to_file()
    w.write_tensors_to_file()
    w.close()
    print(f"wrote {out} ({out.stat().st_size / 1e6:.1f} MB, vocab {n_vocab})")


if __name__ == "__main__":
    main()
