package io.rendergrid.server.domain.project;

import io.rendergrid.server.common.config.ProjectUploadProperties;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.ProjectService;
import io.rendergrid.server.domain.project.service.ProjectStorage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.util.unit.DataSize;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProjectUploadCompensationTest {
    @TempDir Path directory;
    ProjectRepository projectRepository;
    ProjectStorage projectStorage;
    LocalTransactionManager transactionManager;
    ProjectService projectService;

    /** DB 자원만 대역이며 afterCommit/afterCompletion 실행은 표준 Spring 상위 구현을 사용한다. */
    static class LocalTransactionManager extends AbstractPlatformTransactionManager {
        RuntimeException commitFailure;
        RuntimeException rollbackFailure;
        RuntimeException beginFailure;
        boolean committed;
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) { if (beginFailure != null) throw beginFailure; }
        @Override protected void doCommit(DefaultTransactionStatus status) { if (commitFailure != null) throw commitFailure; committed = true; }
        @Override protected void doRollback(DefaultTransactionStatus status) { if (rollbackFailure != null) throw rollbackFailure; }
    }

    @BeforeEach void setup() {
        projectRepository = mock(ProjectRepository.class);
        when(projectRepository.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
        projectStorage = spy(new ProjectStorage(new RenderGridProperties(directory, directory, directory, "unused"),
                new ProjectUploadProperties(DataSize.ofMegabytes(1), DataSize.ofMegabytes(1), 10)));
        transactionManager = new LocalTransactionManager();
        projectService = new ProjectService(projectRepository, projectStorage, transactionManager);
    }

    private void upload() throws IOException { projectService.uploadProject(ProjectStorageTest.upload(ProjectStorageTest.zip("main.blend"))); }
    private long archives() throws IOException {
        try (var files = Files.walk(directory)) { return files.filter(path -> path.getFileName().toString().equals("archive.zip")).count(); }
    }

    @Test void preservesFilesWhenSpringAfterCommitCallbackThrows() throws Exception {
        var failure = new IllegalStateException("커밋 이후 callback 실패");
        when(projectRepository.saveAndFlush(any())).thenAnswer(invocation -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { throw failure; }
            });
            return invocation.getArgument(0);
        });
        assertSame(failure, assertThrows(IllegalStateException.class, this::upload));
        assertTrue(transactionManager.committed);
        assertEquals(1, archives());
        verify(projectStorage, never()).discardProject(anyString(), any());
    }

    @Test void cleansOnlyAfterRegistrationFailureAndConfirmedRollback() throws Exception {
        var failure = new DataAccessResourceFailureException("등록 실패", new IOException("원인"));
        when(projectRepository.saveAndFlush(any())).thenThrow(failure);
        assertSame(failure, assertThrows(DataAccessResourceFailureException.class, this::upload));
        assertEquals(0, archives());
        verify(projectStorage).discardProject(anyString(), same(failure));
        assertEquals("원인", failure.getCause().getMessage());
    }

    @Test void preservesCommittedFilesWhenResponseMappingThrows() throws Exception {
        var mappingFailure = new IllegalStateException("응답 매핑 실패");
        when(projectRepository.saveAndFlush(any())).thenAnswer(invocation -> {
            Project project = spy((Project) invocation.getArgument(0));
            doThrow(mappingFailure).when(project).getName();
            return project;
        });
        assertSame(mappingFailure, assertThrows(IllegalStateException.class, this::upload));
        assertTrue(transactionManager.committed);
        assertEquals(1, archives());
        verify(projectStorage, never()).discardProject(anyString(), any());
    }

    @Test void preservesFilesOnUnknownCommitOutcome() throws Exception {
        var failure = new TransactionSystemException("커밋 결과 불명");
        transactionManager.commitFailure = failure;
        assertSame(failure, assertThrows(TransactionSystemException.class, this::upload));
        assertEquals(1, archives());
        verify(projectStorage, never()).discardProject(anyString(), any());
    }

    @Test void preservesFilesWhenManagerThrowsAfterSuccessfulCommitLikeIssue135() throws Exception {
        var failure = new IllegalStateException("실제 커밋 뒤 예외를 모사한 대역");
        var wrapper = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) { return transactionManager.getTransaction(definition); }
            @Override public void commit(TransactionStatus status) { transactionManager.commit(status); throw failure; }
            @Override public void rollback(TransactionStatus status) { transactionManager.rollback(status); }
        };
        var service = new ProjectService(projectRepository, projectStorage, wrapper);
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.uploadProject(ProjectStorageTest.upload(ProjectStorageTest.zip("main.blend")))));
        assertTrue(transactionManager.committed);
        assertEquals(1, archives());
        verify(projectStorage, never()).discardProject(anyString(), any());
    }

    @Test void preservesFilesWhenManagerDoesNotProvideCompletionSynchronization() throws Exception {
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var failure = new IllegalStateException("등록 실패지만 rollback 결과 미보고");
        when(projectRepository.saveAndFlush(any())).thenThrow(failure);
        var service = new ProjectService(projectRepository, projectStorage, manager);
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.uploadProject(ProjectStorageTest.upload(ProjectStorageTest.zip("main.blend")))));
        assertEquals(1, archives());
        verify(projectStorage, never()).discardProject(anyString(), any());
    }

    @Test void preservesFilesWhenCommitFailureIsFollowedByRollbackSignal() throws Exception {
        transactionManager.commitFailure = new IllegalStateException("커밋 시도 중 실패");
        assertThrows(IllegalStateException.class, this::upload);
        assertEquals(1, archives());
        verify(projectStorage, never()).discardProject(anyString(), any());
    }

    @Test void preservesFilesWhenRollbackCannotBeConfirmed() throws Exception {
        var registrationFailure = new IllegalStateException("등록 실패");
        var rollbackFailure = new TransactionSystemException("rollback 확인 실패");
        when(projectRepository.saveAndFlush(any())).thenThrow(registrationFailure);
        transactionManager.rollbackFailure = rollbackFailure;
        assertSame(rollbackFailure, assertThrows(TransactionSystemException.class, this::upload));
        assertSame(registrationFailure, rollbackFailure.getApplicationException());
        assertEquals(1, archives());
        verify(projectStorage, never()).discardProject(anyString(), any());
    }

    @Test void preservesFilesWhenDatabaseTransactionCannotStart() throws Exception {
        transactionManager.beginFailure = new TransactionSystemException("DB 접근 불가");
        assertThrows(TransactionSystemException.class, this::upload);
        assertEquals(1, archives());
        verifyNoInteractions(projectRepository);
        verify(projectStorage, never()).discardProject(anyString(), any());
    }

    @Test void keepsPrimaryFailureAndSuppressedCleanupFailure() throws Exception {
        var primary = new IllegalStateException("등록 실패", new IOException("원래 원인"));
        var cleanup = new IOException("정리 실패 대역");
        when(projectRepository.saveAndFlush(any())).thenThrow(primary);
        doAnswer(invocation -> { ((Throwable) invocation.getArgument(1)).addSuppressed(cleanup); return null; })
                .when(projectStorage).discardProject(anyString(), same(primary));
        assertSame(primary, assertThrows(IllegalStateException.class, this::upload));
        assertSame(cleanup, primary.getSuppressed()[0]);
        assertEquals("원래 원인", primary.getCause().getMessage());
    }

    @Test void successfulRepeatedRequestsKeepSeparateArchives() throws Exception {
        upload();
        upload();
        assertEquals(2, archives());
        verify(projectRepository, times(2)).saveAndFlush(any());
        verify(projectStorage, never()).discardProject(anyString(), any());
    }
}
