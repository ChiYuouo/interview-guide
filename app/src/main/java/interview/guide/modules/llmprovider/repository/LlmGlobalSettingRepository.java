package interview.guide.modules.llmprovider.repository;

import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface LlmGlobalSettingRepository extends JpaRepository<LlmGlobalSettingEntity, Long> {
  @Query("select s.defaultEmbeddingProviderId from LlmGlobalSettingEntity s where s.id = :userId")
  Optional<String> activeEmbeddingProvider(@Param("userId") Long userId);

  @Query("select s.defaultChatProviderId from LlmGlobalSettingEntity s where s.id = :userId")
  Optional<String> activeChatProvider(@Param("userId") Long userId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select s from LlmGlobalSettingEntity s where s.id = :userId")
  Optional<LlmGlobalSettingEntity> lockSettings(@Param("userId") Long userId);

  @Modifying
  @Query(value = "UPDATE llm_global_setting SET embedding_epoch = embedding_epoch + 1 WHERE user_id = :userId", nativeQuery = true)
  void advanceEmbeddingEpoch(@Param("userId") Long userId);

  @Query(value = "select exists(select 1 from vector_store where vector_owner_user_id(metadata::jsonb) = :userId)", nativeQuery = true)
  boolean hasIndexedChunks(@Param("userId") Long userId);
}
