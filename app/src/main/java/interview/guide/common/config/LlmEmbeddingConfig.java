package interview.guide.common.config;

import interview.guide.common.ai.LlmProviderRegistry;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.ai.vectorstore.pgvector.autoconfigure.PgVectorStoreProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration
@EnableConfigurationProperties(PgVectorStoreProperties.class)
@RequiredArgsConstructor
public class LlmEmbeddingConfig {
  private final LlmProviderRegistry registry;
  private final JdbcTemplate jdbcTemplate;
  private final PgVectorStoreProperties properties;

  public VectorStore vectorStoreForUser(Long userId) {
    return PgVectorStore.builder(jdbcTemplate, embeddingModelForUser(userId))
        .schemaName(properties.getSchemaName()).idType(properties.getIdType())
        .vectorTableName(properties.getTableName()).dimensions(properties.getDimensions())
        .distanceType(properties.getDistanceType()).indexType(properties.getIndexType())
        .initializeSchema(false).maxDocumentBatchSize(properties.getMaxDocumentBatchSize()).build();
  }

  public EmbeddingModel embeddingModelForUser(Long userId) {
    return new EmbeddingModel() {
      @Override
      public EmbeddingResponse call(EmbeddingRequest request) {
        return registry.getDefaultEmbeddingModel(userId).call(request);
      }

      @Override
      public List<float[]> embed(List<Document> documents, EmbeddingOptions options, BatchingStrategy batches) {
        var target = registry.getDefaultEmbeddingTarget(userId);
        documents.forEach(doc -> doc.getMetadata().put("embedding_profile", target.profile()));
        return target.model().embed(documents, options, batches);
      }

      @Override
      public float[] embed(Document document) {
        return registry.getDefaultEmbeddingModel(userId).embed(document);
      }
    };
  }
}
