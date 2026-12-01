package interview.guide.modules.interview.service;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.infrastructure.redis.InterviewSessionCache;
import interview.guide.infrastructure.redis.InterviewSessionCache.CachedSession;
import interview.guide.infrastructure.redis.RedisService;
import interview.guide.modules.interview.listener.EvaluateStreamProducer;
import interview.guide.modules.interview.model.CreateInterviewRequest;
import interview.guide.modules.interview.model.InterviewQuestionDTO;
import interview.guide.modules.interview.model.InterviewSessionDTO;
import interview.guide.modules.interview.model.InterviewSessionDTO.SessionStatus;
import interview.guide.modules.interview.model.InterviewSessionEntity;
import interview.guide.modules.interview.model.SubmitAnswerRequest;
import interview.guide.modules.resume.service.ResumePersistenceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("文字面试的创建与进度一致性")
class InterviewSessionIdempotencyTest {

  @Mock
  private InterviewQuestionService questionService;
  @Mock
  private AnswerEvaluationService evaluationService;
  @Mock
  private InterviewPersistenceService persistenceService;
  @Mock
  private InterviewSessionCache sessionCache;
  @Mock
  private EvaluateStreamProducer evaluateStreamProducer;
  @Mock
  private LlmProviderRegistry llmProviderRegistry;
  @Mock
  private RedisService redisService;
  @Mock
  private ResumePersistenceService resumes;

  private ObjectMapper objectMapper;
  private InterviewSessionService service;

  @BeforeEach
  void setUp() {
    objectMapper = new ObjectMapper();
    service = new InterviewSessionService(
        questionService,
        evaluationService,
        persistenceService,
        sessionCache,
        objectMapper,
        evaluateStreamProducer,
        llmProviderRegistry,
        redisService,
        resumes
    );
  }

  private void executeLockedOperation() {
    when(redisService.executeWithLock(anyString(), anyLong(), anyLong(), any(), any()))
        .thenAnswer(invocation -> {
          RedisService.LockedOperation<?> operation = invocation.getArgument(4);
          return operation.execute();
        });
  }

  @Test
  @DisplayName("Redis 结果映射丢失后应从数据库恢复同一会话，不再次调用 LLM")
  void restoresExistingSessionFromDatabaseWhenRedisMappingIsMissing() {
    executeLockedOperation();
    String requestId = "request-20260803";
    String existingSessionId = "existing-session";
    InterviewQuestionDTO question = InterviewQuestionDTO.create(0, "什么是 JVM？", "JVM", "JVM");
    InterviewSessionEntity entity = new InterviewSessionEntity();
    entity.setSessionId(existingSessionId);
    entity.setRequestId(requestId);
    when(redisService.get("interview:create:result:1:" + requestId)).thenReturn(null);
    when(persistenceService.findByRequestId(1L, requestId)).thenReturn(Optional.of(entity));
    CachedSession cached = new CachedSession(
        existingSessionId,
        "",
        null,
        null,
        null,
        List.of(question),
        0,
        SessionStatus.CREATED,
        objectMapper
    );
    when(sessionCache.getSession(1L, existingSessionId)).thenReturn(Optional.of(cached));
    CreateInterviewRequest request = new CreateInterviewRequest(
        "",
        8,
        null,
        true,
        "glm",
        "java-backend",
        "mid",
        null,
        null,
        requestId
    );

    InterviewSessionDTO result = service.createSession(1L, request);

    assertThat(result.sessionId()).isEqualTo(existingSessionId);
    verify(redisService).executeWithLock(
        eq("interview:create:1:" + requestId), anyLong(), anyLong(), any(), any());
    verify(questionService, never()).generateQuestionsBySkill(anyLong(),
        any(), anyString(), anyString(), any(), anyInt(), any(), any(), any());
  }

  @Test
  @DisplayName("会话和简历索引在当前账号缓存命中时直接返回")
  void returnsOwnedCacheHitsWithoutQueryingDatabase() {
    long userId = 2L;
    long resumeId = 42L;
    String sessionId = "cached-session";
    var cached = new CachedSession(sessionId, "", resumeId, null, null,
        List.of(), 0, SessionStatus.IN_PROGRESS, objectMapper);
    when(sessionCache.getSession(userId, sessionId)).thenReturn(Optional.of(cached));
    when(sessionCache.findUnfinishedSessionId(userId, resumeId)).thenReturn(Optional.of(sessionId));

    assertThat(service.getSession(userId, sessionId).sessionId()).isEqualTo(sessionId);
    assertThat(service.findUnfinishedSessionOrThrow(userId, resumeId).sessionId()).isEqualTo(sessionId);
    verifyNoInteractions(persistenceService, resumes);
  }

