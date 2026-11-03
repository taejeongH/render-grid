package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.job.exception.JobErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class OutputQueryService {
    private final JobRepository jobRepository;
    private final RenderOutputRepository renderOutputRepository;

    public OutputQueryService(JobRepository jobRepository, RenderOutputRepository renderOutputRepository) {
        this.jobRepository = jobRepository;
        this.renderOutputRepository = renderOutputRepository;
    }

    /**
     * DB에 확정 등록된 성공 프레임만 조회하며 미참조 업로드 파일은 공개하지 않는다.
     */
    public List<ConfirmedOutput> list(long jobId) {
        requireJob(jobId);
        return renderOutputRepository.findConfirmedByJobId(jobId);
    }

    /**
     * 해당 Job의 지정 프레임에 확정된 결과를 조회한다.
     */
    public ConfirmedOutput get(long jobId, int frame) {
        requireJob(jobId);
        return renderOutputRepository.findConfirmedByJobIdAndFrame(jobId, frame)
                .orElseThrow(() -> new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND));
    }

    /**
     * 없는 Job과 존재하지만 결과가 없는 Job의 조회 오류를 구분한다.
     */
    private void requireJob(long jobId) {
        if (jobId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        if (!jobRepository.existsById(jobId)) throw new BusinessException(JobErrorCode.JOB_NOT_FOUND);
    }
}
