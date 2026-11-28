package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.validation.InvalidOutputFormatException;
import io.rendergrid.validation.OutputFileValidator;
import java.io.IOException;
import java.nio.file.Path;
import org.springframework.stereotype.Component;

/** 서버 오류 계약을 유지하면서 공통 PNG/EXR 구조 검증을 사용한다. */
@Component
public class OutputValidator {
    private final OutputFileValidator outputFileValidator = new OutputFileValidator();
    public String validate(Path path) throws IOException {
        try { return outputFileValidator.validate(path); }
        catch (InvalidOutputFormatException failure) {
            if (failure.getCause() == null) throw new BusinessException(OutputErrorCode.OUTPUT_INVALID);
            throw new BusinessException(OutputErrorCode.OUTPUT_INVALID, failure.getCause());
        }
    }
}
