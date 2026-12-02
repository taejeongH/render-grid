import io.rendergrid.validation.OutputFileValidator;
import java.nio.file.Path;

/** 운영 검증기를 변경하지 않고 전용 입력을 검사한다. */
class ValidateExrFixture {
    public static void main(String[] args) throws Exception {
        for (String value : args) {
            if (!"EXR".equals(new OutputFileValidator().validate(Path.of(value))))
                throw new IllegalStateException("전용 입력이 유효한 EXR이 아닙니다.");
        }
        System.out.println("VALID_EXR");
    }
}
