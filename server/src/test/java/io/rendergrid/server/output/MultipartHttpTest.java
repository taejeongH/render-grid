package io.rendergrid.server.output;

import io.rendergrid.server.common.config.InternalApiAuthenticationFilter;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.output.controller.ResultTransferMultipartController;
import io.rendergrid.server.domain.output.dto.MultipartTransferResponse;
import io.rendergrid.server.domain.output.dto.MultipartStatusRequest;
import io.rendergrid.server.domain.output.dto.MultipartStatusResponse;
import io.rendergrid.server.domain.output.service.ResultTransferMultipartService;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** HTTP 매핑·공통 인증만 검사하며 저장소/PG 호출 대역과 구분한다. */
class MultipartHttpTest {
    final ResultTransferMultipartService service=mock(ResultTransferMultipartService.class);
    MockMvc mvc;
    static final String BASE="/api/v1/internal/attempts/2/result-transfers/multipart";
    @BeforeEach void setup(){
        mvc=MockMvcBuilders.standaloneSetup(new ResultTransferMultipartController(service)).setControllerAdvice(new GlobalExceptionHandler())
            .addFilters(new InternalApiAuthenticationFilter(new WorkerProperties("test-token",Duration.ofSeconds(60)))).build();
    }
    @Test void internal_authentication_is_mandatory()throws Exception{
        mvc.perform(post(BASE).servletPath(BASE).contentType("application/json").content("{}" )).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }
    @Test void create_is_no_store_and_candidate_secret_is_forwarded()throws Exception{
        UUID id=UUID.randomUUID();when(service.create(eq(2L),isNull(),eq("fixture-secret"),any())).thenReturn(new MultipartTransferResponse(id,"ISSUED","READY",null,null,null,List.of()));
        mvc.perform(post(BASE).servletPath(BASE).header("Authorization","Bearer test-token").header("X-Recovery-Secret","fixture-secret")
            .contentType("application/json").content(JsonMapper.builder().build().writeValueAsString(MultipartPlanTest.plan())))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andExpect(jsonPath("$.transferId").value(id.toString()));
        verify(service).create(eq(2L),isNull(),eq("fixture-secret"),any());
    }
    @Test void worker_supplied_storage_target_and_missing_plan_are_invalid()throws Exception{
        String body=JsonMapper.builder().build().writeValueAsString(MultipartPlanTest.plan());
        for(String value:List.of("{}",body.substring(0,body.length()-1)+",\"bucket\":\"other\"}"))
            mvc.perform(post(BASE).servletPath(BASE).header("Authorization","Bearer test-token").header("X-Worker-Id","7")
                .contentType("application/json").content(value)).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
    @Test void status_requires_internal_auth_and_returns_no_store_without_urls()throws Exception{
        UUID id=UUID.randomUUID();String path=BASE+"/"+id+"/status";var request=new MultipartStatusRequest("upload","e".repeat(64),MultipartPlanTest.plan(),MultipartPlanTest.manifest());String body=JsonMapper.builder().build().writeValueAsString(request);
        mvc.perform(post(path).servletPath(path).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        when(service.status(eq(2L),eq(id),eq(7L),any())).thenReturn(new MultipartStatusResponse(request,new MultipartTransferResponse(id,"VERIFIED","COMPLETED","v1","COMPOSITE","fixture-composite",List.of())));
        mvc.perform(post(path).servletPath(path).header("Authorization","Bearer test-token").header("X-Worker-Id","7").contentType("application/json").content(body)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andExpect(jsonPath("$.verification.parts").isEmpty());
        mvc.perform(post(path).servletPath(path).header("Authorization","Bearer test-token").header("X-Worker-Id","7").contentType("application/json").content(body.substring(0,body.length()-1)+",\"bucket\":\"forged\"}")).andExpect(status().isBadRequest());
        verify(service,times(1)).status(eq(2L),eq(id),eq(7L),any());
    }
    @Test void empty_control_bodies_cannot_override_locator_or_upload_id()throws Exception{
        String path=BASE+"/"+UUID.randomUUID()+"/abort";
        mvc.perform(post(path).servletPath(path).header("Authorization","Bearer test-token").header("X-Worker-Id","7")
            .contentType("application/json").content("{\"uploadId\":\"other\"}")).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
}
