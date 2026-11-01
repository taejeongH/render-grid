package io.rendergrid.server.domain.project.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.project.dto.ProjectArchiveFile;
import io.rendergrid.server.domain.project.dto.ProjectBlendFile;
import io.rendergrid.server.domain.project.dto.ProjectResponse;
import io.rendergrid.server.domain.project.dto.StoredProjectFiles;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import static io.rendergrid.server.domain.project.exception.ProjectErrorCode.*;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
public class ProjectService {
    private final ProjectRepository projectRepository;
    private final ProjectStorage projectStorage;
    private final TransactionTemplate transactionTemplate;

    public ProjectService(ProjectRepository projectRepository, ProjectStorage projectStorage,
                          PlatformTransactionManager transactionManager) {
        this.projectRepository = projectRepository;
        this.projectStorage = projectStorage;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public ProjectResponse uploadProject(MultipartFile multipartFile) throws IOException {
        String fileName = multipartFile.getOriginalFilename();
        if (fileName == null) throw new BusinessException(PROJECT_FILENAME_REQUIRED);
        fileName = fileName.replace('\\', '/');
        fileName = fileName.substring(fileName.lastIndexOf('/') + 1);
        if (fileName.isBlank() || fileName.length() > 255 || fileName.chars().anyMatch(character -> character < 32)
                || !fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) {
            throw new BusinessException(PROJECT_INVALID_FILENAME);
        }
        StoredProjectFiles storedProjectFiles = projectStorage.storeProject(multipartFile);
        String projectName = fileName;
        try {
            // 파일 검증 이후에만 등록하고 DB 커밋 실패까지 감지해 생성 파일을 정리한다.
            Project project = transactionTemplate.execute(transactionStatus -> projectRepository.saveAndFlush(
                    new Project(projectName, storedProjectFiles.archivePath(), Instant.now())));
            return ProjectResponse.from(project, storedProjectFiles.blendFiles());
        } catch (RuntimeException | Error failure) {
            projectStorage.discardProject(storedProjectFiles.archivePath(), failure);
            throw failure;
        }
    }

    public List<ProjectResponse> getProjectList() throws IOException {
        List<ProjectResponse> projectResponses = new ArrayList<>();
        for (Project project : projectRepository.findAll(Sort.by(Sort.Direction.DESC, "id"))) {
            projectResponses.add(getProjectResponse(project));
        }
        return projectResponses;
    }

    public ProjectResponse getProjectDetail(long projectId) throws IOException {
        return getProjectResponse(findProjectById(projectId));
    }

    public ProjectArchiveFile getProjectArchive(long projectId) throws IOException {
        Project project = findProjectById(projectId);
        return new ProjectArchiveFile(projectStorage.getProjectArchivePath(project.getArchivePath()), project.getName());
    }

    public ProjectBlendFile getProjectBlendFile(long projectId, String blendFile) throws IOException {
        Project project = findProjectById(projectId);
        return projectStorage.getProjectBlendFile(project.getArchivePath(), blendFile);
    }

    private Project findProjectById(long projectId) {
        return projectRepository.findById(projectId).orElseThrow(() -> new BusinessException(PROJECT_NOT_FOUND));
    }

    private ProjectResponse getProjectResponse(Project project) throws IOException {
        return ProjectResponse.from(project, projectStorage.getBlendFilePaths(project.getArchivePath()));
    }
}
