package devPilot.backend.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import devPilot.backend.entity.IndexStatus;
import devPilot.backend.entity.Repository;

public interface RepositoryRepository extends JpaRepository<Repository, UUID> {

    List<Repository> findByUserIdOrderByFullNameAsc(UUID userId);

    Optional<Repository> findByIdAndUserId(UUID id, UUID userId);

    Optional<Repository> findByUserIdAndGithubRepoId(UUID userId, Long githubRepoId);

    @Modifying
    @Query("""
            UPDATE Repository r
            SET r.indexStatus = :failed,
                r.errorMessage = :message,
                r.updatedAt = :now
            WHERE r.indexStatus = :indexing
            """)
    int markStaleIndexingFailed(
            @Param("indexing") IndexStatus indexing,
            @Param("failed") IndexStatus failed,
            @Param("message") String message,
            @Param("now") Instant now);
}
