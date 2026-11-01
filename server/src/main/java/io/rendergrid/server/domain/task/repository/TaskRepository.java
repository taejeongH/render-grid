package io.rendergrid.server.domain.task.repository;

import io.rendergrid.server.domain.task.entity.Task;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TaskRepository extends JpaRepository<Task, Long> {
}
