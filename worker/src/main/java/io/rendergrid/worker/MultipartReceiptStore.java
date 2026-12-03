package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

/** 기존 ResultJournal의 fsync·원자 rename을 재사용한다. 손상/모호한 기록은 덮지 않는다. */
final class MultipartReceiptStore {
    private final ResultJournal resultJournal;
    private final JsonMapper jsonMapper=JsonMapper.builder().build();
    MultipartReceiptStore(ResultJournal resultJournal){this.resultJournal=resultJournal;}
    boolean hasAny(ResultJournal.Entry entry)throws IOException{for(var purpose:S3TransferReceipt.Purpose.values())if(Files.exists(file(entry,purpose),LinkOption.NOFOLLOW_LINKS))return true;return false;}
    MultipartReceipt load(ResultJournal.Entry entry,S3TransferReceipt.Purpose purpose)throws IOException{
        resultJournal.verify(entry);Path file=file(entry,purpose);
        if(!Files.exists(file,LinkOption.NOFOLLOW_LINKS))return null;
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException("Multipart 저널 파일이 안전하지 않습니다.");
        try{MultipartReceipt found=jsonMapper.readValue(file.toFile(),MultipartReceipt.class);if(found.purpose()!=purpose||!found.matches(entry))throw new IOException("Multipart 저널 입력이 다릅니다.");return found;}
        catch(RuntimeException failure){throw new IOException("Multipart 저널이 유효하지 않아 보존합니다.",failure);}
    }
    synchronized void save(ResultJournal.Entry entry,MultipartReceipt receipt)throws IOException{
        if(!"PENDING".equals(entry.phase())||!receipt.matches(entry))throw new IOException("Multipart 기록과 게시된 원본이 다릅니다.");
        MultipartReceipt prior=load(entry,receipt.purpose());
        if(prior==null){if(receipt.stage()!=MultipartReceipt.Stage.PREPARED)throw new IOException("Multipart 기록은 준비 단계부터 저장해야 합니다.");}
        else{
            if(prior.equals(receipt))return;
            if(prior.held()||!prior.samePlan(receipt)||receipt.stage().ordinal()<prior.stage().ordinal()||receipt.stage().ordinal()>prior.stage().ordinal()+1
                ||prior.transferId()!=null&&(!Objects.equals(prior.transferId(),receipt.transferId())||!Objects.equals(prior.uploadId(),receipt.uploadId())||!Objects.equals(prior.targetFingerprint(),receipt.targetFingerprint()))
                ||prior.exactVersionId()!=null&&!Objects.equals(prior.exactVersionId(),receipt.exactVersionId()))throw new IOException("기존 Multipart 결합이나 관측을 변경할 수 없습니다.");
        }
        resultJournal.writeMultipartReceipt(entry,receipt.purpose().name(),jsonMapper.writeValueAsString(receipt));
    }
    /** 일반 HELD 해제가 아니다. 현재 권한으로 조회·대조한 NORMAL Complete 완료 근거에 한해 한 단계 승격한다. */
    synchronized void recoverCompleted(ResultJournal.Entry entry,MultipartReceipt expected,WorkerApiClient.MultipartVerified verified)throws IOException{
        if(!Objects.equals(load(entry,S3TransferReceipt.Purpose.NORMAL),expected)||!expected.held()||expected.purpose()!=S3TransferReceipt.Purpose.NORMAL
            ||expected.stage()!=MultipartReceipt.Stage.COMPLETE_STARTED||expected.exactVersionId()!=null||expected.composite()!=null
            ||expected.parts().stream().anyMatch(part->part.etag()==null)||verified==null||verified.versionId()==null||verified.versionId().isBlank()||"null".equals(verified.versionId())||!MultipartReceipt.expectedComposite(expected.parts()).equals(verified.composite()))throw new IOException("같은 Complete 불명 기록의 검증 근거가 아닙니다.");
        var resumed=expected.copy(expected.purpose(),MultipartReceipt.Stage.SERVER_VERIFIED,expected.transferId(),expected.uploadId(),expected.targetFingerprint(),expected.parts(),verified.versionId(),verified.composite(),false);
        resultJournal.writeMultipartReceipt(entry,expected.purpose().name(),jsonMapper.writeValueAsString(resumed));
    }
    private Path file(ResultJournal.Entry entry,S3TransferReceipt.Purpose purpose)throws IOException{return resultJournal.directory(entry).resolve("s3-multipart-"+purpose.name()+".json");}
}
