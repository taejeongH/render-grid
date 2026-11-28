package io.rendergrid.worker;

import io.rendergrid.validation.InvalidOutputFormatException;
import io.rendergrid.validation.OutputFileValidator;
import java.io.IOException;
import java.nio.file.Path;

/** 자동 전송과 연결하지 않은 로컬 형식 검증 진입점이다. */
final class LocalResultValidator {
    private final OutputFileValidator outputFileValidator = new OutputFileValidator();
    String validate(Path file, String expectedFormat) throws IOException {
        try {
            String actualFormat = outputFileValidator.validate(file);
            if (!actualFormat.equals(expectedFormat)) throw new IOException("저널과 실제 결과 형식이 일치하지 않습니다.");
            return actualFormat;
        } catch (InvalidOutputFormatException failure) {
            throw new IOException("로컬 결과 파일 구조가 유효하지 않습니다.", failure);
        }
    }
}
