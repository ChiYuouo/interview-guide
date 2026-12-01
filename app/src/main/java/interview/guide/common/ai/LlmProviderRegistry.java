package interview.guide.common.ai;

import com.openai.client.OpenAIClient;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.config.LlmProviderProperties.AdvisorConfig;
import interview.guide.common.config.LlmProviderProperties.ProviderConfig;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.LlmProviderRepository;
import interview.guide.modules.llmprovider.repository.LlmProviderRepository.ClientConfig;
import interview.guide.modules.llmprovider.service.ApiKeyEncryptionService;
import io.micrometer.observation.ObservationRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.SafeGuardAdvisor;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry for managing and caching LLM providers.
 * Supports dynamic creation of ChatClient based on provider configurations.
 */
@Component
@Slf4j
public class LlmProviderRegistry {

    private final LlmProviderProperties properties;
    // Each request compares its database snapshot before reusing an SDK client. An older
    // transaction may finish later, but cannot supply a client for a different snapshot.
    private final Map<ModelKey, ProviderClients> providers = new ConcurrentHashMap<>();
    private final LlmProviderRepository providerRepository;
    private final LlmGlobalSettingRepository globalSettingRepository;
    private final ApiKeyEncryptionService encryptionService;

    private final ToolCallingManager toolCallingManager;
    private final ObservationRegistry observationRegistry;
    private final ToolCallback interviewSkillsToolCallback;

    @Autowired
    public LlmProviderRegistry(
            LlmProviderProperties properties,
            LlmProviderRepository providerRepository,
            LlmGlobalSettingRepository globalSettingRepository,
            ApiKeyEncryptionService encryptionService,
            @Autowired(required = false) ToolCallingManager toolCallingManager,
            @Autowired(required = false) ObservationRegistry observationRegistry,
            @Autowired(required = false) @Qualifier("interviewSkillsToolCallback") ToolCallback interviewSkillsToolCallback) {
        this.properties = properties;
        this.providerRepository = providerRepository;
        this.globalSettingRepository = globalSettingRepository;
        this.encryptionService = encryptionService;
        this.toolCallingManager = toolCallingManager;
        this.observationRegistry = observationRegistry;
        this.interviewSkillsToolCallback = interviewSkillsToolCallback;
    }

    public LlmProviderRegistry(
            LlmProviderProperties properties,
            ToolCallingManager toolCallingManager,
            ObservationRegistry observationRegistry,
            ToolCallback interviewSkillsToolCallback) {
        this(properties, null, null, null, toolCallingManager, observationRegistry, interviewSkillsToolCallback);
    }

    /**
     * Get a ChatClient for the specified provider ID.
     * If the client is not in the cache, it will be created based on the provider's configuration.
     *
     * @param userId The owning user ID
     * @param providerId The ID of the provider (e.g., "dashscope", "lmstudio")
     * @return A ChatClient instance
     * @throws IllegalArgumentException if the providerId is unknown
     */
    public ChatClient getChatClient(Long userId, String providerId) {
        return clients(userId, providerId).chat(ChatMode.DEFAULT);
    }

    /**
     * Get the default ChatClient based on user's default chat provider.
     *
     * @param userId The owning user ID
     * @return The default ChatClient instance
     */
    public ChatClient getDefaultChatClient(Long userId) {
        return getChatClientOrDefault(userId, null);
    }

    /**
     * 获取默认 Provider 的 Plain ChatClient，当前用于知识库查询。
     * 与 {@link #getDefaultChatClient(Long)} 的区别在于不注册工具回调、ToolCall、Memory 或 Logger Advisor，
     * 仅按配置注册 SafeGuardAdvisor。
     */
    public ChatClient getPlainChatClient(Long userId) {
        return getPlainChatClient(userId, null);
    }

    /**
     * Get a ChatClient for the specified provider, falling back to the default if null, blank, or
     * the legacy "default" alias.
     */
    public ChatClient getChatClientOrDefault(Long userId, String providerId) {
        return getChatClient(userId, resolveProviderId(userId, providerId));
    }

    /**
     * 获取指定 Provider 的 Plain ChatClient，当前用于文字方向题、简历题及知识库面试出题。
     * 不注册工具回调，仅按配置注册 SafeGuardAdvisor，减少工具调用对结构化输出的干扰。
     * 面试评分和简历分析当前仍使用默认类型的 ChatClient；结构化输出不会自动切换为 Plain。
     *
     * @see #getChatClientOrDefault(Long, String)
     * @see #getDefaultChatClient(Long)
     */
    public ChatClient getPlainChatClient(Long userId, String providerId) {
        String id = resolveProviderId(userId, providerId);
        return clients(userId, id).chat(ChatMode.PLAIN);
    }

