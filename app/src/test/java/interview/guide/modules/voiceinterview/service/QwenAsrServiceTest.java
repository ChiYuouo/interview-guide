package interview.guide.modules.voiceinterview.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import interview.guide.modules.llmprovider.service.LlmProviderConfigService;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionEntity;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewSessionRepository;
import java.util.ArrayList;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import java.lang.reflect.Method;
import java.util.function.Consumer;

import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("QwenAsrService Unit Tests")
class QwenAsrServiceTest {

    private QwenAsrService asrService;

    @BeforeEach
    void setUp() {
        VoiceInterviewProperties properties = new VoiceInterviewProperties();
        VoiceInterviewProperties.AsrConfig asr = properties.getQwen().getAsr();
        asr.setUrl("wss://dashscope.aliyuncs.com/api-ws/v1/realtime");
        asr.setModel("qwen3-asr-flash-realtime");
        asr.setApiKey("test-api-key");
        asr.setLanguage("zh");
        asr.setFormat("pcm");
        asr.setSampleRate(16000);
        asr.setEnableTurnDetection(true);
        asr.setTurnDetectionType("server_vad");
        asr.setTurnDetectionThreshold(0.0f);
        asr.setTurnDetectionSilenceDurationMs(400);

        var configs = mock(LlmProviderConfigService.class);
        var sessions = mock(VoiceInterviewSessionRepository.class);
        when(sessions.findById(anyLong())).thenReturn(Optional.of(
                VoiceInterviewSessionEntity.builder().userId(7L).build()));
        when(configs.getAsrRuntimeConfig(7L)).thenReturn(asr);
        asrService = new QwenAsrService(configs, sessions);
    }

    @Test
    @DisplayName("仅配置聊天模型时允许启动，使用实时识别时才提示缺少凭据")
    void reportsMissingKeyOnTranscription() {
        var emptyAsr = new VoiceInterviewProperties.AsrConfig();
        emptyAsr.setApiKey("");
        var configs = mock(LlmProviderConfigService.class);
        var sessions = mock(VoiceInterviewSessionRepository.class);
        when(sessions.findById(99L)).thenReturn(Optional.of(
                VoiceInterviewSessionEntity.builder().userId(7L).build()));
        when(configs.getAsrRuntimeConfig(7L)).thenReturn(emptyAsr);
        var localAsr = new QwenAsrService(configs, sessions);

        var errors = new ArrayList<Throwable>();
        localAsr.startTranscription(99L, text -> {}, errors::add);
        assertEquals(1, errors.size());
        assertInstanceOf(QwenAsrService.MissingApiKeyException.class, errors.getFirst());
        assertTrue(errors.getFirst().getMessage().contains("ASR API Key"));
        assertFalse(localAsr.hasActiveSession(99L));
    }

    @Test
    @DisplayName("Should start transcription and create session")
    void testStartTranscription() throws Exception {
        Long sessionId = 1L;
        AtomicReference<String> resultRef = new AtomicReference<>();
        AtomicReference<Throwable> errorRef = new AtomicReference<>();

        asrService.startTranscription(
            sessionId,
            text -> resultRef.set(text),
            error -> errorRef.set(error)
        );

        // Verify session was created
        assertTrue(asrService.hasActiveSession(sessionId));

        // Cleanup
        asrService.stopTranscription(sessionId);
    }

    @Test
    @DisplayName("Should stop transcription and remove session")
    void testStopTranscription() throws Exception {
        Long sessionId = 2L;
        CountDownLatch latch = new CountDownLatch(1);

        asrService.startTranscription(
            sessionId,
            text -> {},
            error -> latch.countDown()
        );

        assertTrue(asrService.hasActiveSession(sessionId));

        asrService.stopTranscription(sessionId);

        assertFalse(asrService.hasActiveSession(sessionId));
    }

    @Test
    @DisplayName("Should handle multiple concurrent sessions")
    void testMultipleSessions() throws Exception {
        Long session1 = 1L;
        Long session2 = 2L;

        asrService.startTranscription(session1, text -> {}, error -> {});
        asrService.startTranscription(session2, text -> {}, error -> {});

        assertTrue(asrService.hasActiveSession(session1));
        assertTrue(asrService.hasActiveSession(session2));

        asrService.stopTranscription(session1);
        asrService.stopTranscription(session2);

        assertFalse(asrService.hasActiveSession(session1));
        assertFalse(asrService.hasActiveSession(session2));
    }

    @Test
    @DisplayName("Should throw exception when sending audio to non-existent session")
    void testSendAudioToNonExistentSession() {
        byte[] audioData = new byte[1024];

        assertThrows(IllegalStateException.class, () -> {
            asrService.sendAudio(999L, audioData);
        });
    }

