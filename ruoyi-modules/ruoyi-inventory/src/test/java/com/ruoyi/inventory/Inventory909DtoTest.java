package com.ruoyi.inventory;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruoyi.inventory.controller.Inventory909Json;
import com.ruoyi.inventory.domain.dto.Inventory909ErrorResponse;
import com.ruoyi.inventory.domain.dto.Inventory909JobRequest;
import com.ruoyi.inventory.domain.dto.Inventory909JobStatus;
import com.ruoyi.inventory.domain.dto.Inventory909UploadResponse;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 909 DTO 映射：请求（outputs/sspl_groups/package_kind/disposal_mode/sspl_result_sheet/params/files）、
 * 状态响应（含 issue_counts、errors、downloadable）与错误体形状。
 */
class Inventory909DtoTest
{
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void mapsJobRequestContract() throws Exception
    {
        String json = "{"
                + "\"outputs\":[\"sspl\",\"mi\",\"word\"],"
                + "\"sspl_groups\":[\"cpc\",\"ideal\"],"
                + "\"package_kind\":\"complete\","
                + "\"disposal_mode\":\"linked\","
                + "\"sspl_result_sheet\":\"SSPL(IDEAL)\","
                + "\"params\":{\"file_no\":\"973HZ2278\",\"version\":\"B\",\"msn\":\"10216\","
                + "\"eff\":\"10220\",\"config_as_of\":\"2026-09-14\"},"
                + "\"files\":{\"cpc_sspl\":\"f_11111111111111111111111111111111\"}"
                + "}";
        Inventory909JobRequest request = mapper.readValue(json.getBytes(StandardCharsets.UTF_8),
                Inventory909JobRequest.class);

        assertEquals(Arrays.asList("sspl", "mi", "word"), request.getOutputs());
        assertEquals(Arrays.asList("cpc", "ideal"), request.getSsplGroups());
        assertEquals("complete", request.getPackageKind());
        assertEquals("linked", request.getDisposalMode());
        assertEquals("SSPL(IDEAL)", request.getSsplResultSheet());
        assertNotNull(request.getParams());
        assertEquals("973HZ2278", request.getParams().getFileNo());
        assertEquals("B", request.getParams().getVersion());
        assertEquals("10216", request.getParams().getMsn());
        assertEquals("10220", request.getParams().getEff());
        assertEquals("2026-09-14", request.getParams().getConfigAsOf());
        assertEquals("f_11111111111111111111111111111111", request.getFiles().get("cpc_sspl"));
    }

    @Test
    void preservesMsnLeadingZerosAndEmptyEff() throws Exception
    {
        String json = "{\"params\":{\"msn\":\"000012\"},\"outputs\":[\"word\"]}";
        Inventory909JobRequest request = mapper.readValue(json.getBytes(StandardCharsets.UTF_8),
                Inventory909JobRequest.class);
        assertEquals("000012", request.getParams().getMsn());
        assertNull(request.getParams().getEff());
    }