  @Test
  @DisplayName("没有个人模型时在出题和写入会话前提示配置")
  void rejectsCreationBeforeGeneratingQuestionsWhenModelIsMissing() {
    var request = new CreateInterviewRequest("", 8, null, true,
        null, "java-backend", "mid", null, null, null);
    when(llmProviderRegistry.resolveChatProviderId(2L, null)).thenThrow(
        new BusinessException(ErrorCode.PROVIDER_CONFIG_READ_FAILED, "请先配置模型和 API Key"));

    assertThatThrownBy(() -> service.createSession(2L, request))
        .isInstanceOf(BusinessException.class).hasMessage("请先配置模型和 API Key");
    verifyNoInteractions(questionService, persistenceService, sessionCache, evaluateStreamProducer);
  }

  @Test
  @DisplayName("网页直接提交第一题时，缓存一次写入正式回答、下一题号和进行中状态")
  void submitsFirstAnswerWithoutReadingOrSavingDraft() {
    executeLockedOperation();
    long userId = 1L;
    var first = InterviewQuestionDTO.create(0, "什么是 JVM？", "Java", "Java");
    var second = InterviewQuestionDTO.create(1, "什么是 JIT？", "Java", "Java");
    var session = new CachedSession("sid", "", null, null, null, List.of(first, second),
        0, SessionStatus.CREATED, objectMapper);
    when(sessionCache.getSession(userId, "sid")).thenReturn(Optional.of(session));
    var request = new SubmitAnswerRequest("sid", 0, "正式回答");

    var response = service.submitAnswer(userId, request);

    assertThat(response.currentIndex()).isEqualTo(1);
    var writes = inOrder(sessionCache, persistenceService);
    writes.verify(sessionCache).invalidateProgress(userId, "sid");
    writes.verify(persistenceService).submitAnswer(userId, request, first, 1, false);
    writes.verify(sessionCache).saveProgress(userId, session, List.of(first.withAnswer("正式回答"), second),
        1, SessionStatus.IN_PROGRESS);
    verifyNoInteractions(evaluateStreamProducer);
  }

  @Test
  @DisplayName("恢复已有会话遇到锁超时时，返回原错误并保留原题单")
  void propagatesLockFailureWhenResumingExistingInterview() {
    long userId = 1L;
    var existing = new InterviewSessionEntity();
    existing.setSessionId("sid");
    when(persistenceService.findUnfinishedSession(userId, 7L)).thenReturn(Optional.of(existing));
    var failure = new BusinessException(ErrorCode.INTERNAL_ERROR, "获取锁失败");
    when(redisService.executeWithLock(anyString(), anyLong(), anyLong(), any(), any()))
        .thenThrow(failure);
    var request = new CreateInterviewRequest("", 3, 7L, false, "glm", "java-backend", "mid",
        null, null, null);

    assertThatThrownBy(() -> service.createSession(userId, request)).isSameAs(failure);
    verifyNoInteractions(questionService);
  }

  @Test
  @DisplayName("未传请求编号时，题单写库失败也不能创建仅存在于缓存的面试")
  void requiresDurableQuestionsWithoutRequestId() {
    long userId = 2L;
    var questions = List.of(InterviewQuestionDTO.create(0, "什么是 JVM？", "JVM", "JVM"));
    var request = new CreateInterviewRequest("", 2, null, true, "glm", "java-backend", "mid",
        null, null, null);
    when(llmProviderRegistry.resolveChatProviderId(userId, "glm")).thenReturn("glm");
    when(questionService.generateQuestionsBySkill(anyLong(), any(), anyString(), anyString(), any(), anyInt(), any(), any(), any()))
        .thenReturn(questions);
    when(persistenceService.saveSession(anyLong(), anyString(), any(), anyInt(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("模拟写库失败"));

    assertThatThrownBy(() -> service.createSession(userId, request)).isInstanceOf(BusinessException.class);
    verifyNoInteractions(sessionCache);
  }
}
