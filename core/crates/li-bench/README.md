# li-bench：Rust 翻译与语音识别引擎测速工具

`li-bench` 有两种模式：

- 默认模式测**翻译**：用新的 Rust 推理层（`core-llama`，直接调用 llama.cpp 的 C 接口）翻译一组固定的课堂句子；
- `li-bench asr` 测**语音识别**：用 `core-asr`（sherpa-onnx C 接口）先按 App 的设置用 Silero VAD 切句，再用 SenseVoice 逐句识别。

翻译模式逐句报告：

- 读提示词（prefill）用了多少毫秒、每秒多少 token；
- 出译文（decode）每秒多少 token；
- 第一个字出来的时间、整句总时间；
- 多组线程数、两种提示词（Hy-MT2 官方模板 / 旧版自定义系统提示词 +「前文参考」）的对比汇总。

它和 App 用同一份 vendored llama.cpp（带 1.25bit 模型需要的 STQ1_0 内核），所以平板上测出来的数字可以直接和 App 的「线程测速」、诊断日志对照。

## 1. 拿到安卓版程序

**从 CI 下载（推荐）：** 打开 GitHub Actions 里 “Rust Core, Cloud Run & macOS CI” 的最近一次运行，下载 artifact `li-bench-android-arm64`，解压得到一个文件夹，里面有：

- `li-bench`、`run.sh`；
- `libllama.so`、`libggml*.so`（含 dotprod / i8mm / sve 等所有 CPU 变体）、`libc++_shared.so`；
- `libsherpa-onnx-c-api.so`、`libonnxruntime.so`：和 App 里是同一份文件（sherpa-onnx v2.0.1）；
- `silero_vad.onnx`、`test_zh.wav`：App 自带的 VAD 模型和测试录音。

**自己编译：** 需要 Android NDK（CI 用 27.2.12479018）、`rustup target add aarch64-linux-android`、`cargo install cargo-ndk`。

```bash
export ANDROID_NDK_HOME=~/Library/Android/sdk/ndk/27.2.12479018   # 按自己的路径改
./scripts/build_li_bench_android.sh            # 输出到 dist/li-bench-android/
```

## 2. 推到平板上

模型文件在 App 的私有目录里，adb 读不到，需要从电脑再推一份（和 App 下载的是同一个文件）：

- 1.25bit：`tencent/Hy-MT2-1.8B-1.25Bit-GGUF` 里的 `Hy-MT2-1.8B-1.25Bit.gguf`
- Q4：`tencent/Hy-MT2-1.8B-GGUF` 里的 `Hy-MT2-1.8B-Q4_K_M.gguf`
- 语音识别（只测 `asr` 时需要）：`csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17` 里的 `model.int8.onnx` 和 `tokens.txt`，放进同一个文件夹 `sensevoice/`

```bash
adb shell mkdir -p /data/local/tmp/li/sensevoice
adb push li-bench-android-arm64/. /data/local/tmp/li/
adb push Hy-MT2-1.8B-1.25Bit.gguf Hy-MT2-1.8B-Q4_K_M.gguf /data/local/tmp/li/
adb push sensevoice/model.int8.onnx sensevoice/tokens.txt /data/local/tmp/li/sensevoice/
adb shell chmod +x /data/local/tmp/li/li-bench /data/local/tmp/li/run.sh
```

## 3. 跑测速

测试前把 App 退到后台并停止同传，插上电源，屏幕保持常亮，避免降频干扰结果。

```bash
# 1.25bit 和 Q4 各跑一遍：3/4/5 线程 × 两种提示词 × 中英两个方向
adb shell sh /data/local/tmp/li/run.sh \
    --model /data/local/tmp/li/Hy-MT2-1.8B-1.25Bit.gguf \
    --threads 3,4,5 --prompt both --dir both \
    --json /data/local/tmp/li/stq1.json

adb shell sh /data/local/tmp/li/run.sh \
    --model /data/local/tmp/li/Hy-MT2-1.8B-Q4_K_M.gguf \
    --threads 3,4,5 --prompt both --dir both \
    --json /data/local/tmp/li/q4.json

adb pull /data/local/tmp/li/stq1.json /data/local/tmp/li/q4.json .
```

每组配置最后有一行 `SUMMARY`，是这次测速最需要看的数字。

语音识别（默认识别 App 自带的 `test_zh.wav`，也可以用 `--wav` 换成自己录的 16 kHz 课堂录音）：

```bash
adb shell sh /data/local/tmp/li/run.sh asr \
    --sensevoice /data/local/tmp/li/sensevoice --threads 2,3,4 \
    --json /data/local/tmp/li/asr.json
```

每句会打印识别耗时和实时率 `rtf`（处理时间 ÷ 音频时长，小于 1 就比实时快）。`SUMMARY asr` 行是每组线程数的平均值。

常用选项（`--help` 看全部）：

| 选项 | 说明 |
| --- | --- |
| `--threads 3,4,5` | 解码线程数，逗号分隔可一次测多组 |
| `--batch-threads 4,8` | 读提示词用的线程数（默认和 `--threads` 相同） |
| `--prompt official\|legacy\|both` | 官方模板 / 旧版提示词 / 两种都测 |
| `--dir zh-en\|en-zh\|both` | 翻译方向 |
| `--file sentences.txt` | 用自己的句子（每行一句），比如从导出的课堂字幕里挑 |
| `--runs 3` | 整组句子重复跑几遍，取平均更稳 |
| `--gpu-layers 99` | 尝试把模型放到 GPU（只有编译了 GPU 后端时才生效） |
| `--show-template` | 打印实际送进模型的完整提示词 |

## 4. 在电脑上跑

不接平板也能在 Mac / Linux 上跑同一套测试（Mac 上会自动用 Metal）：

```bash
cargo run --release -p li-bench -- --model ~/models/Hy-MT2-1.8B-Q4_K_M.gguf --threads 4,8

# 语音识别需要对应平台的 sherpa-onnx v2.0.1 动态库（官方 Release 里的 *-shared-lib 包）
cargo run --release -p li-bench -- asr --lib-dir ~/sherpa-onnx-v2.0.1-osx-arm64-shared-lib/lib \
    --sensevoice ~/models/sensevoice --wav android/app/src/main/assets/test_zh.wav \
    --vad android/app/src/main/assets/silero_vad.onnx
```