    /**
     * 获取语音面试专用 ChatClient：SkillsTool + ToolCallAdvisor（流式）。
     * 不加 Memory Advisor（语音面试手动管理对话历史）。
     */
    public ChatClient getVoiceChatClient(Long userId, String providerId) {
        String id = resolveProviderId(userId, providerId);
        return clients(userId, id).chat(ChatMode.VOICE);
    }

    /**
     * 清空缓存，重新加载所有 provider。
     */
    public void reload() {
        int size = providers.size();
        providers.clear();
        log.info("[LlmProviderRegistry] Cache cleared ({} entries). Next access will re-create clients.", size);
    }

    public void reload(Long userId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    invalidateUser(userId);
                }
            });
        } else {
            invalidateUser(userId);
        }
    }

    private void invalidateUser(Long userId) {
        providers.keySet().removeIf(key -> key.userId().equals(userId));
    }

    private ProviderClients clients(Long userId, String id) {
        ModelKey modelKey = new ModelKey(userId, id);
        if (providerRepository == null) {
            return providers.computeIfAbsent(modelKey, key ->
                new ProviderClients(null, loadProviderFromPropertiesOrThrow(key.providerId())));
        }
        ClientConfig row = providerRepository.clientConfig(userId, id)
            .orElseThrow(() -> new BusinessException(ErrorCode.PROVIDER_NOT_FOUND, "个人模型不存在，请前往设置配置模型和 API Key"));
        return providers.compute(modelKey, (key, cached) -> cached != null && row.equals(cached.row)
            ? cached : new ProviderClients(row, snapshot(row)));
    }

    private enum ChatMode { DEFAULT, PLAIN, VOICE }

    private final class ProviderClients {
        private final ClientConfig row;
        private final ProviderSnapshot snapshot;
        private final Map<ChatMode, ChatClient> chats = new EnumMap<>(ChatMode.class);
        private OpenAiChatModel model;
        private EmbeddingModel embedding;

        ProviderClients(ClientConfig row, ProviderSnapshot snapshot) {
            this.row = row;
            this.snapshot = snapshot;
        }

        synchronized ChatClient chat(ChatMode mode) {
            if (model == null) model = buildChatModel(snapshot);
            return chats.computeIfAbsent(mode, value -> switch (value) {
                case DEFAULT -> createChatClient(snapshot.id(), model);
                case PLAIN -> createPlainChatClient(snapshot.id(), model);
                case VOICE -> createVoiceChatClient(snapshot.id(), model);
            });
        }

        synchronized EmbeddingModel embedding() {
            if (embedding == null) embedding = createEmbeddingModel(snapshot);
            return embedding;
        }
    }

    public EmbeddingModel getEmbeddingModel(Long userId, String providerId) {
        return clients(userId, providerId).embedding();
    }

    public record EmbeddingTarget(Map<String, Object> profile, EmbeddingModel model) {}

    public EmbeddingTarget getDefaultEmbeddingTarget(Long userId) {
        String id = resolveDefaultEmbeddingProviderId(userId);
        ProviderClients cached = clients(userId, id);
        EmbeddingModel model = cached.embedding();
        ProviderSnapshot config = cached.snapshot;
        return new EmbeddingTarget(Map.of(
            "provider", id,
            "endpoint", config.baseUrl(),
            "model", config.embeddingModel(),
            "dimensions", resolveEmbeddingDimensions(config.embeddingDimensions())
        ), model);
    }

    public EmbeddingModel getDefaultEmbeddingModel(Long userId) {
        return getEmbeddingModel(userId, resolveDefaultEmbeddingProviderId(userId));
    }

    private ChatClient createChatClient(String providerId, OpenAiChatModel chatModel) {
        ChatClient.Builder builder = ChatClient.builder(chatModel);
        if (interviewSkillsToolCallback != null) {
            builder.defaultTools(interviewSkillsToolCallback);
        }
        List<Advisor> advisors = buildDefaultAdvisors(providerId);
        if (!advisors.isEmpty()) {
            builder.defaultAdvisors(advisors);
            log.info("[LlmProviderRegistry] Applied {} advisors for provider {}", advisors.size(), providerId);
        }

        return builder.build();
    }

    private ChatClient createPlainChatClient(String providerId, OpenAiChatModel chatModel) {
        ChatClient.Builder builder = ChatClient.builder(chatModel);
        buildSafeGuardAdvisor().ifPresent(advisor -> builder.defaultAdvisors(List.of(advisor)));
        log.info("[LlmProviderRegistry] Created plain ChatClient (no tools) for {}", providerId);
        return builder.build();
    }

    private ChatClient createVoiceChatClient(String providerId, OpenAiChatModel chatModel) {
        ChatClient.Builder builder = ChatClient.builder(chatModel);
        if (interviewSkillsToolCallback != null) {
            builder.defaultTools(interviewSkillsToolCallback);
        }
        List<Advisor> advisors = new ArrayList<>();
        if (toolCallingManager != null) {
            advisors.add(buildToolCallAdvisor(true));
        }
        buildSafeGuardAdvisor().ifPresent(advisors::add);
        if (!advisors.isEmpty()) {
            builder.defaultAdvisors(advisors);
        }
        log.info("[LlmProviderRegistry] Created voice ChatClient (SkillsTool + streaming ToolCall) for {}", providerId);
        return builder.build();
    }

    private OpenAiChatModel buildChatModel(ProviderSnapshot config) {
        String providerId = config.id();
        log.info("[LlmProviderRegistry] Building ChatModel - Provider: {}, BaseUrl: {}, Model: {}",
                 providerId, config.baseUrl(), config.model());

        OpenAIClient openAiClient = ApiPathResolver.buildOpenAiClient(config.baseUrl(), config.apiKey());

        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(config.model())
                .temperature(config.temperature() != null ? config.temperature() : 0.2)
                .build();

        return OpenAiChatModel.builder()
            .openAiClient(openAiClient)
            .openAiClientAsync(openAiClient.async())
            .options(options)
            .observationRegistry(observationRegistry != null ? observationRegistry : ObservationRegistry.NOOP)
            .build();
    }

    private EmbeddingModel createEmbeddingModel(ProviderSnapshot config) {
        String providerId = config.id();
        if (!config.supportsEmbedding() || isBlank(config.embeddingModel())) {
            throw new BusinessException(ErrorCode.PROVIDER_CONFIG_READ_FAILED,
                "Provider '" + providerId + "' 未配置可用的 Embedding 模型，无法执行知识库向量化");
        }
        // 模型名和自定义别名不能证明能力；实际支持情况由 Embedding 接口确认。
        log.info("[LlmProviderRegistry] Building EmbeddingModel - Provider: {}, BaseUrl: {}, Model: {}",
            providerId, config.baseUrl(), config.embeddingModel());

        OpenAIClient openAiClient = ApiPathResolver.buildOpenAiClient(config.baseUrl(), config.apiKey());
        OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
            .model(config.embeddingModel())
            .dimensions(resolveEmbeddingDimensions(config.embeddingDimensions()))
            .build();

        return OpenAiEmbeddingModel.builder()
            .openAiClient(openAiClient)
            .metadataMode(MetadataMode.NONE)
            .options(options)
            .observationRegistry(observationRegistry != null ? observationRegistry : ObservationRegistry.NOOP)
            .build();
    }

    private List<Advisor> buildDefaultAdvisors(String providerId) {
        AdvisorConfig config = properties.getAdvisors();
        if (config == null || !config.isEnabled()) {
            return List.of();
        }

        List<Advisor> advisors = new ArrayList<>();

        if (config.isToolCallEnabled()) {
            if (toolCallingManager != null) {
                advisors.add(buildToolCallAdvisor(config.isToolCallConversationHistoryEnabled()));
            } else {
                log.warn("[LlmProviderRegistry] ToolCallAdvisor skipped: ToolCallingManager unavailable, provider={}", providerId);
            }
        }

        if (config.isMessageChatMemoryEnabled()) {
            int maxMessages = Math.max(20, config.getMessageChatMemoryMaxMessages());
            MessageChatMemoryAdvisor memoryAdvisor = MessageChatMemoryAdvisor.builder(
                MessageWindowChatMemory.builder()
                    .maxMessages(maxMessages)
                    .build()
            ).build();
            advisors.add(memoryAdvisor);
        }

        if (config.isSimpleLoggerEnabled()) {
            advisors.add(new SimpleLoggerAdvisor());
        }

        buildSafeGuardAdvisor().ifPresent(advisors::add);

        return advisors;
    }

    private ToolCallingAdvisor buildToolCallAdvisor(boolean conversationHistoryEnabled) {
        return ToolCallingAdvisor.builder()
            .toolCallingManager(toolCallingManager)
            .conversationHistoryEnabled(conversationHistoryEnabled)
            .build();
    }

    private Optional<SafeGuardAdvisor> buildSafeGuardAdvisor() {
        AdvisorConfig config = properties.getAdvisors();
        if (config == null || !config.isSafeguardEnabled()) {
            return Optional.empty();
        }
        SafeGuardAdvisor advisor = SafeGuardAdvisor.builder()
            .sensitiveWords(config.getSafeguardWords())
            .failureResponse("抱歉，我只能协助面试相关的任务。")
            .order(100)
            .build();
        return Optional.of(advisor);
    }

    public String resolveChatProviderId(Long userId, String providerId) {
        String id = resolveProviderId(userId, providerId);
        clients(userId, id);
        return id;
    }

    private String resolveProviderId(Long userId, String providerId) {
        if (providerId == null || providerId.isBlank() || "default".equalsIgnoreCase(providerId.trim())) {
            return resolveDefaultChatProviderId(userId);
        }
        return providerId;
    }

    private String resolveDefaultChatProviderId(Long userId) {
        if (globalSettingRepository == null) {
            return properties.getDefaultProvider();
        }
        return globalSettingRepository.findById(userId)
            .map(LlmGlobalSettingEntity::getDefaultChatProviderId)
            .filter(id -> !isBlank(id))
            .orElseThrow(() -> new BusinessException(ErrorCode.PROVIDER_CONFIG_READ_FAILED,
                "请先配置模型和 API Key"));
    }

    private String resolveDefaultEmbeddingProviderId(Long userId) {
        if (globalSettingRepository == null) {
            return !isBlank(properties.getDefaultEmbeddingProvider())
                ? properties.getDefaultEmbeddingProvider()
                : properties.getDefaultProvider();
        }
        return globalSettingRepository.findById(userId)
            .map(LlmGlobalSettingEntity::getDefaultEmbeddingProviderId)
            .filter(id -> !isBlank(id))
            .orElseThrow(() -> new BusinessException(ErrorCode.PROVIDER_CONFIG_READ_FAILED,
                "请先配置向量模型和 API Key"));
    }

    private ProviderSnapshot snapshot(ClientConfig entity) {
        if (entity.apiKeyCiphertext() == null || entity.apiKeyCiphertext().isBlank()) {
            throw new BusinessException(ErrorCode.PROVIDER_CONFIG_READ_FAILED, "请先配置模型和 API Key");
        }
        String apiKey = encryptionService.decrypt(entity.apiKeyNonce(), entity.apiKeyCiphertext());
        if (isBlank(apiKey)) {
            throw new BusinessException(ErrorCode.PROVIDER_CONFIG_READ_FAILED, "请先配置模型和 API Key");
        }
        return new ProviderSnapshot(
            entity.id(),
            entity.baseUrl(),
            apiKey,
            entity.model(),
            entity.embeddingModel(),
            entity.embeddingDimensions(),
            entity.supportsEmbedding(),
            entity.temperature()
        );
    }

    private ProviderSnapshot loadProviderFromPropertiesOrThrow(String providerId) {
        ProviderConfig config = properties.getProviders().get(providerId);
        if (config == null) {
            log.error("[LlmProviderRegistry] Provider config not found: {}", providerId);
            throw new IllegalArgumentException("Unknown LLM provider: " + providerId);
        }
        boolean supportsEmbedding = Boolean.TRUE.equals(config.getSupportsEmbedding())
            || !isBlank(config.getEmbeddingModel());
        return new ProviderSnapshot(
            providerId,
            config.getBaseUrl(),
            config.getApiKey(),
            config.getModel(),
            config.getEmbeddingModel(),
            config.getEmbeddingDimensions(),
            supportsEmbedding,
            config.getTemperature()
        );
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private Integer resolveEmbeddingDimensions(Integer configuredDimensions) {
        if (configuredDimensions != null && configuredDimensions > 0) {
            return configuredDimensions;
        }
        return properties.getEmbeddingDimensions();
    }

    private record ModelKey(Long userId, String providerId) {}

    private record ProviderSnapshot(
        String id,
        String baseUrl,
        String apiKey,
        String model,
        String embeddingModel,
        Integer embeddingDimensions,
        boolean supportsEmbedding,
        Double temperature
    ) {
    }
}
