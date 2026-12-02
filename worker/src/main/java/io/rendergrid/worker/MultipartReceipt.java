package io.rendergrid.worker;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 제출 저널의 secret·URL 대신 고정 계획과 성공한 part 관측만 저장한다. */
record MultipartReceipt(S3TransferReceipt.Purpose purpose,long taskId,long attemptId,long workerId,int executionRound,
        String inputFingerprint,String fileFormat,long fileSize,String wholeSha256,List<Part> parts,
        Stage stage,UUID transferId,String uploadId,String targetFingerprint,String exactVersionId,String composite,boolean held) {
    enum Stage { PREPARED, AUTHORIZED, UPLOADING, COMPLETE_STARTED, SERVER_VERIFIED, FINISH_STARTED, FINAL_ACKNOWLEDGED }
    record Part(int partNumber,long offset,long size,String sha256,String etag){
        Part{
            if(partNumber<1||partNumber>10000||offset<0||size<1||size>5L*1024*1024*1024||sha256==null||!sha256.matches("[0-9a-f]{64}")
                ||etag!=null&&(etag.isBlank()||etag.chars().anyMatch(Character::isISOControl)))throw new IllegalArgumentException("파트 관측이 유효하지 않습니다.");
        }
    }
    MultipartReceipt {
        if(purpose==null||taskId<1||attemptId<1||workerId<1||executionRound<1||fileSize<1||stage==null
            ||inputFingerprint==null||!inputFingerprint.matches("[0-9a-f]{64}")||wholeSha256==null||!wholeSha256.matches("[0-9a-f]{64}")
            ||!("PNG".equals(fileFormat)||"EXR".equals(fileFormat))||parts==null||parts.isEmpty()||parts.size()>10000)
            throw new IllegalArgumentException("Multipart 입력 결합이 유효하지 않습니다.");
        parts=List.copyOf(parts);long offset=0;
        for(int i=0;i<parts.size();i++){
            Part part=parts.get(i);
            if(part.partNumber()!=i+1||part.offset()!=offset||i<parts.size()-1&&part.size()<5L*1024*1024)
                throw new IllegalArgumentException("파트 순서나 경계가 유효하지 않습니다.");
            offset=Math.addExact(offset,part.size());
        }
        if(offset!=fileSize)throw new IllegalArgumentException("파트 크기 합계가 다릅니다.");
        if(stage==Stage.PREPARED?(transferId!=null||uploadId!=null||targetFingerprint!=null):
            transferId==null||uploadId==null||uploadId.isBlank()||targetFingerprint==null||!targetFingerprint.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Multipart 허가 기록이 단계와 다릅니다.");
        if(stage.ordinal()>=Stage.SERVER_VERIFIED.ordinal()?(exactVersionId==null||exactVersionId.isBlank()||"null".equals(exactVersionId)||!expectedComposite(parts).equals(composite)):
            exactVersionId!=null||composite!=null)throw new IllegalArgumentException("Multipart 버전 근거가 단계와 다릅니다.");
        if(stage.ordinal()>=Stage.COMPLETE_STARTED.ordinal()&&parts.stream().anyMatch(p->p.etag()==null))
            throw new IllegalArgumentException("완료 요청 전에 모든 파트 관측이 필요합니다.");
    }
    static MultipartReceipt prepare(ResultJournal.Entry entry,Path file,S3TransferReceipt.Purpose purpose,long partBytes)throws IOException{
        if(partBytes<5L*1024*1024||partBytes>5L*1024*1024*1024)throw new IOException("파트 크기가 기술 범위와 다릅니다.");
        long count=1+(entry.fileSize()-1)/partBytes;
        if(count>10000)throw new IOException("Multipart 파트 수가 기술 상한을 넘었습니다.");
        List<Part> parts=new ArrayList<>();ByteBuffer buffer=ByteBuffer.allocate(65536);
        try(FileChannel channel=FileChannel.open(file,StandardOpenOption.READ)){
            for(int number=1;number<=count;number++){
                long offset=channel.position(),size=Math.min(partBytes,entry.fileSize()-offset),left=size;MessageDigest digest=digest();
                while(left>0){buffer.clear().limit((int)Math.min(buffer.capacity(),left));int n=channel.read(buffer);if(n<1)throw new IOException("파트 범위의 원본을 끝까지 읽지 못했습니다.");digest.update(buffer.array(),0,n);left-=n;}
                parts.add(new Part(number,offset,size,HexFormat.of().formatHex(digest.digest()),null));
            }
        }
        return new MultipartReceipt(purpose,entry.task().taskId(),entry.task().attemptId(),entry.workerId(),entry.task().executionRound(),entry.task().inputFingerprint(),entry.fileFormat(),entry.fileSize(),entry.sha256(),parts,Stage.PREPARED,null,null,null,null,null,false);
    }
    MultipartReceipt copy(S3TransferReceipt.Purpose purpose,Stage stage,UUID id,String upload,String target,List<Part> parts,String version,String composite,boolean held){
        return new MultipartReceipt(purpose,taskId,attemptId,workerId,executionRound,inputFingerprint,fileFormat,fileSize,wholeSha256,parts,stage,id,upload,target,version,composite,held);
    }
    boolean matches(ResultJournal.Entry entry){return taskId==entry.task().taskId()&&attemptId==entry.task().attemptId()&&workerId==entry.workerId()&&executionRound==entry.task().executionRound()
        &&inputFingerprint.equals(entry.task().inputFingerprint())&&fileFormat.equals(entry.fileFormat())&&fileSize==entry.fileSize()&&wholeSha256.equals(entry.sha256());}
    boolean samePlan(MultipartReceipt other){
        if(purpose!=other.purpose||taskId!=other.taskId||attemptId!=other.attemptId||workerId!=other.workerId||executionRound!=other.executionRound||!inputFingerprint.equals(other.inputFingerprint)
            ||!fileFormat.equals(other.fileFormat)||fileSize!=other.fileSize||!wholeSha256.equals(other.wholeSha256)||parts.size()!=other.parts.size())return false;
        for(int i=0;i<parts.size();i++){Part a=parts.get(i),b=other.parts.get(i);if(a.partNumber()!=b.partNumber()||a.offset()!=b.offset()||a.size()!=b.size()||!a.sha256().equals(b.sha256())||a.etag()!=null&&!Objects.equals(a.etag(),b.etag()))return false;}
        return true;
    }
    static String expectedComposite(List<Part> parts){MessageDigest digest=digest();for(Part part:parts)digest.update(HexFormat.of().parseHex(part.sha256()));return Base64.getEncoder().encodeToString(digest.digest())+"-"+parts.size();}
    static MessageDigest digest(){try{return MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException failure){throw new IllegalStateException("SHA-256을 사용할 수 없습니다.",failure);}}
    @Override public String toString(){return "MultipartReceipt[attemptId="+attemptId+", stage="+stage+", held="+held+"]";}
}
