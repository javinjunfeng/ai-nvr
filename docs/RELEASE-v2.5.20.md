# aiNVR v2.5.20 —— 修复实时预览 Opus 音频无法解码导致无字幕

本版可直接覆盖升级，配置、账号、录像与事件数据全部保留。

## 根因

线上直播音频包为 Opus（codec=1032），`AudioDecoder` 之前只支持 PCM/G.711，Opus 分支直接返回空数组，导致音频分析：
- 音频包数持续增长但 `emptyDecode` 等于全部包数；
- `decodedSamples=0`，没有音频窗口、没有人声分段、没有 whisper 转写、没有字幕。

## 更新内容

- 新增 `OpusAudioDecoder`：使用内置 FFmpeg Opus 解码器把 48kHz 立体声 Opus 解码为 16kHz 单声道 PCM，供音频分析/字幕/音频事件链路使用。
- 音频分析按设备复用 Opus 解码器，退订时释放；保留诊断计数便于确认解码与转写状态。
- 新增 Opus 解码器初始化与异常包安全测试。

## 验证方式

部署后 `/api/audio/config` 的 `status.diagnostics` 应显示：
- `audioPackets` 增长
- `emptyDecode` 不再随包增长
- `decodedSamples` 增长
- 有声音时 `voicedPackets`、`speechSubmitted` 增长，`asrStatus.invokeCount/successCount` 增长
- 实时预览底部出现字幕叠加
