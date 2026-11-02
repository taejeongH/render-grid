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

    public List<ConfirmedOutput> list(long jobId) {
        requireJob(jobId);
        return renderOutputRepository.findConfirmedByJobId(jobId);
    }

    public ConfirmedOutput get(long jobId, int frame) {
        requireJob(jobId);
        return renderOutputRepository.findConfirmedByJobIdAndFrame(jobId, frame)
                .orElseThrow(() -> new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND));
    }

    private void requireJob(long jobId) {
        if (jobId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        if (!jobRepository.existsById(jobId)) throw new BusinessException(JobErrorCode.JOB_NOT_FOUND);
    }
}
