package io.rendergrid.worker;

import java.io.IOException;
import java.util.ArrayList;

/** 이번 TEST slice는 서버 VERIFIED까지만 전송한다. 최종 확정 API는 호출하지 않는다. */
final class MultipartSubmission {
    @FunctionalInterface interface RequestBudget {void beforeRequest()throws IOException,InterruptedException;}
    private final ResultJournal resultJournal;
    private final WorkerApiClient workerApiClient;
    private final MultipartConfiguration multipartConfiguration;
    MultipartSubmission(ResultJournal resultJournal,WorkerApiClient workerApiClient,MultipartConfiguration multipartConfiguration){
        this.resultJournal=resultJournal;this.workerApiClient=workerApiClient;this.multipartConfiguration=multipartConfiguration;
    }
    MultipartReceipt transfer(ResultJournal.Entry entry,S3TransferReceipt.Purpose purpose,RequestBudget budget)throws IOException,InterruptedException{
        if(!multipartConfiguration.enabled())throw new IOException("Multipart TEST가 비활성입니다.");
        resultJournal.verify(entry);new LocalResultValidator().validate(resultJournal.output(entry),entry.fileFormat());
        var store=new MultipartReceiptStore(resultJournal);MultipartReceipt receipt=store.load(entry,purpose);
        if(receipt!=null&&(receipt.held()||receipt.stage()==MultipartReceipt.Stage.SERVER_VERIFIED)){
            if(receipt.held())throw new IOException("Multipart 전송을 보류해 원본을 보존합니다.");return receipt;
        }
        if(receipt!=null&&(receipt.stage()==MultipartReceipt.Stage.PREPARED||receipt.stage()==MultipartReceipt.Stage.COMPLETE_STARTED)){
            hold(entry,store,receipt);throw new IOException("Create 또는 Complete 결과를 확정할 수 없어 원본을 보존합니다.");
        }
        WorkerApiClient.MultipartAuthorization authorization=null;
        if(receipt==null){
            if(store.hasAny(entry))throw new IOException("기존 Multipart 목적을 자동으로 전환하지 않습니다.");
            receipt=MultipartReceipt.prepare(entry,resultJournal.output(entry),purpose,multipartConfiguration.partBytes());store.save(entry,receipt);
            try{
                budget.beforeRequest();authorization=workerApiClient.authorizeMultipart(entry,receipt,false);
                var first=authorization.parts().getFirst();
                receipt=receipt.copy(purpose,MultipartReceipt.Stage.AUTHORIZED,authorization.transferId(),WorkerApiClient.queryValue(first.uploadUrl(),"uploadId"),WorkerApiClient.multipartTarget(first.uploadUrl()),receipt.parts(),null,null,false);
                store.save(entry,receipt);
            }catch(IOException|InterruptedException failure){holdPreserving(entry,store,receipt,failure);throw failure;}
        }
        if(receipt.stage()==MultipartReceipt.Stage.AUTHORIZED){
            receipt=receipt.copy(purpose,MultipartReceipt.Stage.UPLOADING,receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),receipt.parts(),null,null,false);store.save(entry,receipt);
        }
        if(receipt.parts().stream().anyMatch(p->p.etag()==null)){
            if(authorization==null){
                try{budget.beforeRequest();authorization=workerApiClient.authorizeMultipart(entry,receipt,true);}
                catch(IOException failure){if(!(failure instanceof WorkerTransportException)&&!(failure instanceof WorkerApiException))holdPreserving(entry,store,receipt,failure);throw failure;}
            }
            for(int i=0;i<receipt.parts().size();i++){
                var part=receipt.parts().get(i);if(part.etag()!=null)continue;
                // 재허가 후 같은 uploadId/번호/크기/SHA의 범위만 다시 보낸다. 성공 ETag가 저장된 part는 건너뛴다.
                resultJournal.verify(entry);budget.beforeRequest();String etag=workerApiClient.uploadMultipartPart(authorization.parts().get(i),part,resultJournal.output(entry));
                var progress=new ArrayList<>(receipt.parts());progress.set(i,new MultipartReceipt.Part(part.partNumber(),part.offset(),part.size(),part.sha256(),etag));
                receipt=receipt.copy(purpose,receipt.stage(),receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),progress,null,null,false);store.save(entry,receipt);
            }
        }
        budget.beforeRequest();receipt=receipt.copy(purpose,MultipartReceipt.Stage.COMPLETE_STARTED,receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),receipt.parts(),null,null,false);store.save(entry,receipt);
        try{
            var verified=workerApiClient.completeMultipart(entry,receipt);
            receipt=receipt.copy(purpose,MultipartReceipt.Stage.SERVER_VERIFIED,receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),receipt.parts(),verified.versionId(),verified.composite(),false);store.save(entry,receipt);return receipt;
        }catch(IOException|InterruptedException failure){holdPreserving(entry,store,receipt,failure);throw failure;}
    }
    static void hold(ResultJournal.Entry entry,MultipartReceiptStore store,MultipartReceipt receipt)throws IOException{
        store.save(entry,receipt.copy(receipt.purpose(),receipt.stage(),receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),receipt.parts(),receipt.exactVersionId(),receipt.composite(),true));
    }
    private static void holdPreserving(ResultJournal.Entry entry,MultipartReceiptStore store,MultipartReceipt receipt,Exception original){
        try{hold(entry,store,receipt);}catch(IOException|RuntimeException preservation){original.addSuppressed(preservation);}
    }
}
