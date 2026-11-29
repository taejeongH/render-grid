package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

/** 아직 자동 제출에 연결하지 않는다. 불명확한 기록은 읽기 결과만 HELD로 반환하고 원문을 보존한다. */
final class S3TransferReceiptStore {
    record Inspection(boolean held, S3TransferReceipt receipt, String reason, Throwable cause) {
        Inspection(boolean held, S3TransferReceipt receipt, String reason) { this(held, receipt, reason, null); }
        @Override public String toString() { return "Inspection[held=" + held + ", reason=" + reason + "]"; }
    }
    private final ResultJournal resultJournal;
    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    S3TransferReceiptStore(ResultJournal resultJournal) { this.resultJournal = resultJournal; }

    boolean hasAny(ResultJournal.Entry entry) throws IOException {
        for(var purpose:S3TransferReceipt.Purpose.values()) if(Files.exists(file(entry,purpose),LinkOption.NOFOLLOW_LINKS))return true;
        return false;
    }
    Inspection inspect(ResultJournal.Entry entry, S3TransferReceipt.Purpose purpose) throws IOException {
        try { resultJournal.verify(entry); }
        catch (IOException failure) { return new Inspection(true, null, "LOCAL_RESULT_MISMATCH", failure); }
        Path file = file(entry, purpose);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return new Inspection(true, null, "MISSING");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return new Inspection(true, null, "UNSAFE_FILE");
        try {
            S3TransferReceipt receipt = jsonMapper.readValue(file.toFile(), S3TransferReceipt.class);
            if (receipt.purpose() != purpose || !receipt.matches(entry)) return new Inspection(true, null, "BINDING_MISMATCH");
            return new Inspection(receipt.held(), receipt, receipt.held() ? "HELD" : "MATCHED");
        } catch (RuntimeException invalid) {
            return new Inspection(true, null, "INVALID_DOCUMENT", invalid);
        }
    }
    synchronized void save(ResultJournal.Entry entry, S3TransferReceipt receipt) throws IOException {
        if (!"PENDING".equals(entry.phase()) || !receipt.matches(entry)) throw new IOException("게시된 결과와 영수증 입력이 일치하지 않습니다.");
        resultJournal.verify(entry);
        Path file = file(entry, receipt.purpose());
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            Inspection prior = inspect(entry, receipt.purpose());
            S3TransferReceipt previous = prior.receipt();
            if (previous == null || !previous.sameBinding(receipt)) throw new IOException("기존 전송 영수증을 다른 전송으로 바꿀 수 없습니다.", prior.cause());
            if (previous.equals(receipt)) return;
            if (previous.held() || receipt.stage().ordinal() < previous.stage().ordinal()
                    || receipt.stage().ordinal() > previous.stage().ordinal() + 1
                    || previous.exactVersionId() != null && !Objects.equals(previous.exactVersionId(), receipt.exactVersionId()))
                throw new IOException("보류된 기록이나 이미 관측한 전송 근거를 변경할 수 없습니다.");
        } else if (receipt.stage() != S3TransferReceipt.Stage.AUTHORIZED) {
            throw new IOException("새 전송 영수증은 허가 기록부터 저장해야 합니다.");
        }
        resultJournal.writeReceipt(entry, receipt.purpose().name(), jsonMapper.writeValueAsString(receipt));
    }
    private Path file(ResultJournal.Entry entry, S3TransferReceipt.Purpose purpose) throws IOException {
        return resultJournal.directory(entry).resolve("s3-transfer-" + purpose.name() + ".json");
    }
}