    @Test
    void mapsJobStatusResponse() throws Exception
    {
        String json = "{"
                + "\"job_id\":\"j_11111111111111111111111111111111\",\"status\":\"succeeded\","
                + "\"phase\":\"done\","
                + "\"phases\":[{\"name\":\"materialize\",\"state\":\"done\","
                + "\"started_at\":\"2026-12-09T15:00:00+08:00\",\"finished_at\":\"2026-12-09T15:00:01+08:00\"}],"
                + "\"attempt\":1,\"package_kind\":\"complete\","
                + "\"outputs\":[\"sspl\",\"mi\",\"word\"],\"sspl_groups\":[\"cpc\",\"ideal\"],"
                + "\"has_issues\":true,\"issue_counts\":{\"sheet2_rows\":1,\"sheet3_rows\":2,\"sheet4_rows\":3},"
                + "\"params\":{\"file_no\":\"973HZ2278\",\"version\":\"B\",\"msn\":\"10216\",\"eff\":\"10220\"},"
                + "\"zip_name\":\"973HZ2278_B版_C909_10216_清册成果.zip\","
                + "\"warnings\":[],\"notes\":[],"
                + "\"errors\":[{\"code\":\"NO_MATCHED_RECORDS\",\"message\":\"处置无匹配\","
                + "\"role\":\"disposal_modules\",\"details\":{\"count\":0}}],"
                + "\"downloadable\":true,"
                + "\"download_url\":\"/api/v1/inventory909/jobs/j_11111111111111111111111111111111/download\","
                + "\"created_at\":\"2026-12-09T14:59:00+08:00\","
                + "\"updated_at\":\"2026-12-09T15:00:02+08:00\","
                + "\"started_at\":\"2026-12-09T15:00:00+08:00\",\"finished_at\":null"
                + "}";
        Inventory909JobStatus status = mapper.readValue(json.getBytes(StandardCharsets.UTF_8),
                Inventory909JobStatus.class);

        assertEquals("j_11111111111111111111111111111111", status.getJobId());
        assertEquals("succeeded", status.getStatus());
        assertEquals("done", status.getPhase());
        assertEquals(1, status.getPhases().size());
        assertEquals("materialize", status.getPhases().get(0).getName());
        assertEquals("done", status.getPhases().get(0).getState());
        assertEquals(Integer.valueOf(1), status.getAttempt());
        assertEquals("complete", status.getPackageKind());
        assertEquals(Arrays.asList("sspl", "mi", "word"), status.getOutputs());
        assertEquals(Arrays.asList("cpc", "ideal"), status.getSsplGroups());
        assertTrue(status.getHasIssues());
        assertEquals(Integer.valueOf(1), status.getIssueCounts().get("sheet2_rows"));
        assertEquals(Integer.valueOf(3), status.getIssueCounts().get("sheet4_rows"));
        assertEquals("10216", status.getParams().getMsn());
        assertEquals("973HZ2278_B版_C909_10216_清册成果.zip", status.getZipName());
        assertEquals(1, status.getErrors().size());
        assertEquals("NO_MATCHED_RECORDS", status.getErrors().get(0).getCode());
        assertEquals("disposal_modules", status.getErrors().get(0).getRole());
        assertEquals(Integer.valueOf(0), status.getErrors().get(0).getDetails().get("count"));
        assertTrue(status.getDownloadable());
        assertEquals("/api/v1/inventory909/jobs/j_11111111111111111111111111111111/download",
                status.getDownloadUrl());
        assertNull(status.getFinishedAt());
    }

    @Test
    void mapsUploadResponse() throws Exception
    {
        String json = "{\"file_id\":\"f_22222222222222222222222222222222\",\"role\":\"cpc_sspl\","
                + "\"name\":\"cpc_sspl.xlsx\",\"bytes\":5157,\"sha256\":\"83a4\","
                + "\"created_at\":\"2026-12-09T15:00:00+08:00\"}";
        Inventory909UploadResponse response = mapper.readValue(json.getBytes(StandardCharsets.UTF_8),
                Inventory909UploadResponse.class);
        assertEquals("f_22222222222222222222222222222222", response.getFileId());
        assertEquals("cpc_sspl", response.getRole());
        assertEquals("cpc_sspl.xlsx", response.getName());
        assertEquals(Long.valueOf(5157), response.getBytes());
        assertEquals("83a4", response.getSha256());
    }

    @Test
    void errorEnvelopeKeepsCodeMessageRoleDetails() throws Exception
    {
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("missing", Arrays.asList("ideal_single", "ideal_system_single"));
        Inventory909ErrorResponse response = Inventory909ErrorResponse.of("MISSING_ROLE",
                "缺少必需角色", "ideal_single", details);

        JsonNode tree = mapper.readTree(Inventory909Json.write(response));
        assertEquals("MISSING_ROLE", tree.path("error").path("code").asText());
        assertEquals("缺少必需角色", tree.path("error").path("message").asText());
        assertEquals("ideal_single", tree.path("error").path("role").asText());
        assertEquals("ideal_single", tree.path("error").path("details").path("missing").get(0).asText());
        // role 为空时也保留 null 字段（契约 §3 固定形状）
        JsonNode nullRole = mapper.readTree(Inventory909Json.write(
                Inventory909ErrorResponse.of("NOT_CONFIGURED", "未配置", null, null)));
        assertTrue(nullRole.path("error").has("role"));
        assertTrue(nullRole.path("error").path("role").isNull());
        assertTrue(nullRole.path("error").path("details").isObject());
    }

    @Test
    void statusErrorsReuseErrorDtoList() throws Exception
    {
        String json = "{\"errors\":[{\"code\":\"INTERNAL\",\"message\":\"boom\","
                + "\"role\":null,\"details\":{\"log_id\":\"abc\"}}]}";
        Inventory909JobStatus status = mapper.readValue(json.getBytes(StandardCharsets.UTF_8),
                Inventory909JobStatus.class);
        List<?> errors = status.getErrors();
        assertEquals(1, errors.size());
        assertEquals("abc", ((com.ruoyi.inventory.domain.dto.Inventory909Error) errors.get(0))
                .getDetails().get("log_id"));
    }
}
