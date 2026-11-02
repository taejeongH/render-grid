package io.rendergrid.server.domain.output.repository;

import io.rendergrid.server.domain.output.entity.RenderOutput;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface RenderOutputRepository extends JpaRepository<RenderOutput, Long> {
    Optional<RenderOutput> findByTaskId(Long taskId);
}
