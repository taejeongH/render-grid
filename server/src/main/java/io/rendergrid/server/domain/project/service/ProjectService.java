package io.rendergrid.server.domain.project.service;

import io.rendergrid.server.domain.project.dto.ProjectResponse;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.exception.ProjectException;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
public class ProjectService {
    private final ProjectRepository projects;
    private final ProjectStorage storage;
    private final TransactionTemplate transaction;

    public ProjectService(ProjectRepository projects, ProjectStorage storage, PlatformTransactionManager manager) {
        this.projects = projects;
        this.storage = storage;
        this.transaction = new TransactionTemplate(manager);
    }

    public ProjectResponse upload(MultipartFile file) throws IOException {
        String name = file.getOriginalFilename();
        if (name == null) throw ProjectException.invalid("업로드 파일 이름이 필요합니다.");
        name = name.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        if (name.isBlank() || name.length() > 255 || name.chars().anyMatch(c -> c < 32)
                || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) {
            throw ProjectException.invalid("255자 이하의 .zip 파일 이름을 사용해야 합니다.");
        }
        var stored = storage.store(file);
        String projectName = name;
        try {
            // 파일 검증 이후에만 등록하고 DB 커밋 실패까지 감지해 생성 파일을 정리한다.
            Project project = transaction.execute(status -> projects.saveAndFlush(
                    new Project(projectName, stored.archivePath(), Instant.now())));
            return new ProjectResponse(project.getId(), project.getName(), stored.blendFiles(), project.getCreatedAt());
        } catch (RuntimeException | Error failure) {
            storage.discard(stored.archivePath(), failure);
            throw failure;
        }
    }

    public List<ProjectResponse> list() throws IOException {
        List<ProjectResponse> result = new ArrayList<>();
        for (Project project : projects.findAll(Sort.by(Sort.Direction.DESC, "id"))) result.add(response(project));
        return result;
    }

    public ProjectResponse detail(long id) throws IOException {
        return response(find(id));
    }

    public record Archive(Path path, String name) {}

    public Archive archive(long id) throws IOException {
        Project project = find(id);
        return new Archive(storage.archive(project.getArchivePath()), project.getName());
    }

    private Project find(long id) {
        return projects.findById(id).orElseThrow(() -> new ProjectException(HttpStatus.NOT_FOUND,
                "PROJECT_NOT_FOUND", "프로젝트를 찾을 수 없습니다."));
    }

    private ProjectResponse response(Project project) throws IOException {
        return new ProjectResponse(project.getId(), project.getName(), storage.blendFiles(project.getArchivePath()),
                project.getCreatedAt());
    }
}
