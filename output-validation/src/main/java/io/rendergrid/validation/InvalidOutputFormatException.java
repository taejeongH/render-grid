package io.rendergrid.validation;

/** 구조가 잘린 파일과 지원하지 않는 형식을 구분하는 공유 검증 예외다. */
public final class InvalidOutputFormatException extends RuntimeException {
    public InvalidOutputFormatException() { super("결과 파일 형식이 유효하지 않습니다."); }
    public InvalidOutputFormatException(Throwable cause) { super("결과 파일 형식이 유효하지 않습니다.", cause); }
}
