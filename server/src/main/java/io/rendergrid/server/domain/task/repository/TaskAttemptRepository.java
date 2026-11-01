package io.rendergrid.server.domain.task.repository;

import io.rendergrid.server.domain.task.entity.TaskAttempt;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TaskAttemptRepository extends JpaRepository<TaskAttempt, Long> {
}
