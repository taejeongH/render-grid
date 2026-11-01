package io.rendergrid.server.domain.output.repository;

import io.rendergrid.server.domain.output.entity.RenderOutput;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RenderOutputRepository extends JpaRepository<RenderOutput, Long> {
}