    @Test
    @DisplayName("extractTranscriptPayload should concatenate text + stash for partial ASR events")
    void extractTranscriptPayload_textAndStash() {
        JsonObject o = JsonParser.parseString(
                "{\"type\":\"conversation.item.input_audio_transcription.text\",\"text\":\"\",\"stash\":\"北京的\"}"
        ).getAsJsonObject();
        assertEquals("北京的", QwenAsrService.extractTranscriptPayload(o));
    }

    @Test
    @DisplayName("extractTranscriptPayload should merge confirmed prefix and draft suffix")
    void extractTranscriptPayload_mixedPrefixSuffix() {
        JsonObject o = JsonParser.parseString(
                "{\"type\":\"conversation.item.input_audio_transcription.text\",\"text\":\"今天天气不错，\",\"stash\":\"阳光\"}"
        ).getAsJsonObject();
        assertEquals("今天天气不错，阳光", QwenAsrService.extractTranscriptPayload(o));
    }

    @Test
    @DisplayName("Should cleanup resources on destroy")
    void testDestroy() throws Exception {
        // Create multiple sessions
        asrService.startTranscription(1L, text -> {}, error -> {});
        asrService.startTranscription(2L, text -> {}, error -> {});

        // Destroy should cleanup all sessions
        assertDoesNotThrow(() -> asrService.destroy());

        assertFalse(asrService.hasActiveSession(1L));
        assertFalse(asrService.hasActiveSession(2L));
    }

    @Nested
    @DisplayName("ASR 事件日志隐私")
    class EventLogPrivacy {

        private final Logger asrLogger =
                (Logger) LoggerFactory.getLogger(QwenAsrService.class);
        private final ListAppender<ILoggingEvent> appender =
                new ListAppender<>();
        private Level originalLevel;

        @BeforeEach
        void setUpAppender() {
            originalLevel = asrLogger.getLevel();
            asrLogger.setLevel(Level.DEBUG);
            appender.start();
            asrLogger.addAppender(appender);
        }

        @AfterEach
        void detachAppender() {
            asrLogger.setLevel(originalLevel);
            asrLogger.detachAppender(appender);
        }

        private String capturedLogs() {
            StringBuilder sb = new StringBuilder();
            for (ILoggingEvent event : appender.list) {
                sb.append(event.getFormattedMessage()).append('\n');
            }
            return sb.toString();
        }

        private void invokeHandleServerEvent(Long sessionId, JsonObject message) throws Exception {
            Method method = QwenAsrService.class.getDeclaredMethod(
                    "handleServerEvent", Long.class, JsonObject.class,
                    Consumer.class, Consumer.class,
                    Consumer.class);
            method.setAccessible(true);
            method.invoke(asrService, sessionId, message,
                    (Consumer<String>) text -> { },
                    (Consumer<String>) text -> { },
                    (Consumer<Throwable>) error -> { });
        }

        @Test
        @DisplayName("转写完成事件日志不包含转写原文，只记录长度")
        void shouldNotLogTranscriptText() throws Exception {
            String marker = "转写敏感标记MARKER-ASR-4d8e";
            JsonObject message = JsonParser.parseString(
                    "{\"type\":\"conversation.item.input_audio_transcription.completed\","
                            + "\"transcript\":\"" + marker + "\",\"language\":\"zh\"}").getAsJsonObject();

            invokeHandleServerEvent(1L, message);

                assertTrue(capturedLogs().contains("textLength: " + marker.length()));
                assertFalse(capturedLogs().contains(marker));
        }

        @Test
        @DisplayName("转写失败事件日志不包含完整 JSON 消息体")
        void shouldNotLogFailedEventPayload() throws Exception {
            String marker = "失败事件敏感标记MARKER-ASR-FAIL-6a1f";
            JsonObject message = JsonParser.parseString(
                    "{\"type\":\"conversation.item.input_audio_transcription.failed\","
                            + "\"transcript\":\"" + marker + "\"}").getAsJsonObject();

            invokeHandleServerEvent(2L, message);

                assertTrue(capturedLogs().contains("[Session: 2]"));
                assertFalse(capturedLogs().contains(marker));
        }

        @Test
        @DisplayName("未处理转写事件日志只记录事件类型")
        void shouldNotLogUnhandledEventPayload() throws Exception {
            String marker = "未处理事件敏感标记MARKER-ASR-UNHANDLED-77aa";
            JsonObject message = JsonParser.parseString(
                    "{\"type\":\"conversation.item.input_audio_transcription.unknown\","
                            + "\"transcript\":\"" + marker + "\"}").getAsJsonObject();

            invokeHandleServerEvent(3L, message);

                assertTrue(capturedLogs().contains(
                        "conversation.item.input_audio_transcription.unknown"));
                assertFalse(capturedLogs().contains(marker));
        }
    }
}
