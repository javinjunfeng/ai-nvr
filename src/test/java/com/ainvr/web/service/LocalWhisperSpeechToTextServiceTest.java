package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.AudioSettings;
import com.ainvr.store.DataDir;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalWhisperSpeechToTextServiceTest {

    @TempDir
    Path temp;

    @AfterEach
    void cleanup() {
        System.clearProperty("ainvr.data.dir");
        System.clearProperty("ainvr.whisper.cpp");
        DataDir.resetForTest();
    }

    @Test
    void invokesConfiguredWhisperCliAndReturnsTranscript() throws Exception {
        System.setProperty("ainvr.data.dir", temp.toString());
        DataDir.resetForTest();
        Path model = temp.resolve("models/ggml-base.bin");
        Files.createDirectories(model.getParent());
        Files.write(model, new byte[]{1, 2, 3});
        Path cli = temp.resolve("whisper-fake.sh");
        Files.writeString(cli, "#!/bin/sh\n"
                + "out=\"\"\n"
                + "while [ $# -gt 0 ]; do\n"
                + "  if [ \"$1\" = \"-of\" ]; then out=\"$2\"; shift 2; else shift; fi\n"
                + "done\n"
                + "echo '你好世界' > \"${out}.txt\"\n", StandardCharsets.UTF_8);
        assertTrue(cli.toFile().setExecutable(true));
        System.setProperty("ainvr.whisper.cpp", cli.toString());

        AppSettingsStore settings = new AppSettingsStore(temp);
        settings.saveAudioSettings(new AudioSettings(true, true, true, true,
                0.75, 45, 30, "zh", "", 2));
        LocalWhisperSpeechToTextService service = new LocalWhisperSpeechToTextService(settings);

        Map<String, Object> status = service.status();
        assertTrue((Boolean) status.get("ready"), "模型与可执行文件齐备时应就绪");
        assertEquals("ready", status.get("reason"));

        Optional<SpeechToTextService.Transcription> result =
                service.transcribe(new short[16_000], "zh");
        assertTrue(result.isPresent());
        assertEquals("你好世界", result.get().text());
        assertEquals("zh", result.get().language());
    }

    @Test
    void filtersWhisperHallucinationText() {
        assertTrue(LocalWhisperSpeechToTextService.isLikelyHallucination("(字幕by索兰娅)"));
        assertTrue(LocalWhisperSpeechToTextService.isLikelyHallucination("呃呃呃呃呃呃"));
        assertTrue(LocalWhisperSpeechToTextService.isLikelyHallucination("请不吝点赞 订阅 转发"));
        assertTrue(LocalWhisperSpeechToTextService.isLikelyHallucination("thx for watching"));
        assertFalse(LocalWhisperSpeechToTextService.isLikelyHallucination("你好，今天天气不错"));
    }

    @Test
    void reportsExecutorMissingWhenWhisperCliNotFound() {
        System.setProperty("ainvr.data.dir", temp.toString());
        DataDir.resetForTest();
        Path model = temp.resolve("models/ggml-base.bin");
        try {
            Files.createDirectories(model.getParent());
            Files.write(model, new byte[]{1, 2, 3});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        System.setProperty("ainvr.whisper.cpp", temp.resolve("no-such-whisper").toString());
        AppSettingsStore settings = new AppSettingsStore(temp);
        settings.saveAudioSettings(new AudioSettings(true, true, true, true,
                0.75, 45, 30, "auto", "", 2));
        LocalWhisperSpeechToTextService service = new LocalWhisperSpeechToTextService(settings);
        Map<String, Object> status = service.status();
        assertFalse((Boolean) status.get("ready"));
        assertEquals("executor_missing", status.get("reason"));
        assertTrue(service.transcribe(new short[16_000], "auto").isEmpty());
    }
}
