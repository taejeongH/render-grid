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
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

@Service
public class ProjectService {
    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);
    private final ProjectRepository projectRepository;
    private final ProjectStorage projectStorage;
    private final TransactionTemplate transactionTemplate;

    public ProjectService(ProjectRepository projectRepository, ProjectStorage projectStorage,
                          PlatformTransactionManager transactionManager) {
        this.projectRepository = projectRepository;
        this.projectStorage = projectStorage;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 업로드 이름과 ZIP을 검증·보관한 후 Project를 등록한다.
     * 등록 callback 내부가 실패하고 rollback까지 확인한 경우만 요청 파일을 정리한다.
     * 커밋 시도 이후 예외나 확인할 수 없는 결과는 이미 DB가 참조할 수 있으므로 파일을 보존한다.
     */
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
        AtomicBoolean registrationFailed = new AtomicBoolean();
        AtomicBoolean rollbackConfirmed = new AtomicBoolean();
        Project project;
        try {
            project = transactionTemplate.execute(transactionStatus -> {
                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override public void afterCompletion(int status) {
                            rollbackConfirmed.set(status == STATUS_ROLLED_BACK);
                        }
                    });
                }
                try {
                    return projectRepository.saveAndFlush(new Project(projectName, storedProjectFiles.archivePath(), Instant.now()));
                } catch (RuntimeException | Error failure) {
                    registrationFailed.set(true);
                    throw failure;
                }
            });
        } catch (RuntimeException | Error failure) {
            // commit 중 예외 뒤 rollback 신호만으로 원본 삭제를 허용하지 않는다.
            if (registrationFailed.get() && rollbackConfirmed.get()) {
                projectStorage.discardProject(storedProjectFiles.archivePath(), failure);
            } else {
                log.warn("등록 실패 후 rollback을 확정하지 못했거나 커밋 단계에 진입해 원본을 보존합니다. archivePath={}", storedProjectFiles.archivePath());
            }
            throw failure;
        }
        // DB 커밋과 무관한 응답 구성 실패를 보상 삭제 범위에 포함하지 않는다.
        return ProjectResponse.from(project, storedProjectFiles.blendFiles());
    }

    /**
     * 등록 역순으로 프로젝트와 실제 보관 중인 blend 상대 경로를 조회한다.
     */
    public List<ProjectResponse> getProjectList() throws IOException {
        try {
            List<ProjectResponse> projectResponses = new ArrayList<>();
            for (Project project : projectRepository.findAll(Sort.by(Sort.Direction.DESC, "id"))) {
                ProjectResponse response = transactionTemplate.execute(status -> projectRepository.findByIdForUpdate(project.getId())
                        .map(current -> {
                            try { return getProjectResponse(current); }
                            catch (IOException failure) { throw new UncheckedIOException(failure); }
                        }).orElse(null));
                if (response != null) projectResponses.add(response);
            }
            return projectResponses;
        } catch (UncheckedIOException failure) { throw failure.getCause(); }
    }

    /**
     * Project 존재를 확인하고 보관 파일을 기준으로 선택 가능한 blend 목록을 구성한다.
     */
    public ProjectResponse getProjectDetail(long projectId) throws IOException {
        try {
            return transactionTemplate.execute(status -> {
                Project project = projectRepository.findByIdForUpdate(projectId).orElseThrow(() -> new BusinessException(PROJECT_NOT_FOUND));
                try { return getProjectResponse(project); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
            });
        } catch (UncheckedIOException failure) { throw failure.getCause(); }
    }

    /**
     * Worker가 재사용할 수 있는 원본 ZIP의 검증된 경로와 다운로드 이름을 반환한다.
     */
    public ProjectArchiveFile getProjectArchive(long projectId) throws IOException {
        Project project = findProjectById(projectId);
        return new ProjectArchiveFile(projectStorage.getProjectArchivePath(project.getArchivePath()), project.getName());
    }

    /**
     * 등록 Project에 속한 정확한 blend 상대 경로만 분석 입력으로 허용한다.
     */
    public ProjectBlendFile getProjectBlendFile(long projectId, String blendFile) throws IOException {
        Project project = findProjectById(projectId);
        return projectStorage.getProjectBlendFile(project.getArchivePath(), blendFile);
    }

    /**
     * 존재하지 않는 프로젝트를 파일 장애와 구분되는 도메인 오류로 반환한다.
     */
    private Project findProjectById(long projectId) {
        Project project = projectRepository.findById(projectId).orElseThrow(() -> new BusinessException(PROJECT_NOT_FOUND));
        project.requireActive();
        return project;
    }

    /**
     * DB의 프로젝트 정보와 저장소의 현재 blend 목록을 결합한다.
     */
    private ProjectResponse getProjectResponse(Project project) throws IOException {
        return new ProjectResponse(project.getId(), project.getName(),
                project.isDeleting() ? List.of() : projectStorage.getBlendFilePaths(project.getArchivePath()), project.getCreatedAt(),
                project.isDeleting() ? "DELETING" : "ACTIVE", projectRepository.countJobs(project.getId()), projectRepository.countAnalyses(project.getId()));
    }
}
