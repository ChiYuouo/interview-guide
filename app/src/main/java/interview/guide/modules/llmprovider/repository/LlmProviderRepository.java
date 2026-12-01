package interview.guide.modules.llmprovider.repository;

import interview.guide.modules.llmprovider.model.LlmProviderEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface LlmProviderRepository extends JpaRepository<LlmProviderEntity, LlmProviderEntity.Key> {

  record ClientConfig(String id, String baseUrl, String apiKeyNonce, String apiKeyCiphertext,
      String model, String embeddingModel, Integer embeddingDimensions, boolean supportsEmbedding,
      Double temperature) {}

  @Query("""
      select p.id, p.baseUrl, p.apiKeyNonce, p.apiKeyCiphertext, p.model, p.embeddingModel,
        p.embeddingDimensions, p.supportsEmbedding, p.temperature
      from LlmProviderEntity p where p.userId = :userId and p.id = :id and p.enabled = true
      """)
  Optional<ClientConfig> clientConfig(@Param("userId") Long userId, @Param("id") String id);

  List<LlmProviderEntity> findByUserIdOrderByIdAsc(Long userId);

  Optional<LlmProviderEntity> findByIdAndUserId(String id, Long userId);

  boolean existsByIdAndUserId(String id, Long userId);

  List<LlmProviderEntity> findByUserIdAndEnabledTrueOrderByIdAsc(Long userId);
}
