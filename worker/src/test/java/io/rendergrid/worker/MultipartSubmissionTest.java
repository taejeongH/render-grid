package io.rendergrid.worker;

import com.sun.net.httpserver.HttpServer;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** HTTP 대역과 객체 재생성으로 중단 경계를 검증한다. OS 재시작/실제 S3 증거가 아니다. */
class MultipartSubmissionTest {
    @TempDir Path root;
    HttpServer server;WorkerApiClient client;ResultJournal journal;ResultJournal.Entry entry;
    final JsonMapper json=JsonMapper.builder().build();final UUID transfer=UUID.randomUUID();
    int creates,urls,puts,completes,finishes,requests,statusLookups;boolean allowStatus,badStatus;String alteredStatusField;int statusFailureCode=503;boolean statusTimeout;boolean failPart,failComplete,missingVersion,wrongUpload,loseFinish,conflictingOutput;String decision="NORMAL";
    final MultipartConfiguration config=new MultipartConfiguration(true,1,5242880);
    int adopts, checks, completeFailure;
    boolean malformedAdopt, disconnectFinalize, rejectAdopt;
    String disposition = "ACCEPTED";
    @BeforeEach void setup()throws Exception{
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",exchange->{
            requests++;int status=200;Object body=Map.of();
            try{
                String path=exchange.getRequestURI().getPath();byte[] bytes=exchange.getRequestBody().readAllBytes();
                if(path.equals("/owned")){
                    puts++;assertNull(exchange.getRequestHeaders().getFirst("Authorization"));assertArrayEquals(Files.readAllBytes(journal.output(entry)),bytes);
                    String expected=Base64.getEncoder().encodeToString(HexFormat.of().parseHex(entry.sha256()));assertEquals(expected,exchange.getRequestHeaders().getFirst("x-amz-checksum-sha256"));
                    if(failPart){failPart=false;status=503;}else{exchange.getResponseHeaders().add("ETag","\"part-etag\"");exchange.getResponseHeaders().add("x-amz-checksum-sha256",expected);}
                }else{
                    assertEquals("Bearer test-token",exchange.getRequestHeaders().getFirst("Authorization"));
                    if(path.endsWith("/stopped"))status=204;
                    else if(path.endsWith("/check")) { checks++; body=Map.of("status",decision); }
                    else if (path.endsWith("/adopt")) {
                        adopts++;
                        assertEquals("/api/v1/internal/attempts/1/result-transfers/" + transfer + "/adopt", path);
                        assertEquals("s".repeat(43), exchange.getRequestHeaders().getFirst("X-Recovery-Secret"));
                        assertEquals(0, bytes.length);
                        assertEquals(MultipartReceipt.Stage.FINISH_STARTED, candidateReceipt().stage());
                        if (loseFinish && adopts == 1) { decision = "ALREADY_COMPLETED"; exchange.close(); return; }
                        if (rejectAdopt) status = 503;
                        else if (conflictingOutput) { status = 409; body = Map.of("code", "OUTPUT_CONFLICT"); }
                        else body = Map.of("status", disposition);
                    }
                    else if(path.endsWith("/finalize")){
                        finishes++;
                        if (disconnectFinalize && finishes == 1) {
                            decision = "ALREADY_COMPLETED";
                            exchange.close();
                            return;
                        }
                        assertEquals("7",exchange.getRequestHeaders().getFirst("X-Worker-Id"));
                        if(conflictingOutput)status=409;
                        else{decision="ALREADY_COMPLETED";body=Map.of("status","COMPLETED","taskId",entry.task().taskId());if(loseFinish&&finishes==1)status=503;}
                    }
                    else if(path.endsWith("/status")){
                        statusLookups++;if(statusTimeout)Thread.sleep(5500);if(!allowStatus)status=statusFailureCode;
                        else{var binding=json.readValue(bytes,Map.class);var verification=new LinkedHashMap<String,Object>(Map.of("transferId",transfer,"state","VERIFIED","operation","COMPLETED","versionId","exact-version","checksumType","COMPOSITE","checksumValue",MultipartReceipt.expectedComposite(new MultipartReceiptStore(journal).load(entry,purpose()).parts()),"parts",List.of()));if(alteredStatusField!=null)verification.put(alteredStatusField,alteredStatusField.equals("versionId")?"null":"wrong");body=Map.of("binding",badStatus?Map.of("uploadId","wrong"):binding,"verification",verification);}
                    }
                    else if(path.endsWith("/complete")){
                        completes++;
                        if (completeFailure != 0) {
                            status = completeFailure;
                            decision = "ALREADY_COMPLETED";
                        } else if(failComplete)status=503;
                        else body=Map.of("transferId",transfer,"state","VERIFIED","operation","COMPLETED","versionId",missingVersion?"null":"exact-version","checksumType","COMPOSITE","checksumValue",MultipartReceipt.expectedComposite(new MultipartReceiptStore(journal).load(entry,purpose()).parts()));
                    }else if(path.endsWith("/multipart")||path.endsWith("/part-urls")){
                        if(path.endsWith("/multipart")){creates++;assertEquals(purpose().name(),json.readTree(bytes).get("metadata").get("purpose").asString());}else urls++;
                        if(purpose()==S3TransferReceipt.Purpose.NORMAL)assertEquals("7",exchange.getRequestHeaders().getFirst("X-Worker-Id"));else assertEquals("s".repeat(43),exchange.getRequestHeaders().getFirst("X-Recovery-Secret"));
                        body=Map.of("transferId",transfer,"state","ISSUED","operation","READY","parts",List.of(Map.of("partNumber",1,"size",entry.fileSize(),"sha256",entry.sha256(),"uploadUrl",base()+"/owned?uploadId="+(wrongUpload?"other":"fixed-upload")+"&partNumber=1&signature=private", "requiredHeaders",Map.of("content-length",List.of(Long.toString(entry.fileSize())),"x-amz-checksum-sha256",List.of(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(entry.sha256())))),"expiresAt",Instant.now().plusSeconds(30).toString())));
                    }else fail("예상하지 않은 API 호출입니다.");
                }
                byte[] response = malformedAdopt && path.endsWith("/adopt")
                        ? new byte[]{'{'} : json.writeValueAsBytes(body);
                exchange.sendResponseHeaders(status,status==204?-1:response.length);if(status!=204)exchange.getResponseBody().write(response);
            }catch(Exception failure){throw new RuntimeException(failure);}finally{exchange.close();}
        });server.start();
        client=new WorkerApiClient(new WorkerConfiguration("fixture",URI.create(base()),root,"unused","test-token",Duration.ofSeconds(10)));
        journal=new ResultJournal(root);Path directory=journal.createDirectory(1);var assigned=new AssignedTask(1,1,1,"fixture.blend","Scene",1,"CYCLES","CPU","s".repeat(43),"a".repeat(64),1);
        entry=journal.prepare(assigned,7,directory);Files.createDirectories(directory.resolve("output"));ImageIO.write(new BufferedImage(2,2,BufferedImage.TYPE_INT_ARGB),"png",directory.resolve("output/result.png").toFile());entry=journal.ready(entry,"PNG");
    }
    @AfterEach void close(){client.close();server.stop(0);}
    String base(){return "http://127.0.0.1:"+server.getAddress().getPort();}
    S3TransferReceipt.Purpose purpose(){return decision.equals("NORMAL")?S3TransferReceipt.Purpose.NORMAL:S3TransferReceipt.Purpose.CANDIDATE;}
    MultipartReceipt transfer()throws Exception{return new MultipartSubmission(new ResultJournal(root),client,config).transfer(entry,purpose(),()->{});}
    @Test void normal_finalization_ack_allows_cleanup_without_fallback()throws Exception{
        var policy=new SubmissionRetry.Policy(10,Duration.ofSeconds(3),Duration.ofMillis(1),Duration.ofMillis(2),0);
        var recovery=new SubmissionRecovery(root,client,new SubmissionConfiguration(policy,1024,true,config),delay->{});
        recovery.submit(entry,()->false);assertTrue(recovery.journal().entries().isEmpty());assertEquals(1,creates);assertEquals(1,puts);assertEquals(1,completes);assertEquals(1,finishes);
    }
    @Test void unknown_part_response_resumes_same_upload_and_checksum_after_new_object()throws Exception{
        failPart=true;assertThrows(WorkerApiException.class,this::transfer);assertEquals(MultipartReceipt.Stage.UPLOADING,new MultipartReceiptStore(journal).load(entry,purpose()).stage());
        assertEquals(MultipartReceipt.Stage.SERVER_VERIFIED,transfer().stage());assertEquals(1,creates);assertEquals(1,urls);assertEquals(2,puts);assertEquals(1,completes);
    }
    @Test void durable_successful_part_is_skipped_after_simulated_interruption()throws Exception{
        AtomicInteger budget=new AtomicInteger();assertThrows(IOException.class,()->new MultipartSubmission(journal,client,config).transfer(entry,purpose(),()->{if(budget.incrementAndGet()==3)throw new IOException("완료 요청 전 중단 대역");}));
        assertNotNull(new MultipartReceiptStore(journal).load(entry,purpose()).parts().getFirst().etag());
        transfer();assertEquals(1,puts);assertEquals(1,creates);assertEquals(0,urls);assertEquals(1,completes);
    }
    @Test void complete_unknown_status_recovers_same_binding_without_second_complete()throws Exception{
        failComplete=true;assertThrows(IOException.class,this::transfer);allowStatus=true;
        var policy=new SubmissionRetry.Policy(10,Duration.ofSeconds(3),Duration.ofMillis(1),Duration.ofMillis(2),0);
        assertTrue(new SubmissionRecovery(root,client,new SubmissionConfiguration(policy,1024,true,config),delay->{}).recover());
        assertEquals(1,statusLookups);assertEquals(1,creates);assertEquals(1,puts);assertEquals(1,completes);assertEquals(1,finishes);
    }
    @Test void malformed_verified_status_fields_leave_original_held_and_never_finish()throws Exception{
        failComplete=true;assertThrows(IOException.class,this::transfer);allowStatus=true;var policy=new SubmissionRetry.Policy(10,Duration.ofSeconds(3),Duration.ofMillis(1),Duration.ofMillis(2),0);
        for(String field:List.of("versionId","checksumType","checksumValue","transferId")){alteredStatusField=field;assertFalse(new SubmissionRecovery(root,client,new SubmissionConfiguration(policy,1024,true,config),delay->{}).recover());assertTrue(new MultipartReceiptStore(journal).load(entry,purpose()).held());assertTrue(Files.exists(journal.output(entry)));}
        assertEquals(4,statusLookups);assertEquals(0,finishes);assertEquals(1,completes);
    }
    @Test void denied_missing_unavailable_and_timeout_status_keep_held_receipt_unchanged()throws Exception{
        failComplete=true;assertThrows(IOException.class,this::transfer);var path=journal.directory(entry).resolve("s3-multipart-NORMAL.json");byte[] before=Files.readAllBytes(path);
        var policy=new SubmissionRetry.Policy(10,Duration.ofSeconds(3),Duration.ofMillis(1),Duration.ofMillis(2),0);
        for(int code:List.of(403,404,503)){statusFailureCode=code;assertFalse(new SubmissionRecovery(root,client,new SubmissionConfiguration(policy,1024,true,config),delay->{}).recover());assertArrayEquals(before,Files.readAllBytes(path));}
        statusTimeout=true;assertFalse(new SubmissionRecovery(root,client,new SubmissionConfiguration(policy,1024,true,config),delay->{}).recover());assertArrayEquals(before,Files.readAllBytes(path));assertEquals(4,statusLookups);assertEquals(1,creates);assertEquals(1,completes);assertEquals(0,finishes);assertTrue(Files.exists(journal.output(entry)));
    }
    @Test void status_lookup_consumes_existing_request_budget_before_finalizer()throws Exception{
        failComplete=true;assertThrows(IOException.class,this::transfer);allowStatus=true;
        var policy=new SubmissionRetry.Policy(1,Duration.ofSeconds(3),Duration.ofMillis(1),Duration.ofMillis(2),0);
        assertFalse(new SubmissionRecovery(root,client,new SubmissionConfiguration(policy,1024,true,config),delay->{}).recover());
        assertEquals(1,statusLookups);assertEquals(0,finishes);assertTrue(Files.exists(journal.output(entry)));
    }
    @Test void changed_status_binding_preserves_held_source_and_never_finalizes()throws Exception{
        failComplete=true;assertThrows(IOException.class,this::transfer);allowStatus=true;badStatus=true;
        var policy=new SubmissionRetry.Policy(10,Duration.ofSeconds(3),Duration.ofMillis(1),Duration.ofMillis(2),0);
        assertFalse(new SubmissionRecovery(root,client,new SubmissionConfiguration(policy,1024,true,config),delay->{}).recover());assertTrue(Files.exists(journal.output(entry)));assertTrue(new MultipartReceiptStore(journal).load(entry,purpose()).held());assertEquals(1,statusLookups);assertEquals(0,finishes);assertEquals(1,completes);
    }
    @Test void complete_response_failure_is_held_and_never_guessed_or_repeated()throws Exception{
        failComplete=true;assertThrows(WorkerApiException.class,this::transfer);var stored=new MultipartReceiptStore(journal).load(entry,purpose());assertTrue(stored.held());assertEquals(MultipartReceipt.Stage.COMPLETE_STARTED,stored.stage());
        int before=requests;assertThrows(IOException.class,this::transfer);assertEquals(before,requests);assertEquals(1,completes);assertTrue(Files.exists(journal.output(entry)));
    }
    @Test void missing_exact_version_is_held()throws Exception{missingVersion=true;assertThrows(IOException.class,this::transfer);assertTrue(new MultipartReceiptStore(journal).load(entry,purpose()).held());}
    @Test void changed_upload_id_is_rejected_without_reupload()throws Exception{
        failPart=true;assertThrows(WorkerApiException.class,this::transfer);wrongUpload=true;assertThrows(IOException.class,this::transfer);assertEquals(1,puts);assertTrue(new MultipartReceiptStore(journal).load(entry,purpose()).held());
    }
    @Test void candidate_uses_existing_recovery_credentials()throws Exception{decision="UPLOAD";assertEquals(S3TransferReceipt.Purpose.CANDIDATE,transfer().purpose());assertEquals(1,creates);}
    @Test void prepared_record_with_unknown_create_result_never_recreates()throws Exception{
        var store=new MultipartReceiptStore(journal);store.save(entry,MultipartReceipt.prepare(entry,journal.output(entry),purpose(),config.partBytes()));
        assertThrows(IOException.class,this::transfer);assertTrue(store.load(entry,purpose()).held());assertEquals(0,requests);assertEquals(0,creates);
    }
    @Test void lost_finish_response_replays_authenticated_finalizer_before_general_completed_check()throws Exception{
        loseFinish=true;var first=new SubmissionConfiguration(new SubmissionRetry.Policy(6,Duration.ofSeconds(3),Duration.ofMillis(1),Duration.ofMillis(2),0),1024,true,config);
        assertThrows(IOException.class,()->new SubmissionRecovery(root,client,first,delay->{}).submit(entry,()->false));
        var pending=new MultipartReceiptStore(journal).load(entry,S3TransferReceipt.Purpose.NORMAL);assertEquals(MultipartReceipt.Stage.FINISH_STARTED,pending.stage());assertFalse(pending.held());assertEquals("ALREADY_COMPLETED",decision);
        var next=new SubmissionConfiguration(new SubmissionRetry.Policy(10,Duration.ofSeconds(3),Duration.ofMillis(1),Duration.ofMillis(2),0),1024,true,config);
        assertTrue(new SubmissionRecovery(root,client,next,delay->{}).recover());assertEquals(2,finishes);assertEquals(1,creates);assertEquals(1,puts);assertEquals(1,completes);
    }
    @Test void conflicting_output_does_not_discard_local_source_via_general_candidate_decision()throws Exception{
        conflictingOutput=true;var policy=new SubmissionRetry.Policy(10,Duration.ofSeconds(3),Duration.ofMillis(1),Duration.ofMillis(2),0);
        assertThrows(IOException.class,()->new SubmissionRecovery(root,client,new SubmissionConfiguration(policy,1024,true,config),delay->{}).submit(entry,()->false));
        assertTrue(Files.exists(journal.output(entry)));assertTrue(new MultipartReceiptStore(journal).load(entry,S3TransferReceipt.Purpose.NORMAL).held());assertEquals(1,finishes);
    }
    @ParameterizedTest
    @ValueSource(ints = {5, 6, 10})
    void candidate_finishes_without_reconnect_even_at_upload_budget(int budget) throws Exception {
        decision = "UPLOAD";
        loseFinish = budget != 5;
        assertTrue(candidateRecovery(budget).recover());
        assertEquals(budget == 5 ? 1 : 2, adopts);
        assertEquals(1, checks);
        assertEquals(1, creates);
        assertEquals(1, puts);
        assertEquals(1, completes);
        assertEquals(0, finishes);
        assertTrue(journal.entries().isEmpty());
    }

    private SubmissionRecovery candidateRecovery(int budget) throws IOException {
        var policy = new SubmissionRetry.Policy(budget, Duration.ofSeconds(10),
                Duration.ofMillis(1), Duration.ofMillis(2), 0);
        return new SubmissionRecovery(root, client, new SubmissionConfiguration(policy, 1024, true, config), delay -> {});
    }

    @Test void repeated_candidate_failures_stop_after_one_extra_round_and_block_claim() throws Exception {
        decision = "UPLOAD";
        rejectAdopt = true;
        assertFalse(candidateRecovery(6).recover());
        assertEquals(7, adopts);
        assertEquals(1, checks);
        assertEquals(1, puts);
        assertEquals(MultipartReceipt.Stage.FINISH_STARTED, candidateReceipt().stage());
        assertFalse(candidateReceipt().held());
        journal.verify(entry);
        rejectAdopt = false;
        assertTrue(restart());
        assertEquals(8, adopts);
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 10})
    void changed_candidate_transfer_blocks_retry_in_both_rounds(int budget) throws Exception {
        decision = "UPLOAD";
        rejectAdopt = true;
        var file = journal.directory(entry).resolve("s3-multipart-CANDIDATE.json");
        var policy = new SubmissionRetry.Policy(budget, Duration.ofSeconds(10),
                Duration.ofMillis(1), Duration.ofMillis(2), 0);
        var recovery = new SubmissionRecovery(root, client, new SubmissionConfiguration(policy, 1024, true, config),
                delay -> {
                    try {
                        Files.writeString(file, Files.readString(file).replace(transfer.toString(), UUID.randomUUID().toString()));
                    } catch (IOException failure) {
                        fail("후보 영수증 변경에 실패했습니다.", failure);
                    }
                });
        assertFalse(recovery.recover());
        assertNotEquals(transfer, candidateReceipt().transferId());
        assertEquals(1, adopts);
        assertEquals(1, checks);
        assertEquals(1, puts);
        journal.verify(entry);
    }

    @Test void fresh_candidate_conflict_is_held_without_an_extra_round() throws Exception {
        decision = "UPLOAD";
        conflictingOutput = true;
        assertFalse(candidateRecovery(6).recover());
        assertEquals(1, adopts);
        assertTrue(candidateReceipt().held());
        assertFalse(restart());
        assertEquals(1, adopts);
        journal.verify(entry);
    }

    MultipartReceipt candidateReceipt() throws IOException {
        return new MultipartReceiptStore(journal).load(entry, S3TransferReceipt.Purpose.CANDIDATE);
    }

    boolean restart() throws Exception {
        var policy = new SubmissionRetry.Policy(1, Duration.ofSeconds(3), Duration.ofMillis(1), Duration.ofMillis(2), 0);
        return new SubmissionRecovery(root, client, new SubmissionConfiguration(policy, 1024, true, config), delay -> {}).recover();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACCEPTED", "CANCELLED", "ROUND_CHANGED", "ALREADY_COMPLETED"})
    void candidate_restart_cleans_only_after_final_disposition(String result) throws Exception {
        decision = "UPLOAD";
        transfer();
        disposition = result;
        int before = requests;
        assertTrue(restart());
        assertEquals(before + 1, requests);
        assertEquals(1, adopts);
        assertTrue(journal.entries().isEmpty());
    }

    @Test void lost_adoption_response_replays_only_same_adoption() throws Exception {
        decision = "UPLOAD";
        transfer();
        int before = requests;
        loseFinish = true;
        assertFalse(restart());
        assertEquals(MultipartReceipt.Stage.FINISH_STARTED, candidateReceipt().stage());
        assertFalse(candidateReceipt().held());
        assertTrue(restart());
        assertEquals(2, adopts);
        assertEquals(before + 2, requests);
        assertTrue(journal.entries().isEmpty());
    }

    @Test void acknowledged_candidate_needs_no_remote_request() throws Exception {
        decision = "UPLOAD";
        var receipt = transfer();
        for (var stage : List.of(MultipartReceipt.Stage.FINISH_STARTED, MultipartReceipt.Stage.FINAL_ACKNOWLEDGED)) {
            receipt = receipt.copy(purpose(), stage, transfer, receipt.uploadId(), receipt.targetFingerprint(),
                    receipt.parts(), receipt.exactVersionId(), receipt.composite(), false);
            new MultipartReceiptStore(journal).save(entry, receipt);
        }
        int before = requests;
        assertTrue(restart());
        assertEquals(before, requests);
        assertTrue(journal.entries().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"conflict", "unknown", "corrupt", "changed", "complete"})
    void unsafe_candidate_blocks_claim_and_fallback(String scenario) throws Exception {
        decision = "UPLOAD";
        if (scenario.equals("complete")) {
            failComplete = true;
            assertThrows(IOException.class, this::transfer);
        } else transfer();
        switch (scenario) {
            case "conflict" -> conflictingOutput = true;
            case "unknown" -> disposition = "UPLOAD";
            case "corrupt" -> Files.writeString(journal.directory(entry).resolve("s3-multipart-CANDIDATE.json"), "{");
            case "changed" -> Files.writeString(journal.output(entry), "changed");
        }
        int before = requests;
        assertFalse(restart());
        assertFalse(restart());
        int expected = conflictingOutput || disposition.equals("UPLOAD") ? 1 : 0;
        assertEquals(expected, adopts);
        assertEquals(before + expected, requests);
        assertTrue(Files.exists(journal.output(entry)));
        if (expected == 1) assertTrue(candidateReceipt().held());
    }

    private SubmissionRecovery recoveryWithRetries() throws IOException {
        var policy = new SubmissionRetry.Policy(20, Duration.ofSeconds(15), Duration.ofMillis(1), Duration.ofMillis(2), 0);
        return new SubmissionRecovery(root, client, new SubmissionConfiguration(policy, 1024, true, config), delay -> {});
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void new_normal_retries_only_finalize_in_same_round(boolean disconnect) throws Exception {
        disconnectFinalize = disconnect;
        loseFinish = !disconnect;
        assertTrue(recoveryWithRetries().recover());
        assertEquals(2, finishes);
        assertEquals(1, checks);
        assertEquals(1, creates);
        assertEquals(1, puts);
        assertEquals(1, completes);
        assertTrue(journal.entries().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(ints = {409, 503})
    void candidate_complete_failure_cannot_fall_back_to_check(int status) throws Exception {
        decision = "UPLOAD";
        completeFailure = status;
        assertFalse(recoveryWithRetries().recover());
        assertEquals(1, checks);
        assertEquals(1, completes);
        assertEquals(0, adopts);
        assertTrue(candidateReceipt().held());
        assertEquals(MultipartReceipt.Stage.COMPLETE_STARTED, candidateReceipt().stage());
        journal.verify(entry);
    }

    @Test void malformed_adopt_blocks_claim_and_holds_original() throws Exception {
        decision = "UPLOAD";
        transfer();
        malformedAdopt = true;
        assertFalse(recoveryWithRetries().recover());
        assertTrue(candidateReceipt().held());
        assertFalse(restart());
        assertEquals(1, adopts);
        assertEquals(0, checks);
        journal.verify(entry);
    }

    @Test void failed_ack_write_preserves_original_and_finish_intent() throws Exception {
        decision = "UPLOAD";
        transfer();
        var failedWrites = new AtomicInteger();
        var failingJournal = new ResultJournal(root, (source, target) -> {
            if (Files.readString(source).contains("FINAL_ACKNOWLEDGED")) {
                failedWrites.incrementAndGet();
                throw new IOException("최종 응답 저장 실패 대역");
            }
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        });
        var policy = new SubmissionRetry.Policy(20, Duration.ofSeconds(15), Duration.ofMillis(1), Duration.ofMillis(2), 0);
        var recovery = new SubmissionRecovery(failingJournal, client,
                new SubmissionConfiguration(policy, 1024, true, config), delay -> {});
        assertFalse(recovery.recover());
        assertEquals(1, failedWrites.get());
        assertEquals(MultipartReceipt.Stage.FINISH_STARTED, candidateReceipt().stage());
        journal.verify(entry);
        assertTrue(restart());
        assertEquals(2, adopts);
        assertEquals(0, checks);
    }

    @Test void same_round_partial_upload_resumes_existing_session() throws Exception {
        failPart = true;
        assertTrue(recoveryWithRetries().recover());
        assertEquals(1, creates);
        assertEquals(1, urls);
        assertEquals(2, puts);
        assertEquals(1, completes);
        assertEquals(1, finishes);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "mixed", "corrupt"})
    void changed_receipts_between_retries_block_general_review(String change) throws Exception {
        loseFinish = true;
        var normal = journal.directory(entry).resolve("s3-multipart-NORMAL.json");
        var policy = new SubmissionRetry.Policy(20, Duration.ofSeconds(15), Duration.ofMillis(1), Duration.ofMillis(2), 0);
        var recovery = new SubmissionRecovery(root, client, new SubmissionConfiguration(policy, 1024, true, config),
                delay -> {
                    try {
                        switch (change) {
                            case "missing" -> Files.delete(normal);
                            case "mixed" -> Files.writeString(normal.resolveSibling("s3-multipart-CANDIDATE.json"),
                                    Files.readString(normal).replace("NORMAL", "CANDIDATE"));
                            case "corrupt" -> Files.writeString(normal, "{");
                        }
                    } catch (IOException failure) {
                        fail("재시도 전 영수증 변경에 실패했습니다.", failure);
                    }
                });
        assertFalse(recovery.recover());
        assertEquals(1, finishes);
        assertEquals(1, checks);
        journal.verify(entry);
    }
}
