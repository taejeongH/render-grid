package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Path;
import java.util.Objects;

/** 보호 opener가 승인되기 전의 비활성 capability 계약이다. 파일을 열거나 우회하지 않는다. */
final class SourceCapability {
    enum Disposition { UNSUPPORTED, ACCESS_DENIED, ACQUISITION_CONFLICT, OPEN_FAILED }

    record Decision(Disposition disposition, IOException firstCause) {
        Decision {
            Objects.requireNonNull(disposition);
            if (disposition == Disposition.UNSUPPORTED && firstCause != null)
                throw new IllegalArgumentException("미지원 판정은 관측하지 않은 I/O 원인을 만들지 않습니다.");
            if (disposition != Disposition.UNSUPPORTED) Objects.requireNonNull(firstCause);
        }
        boolean supported() { return false; }
    }

    private SourceCapability() {}

    /** 모든 플랫폼에서 미지원이다. Path는 저장하지 않고 exists/open/기본 경로 fallback도 하지 않는다. */
    static Decision tryOpen(Path path) {
        Objects.requireNonNull(path);
        return new Decision(Disposition.UNSUPPORTED, null);
    }

    /** 미래 opener의 진단 계약이다. 메시지를 파싱해 공유 충돌을 추측하지 않는다. */
    static Decision failedOpen(IOException cause) {
        Objects.requireNonNull(cause);
        return new Decision(cause instanceof AccessDeniedException
                ? Disposition.ACCESS_DENIED : Disposition.OPEN_FAILED, cause);
    }

    /** provider가 공유 충돌을 명시적으로 확인했을 때만 사용할 분류이며 실제 획득을 수행하지 않는다. */
    static Decision acquisitionConflict(IOException cause) {
        return new Decision(Disposition.ACQUISITION_CONFLICT, Objects.requireNonNull(cause));
    }
}
