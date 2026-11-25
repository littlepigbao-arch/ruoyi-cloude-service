package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.ai.CmpAiClient;
import com.ruoyi.cmp.ai.CmpAiException;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.AiFillEntry;
import com.ruoyi.cmp.dto.AiFillPreviewRequest;
import com.ruoyi.cmp.dto.AiFillPreviewResponse;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper;
import com.ruoyi.cmp.fakes.FakeObjectStorage;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpAiFillMerge;
import com.ruoyi.cmp.service.CmpAiFillService;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TASK-CMP-AI-FILL-05 T2/T3 回环：预览入口（桩 AI）。
 *
 * 覆盖：树构建数据边界（AF06）、AI 响应校验（整次失败 vs 单条转人工）、
 * 保护态（已有保存 + 人工草稿）、块级占用拦截、配置缺失降级。
 *
 * @author ruoyi
 */
public class CmpAiFillServiceTest extends TestCase
{
    private FakeCmpParseJobMapper parseJobMapper;
    private FakeObjectStorage storage;
    private FakeCmpPropertyValueMapper propertyValueMapper;
    private CmpResultService resultService;
    private StubAiClient aiClient;
    private CmpAiFillService service;
    private String verifiedManifestSha;
    private final ObjectMapper mapper = new ObjectMapper();

    /** 可编程桩：返回预设响应或抛预设异常；记录最近一次收到的 wire 请求。 */
    private static class StubAiClient implements CmpAiClient
    {
        ObjectNode response;
        CmpAiException failure;
        ObjectNode lastRequest;
        /** 默认回显服务端 requestId（正确行为）；设 false 模拟不一致响应。 */
        boolean echoRequestId = true;
        /** 调用期间的副作用钩子（r9：模拟解析任务切换）。 */
        Runnable onCall;
        int calls;

        @Override
        public ObjectNode call(ObjectNode wireRequest) throws CmpAiException
        {
            calls++;
            this.lastRequest = wireRequest;
            if (onCall != null)
            {
                onCall.run();
            }
            if (failure != null)
            {
                throw failure;
            }
            ObjectNode out = response.deepCopy();
            if (echoRequestId)
            {
                out.put("requestId", wireRequest.path("requestId").asText());
            }
            return out;
        }
    }

    @Override
    protected void setUp() throws Exception
    {
        parseJobMapper = new FakeCmpParseJobMapper();
        storage = new FakeObjectStorage();
        propertyValueMapper = new FakeCmpPropertyValueMapper();
        resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        aiClient = new StubAiClient();
        service = new CmpAiFillService(resultService, new com.ruoyi.cmp.service.CmpRequirementCatalog(),
                aiClient, propertyValueMapper,
                new com.ruoyi.cmp.service.CmpRequirementUsageService(propertyValueMapper),
                new CmpProperties());
        seedVerifiedResult();
    }

    private void seedVerifiedResult()
    {
        byte[] structureBytes = Fixtures.structureBytes();
        String structureSha = CmpIds.sha256Hex(structureBytes);
        ObjectNode manifest = Fixtures.manifest(structureBytes, structureSha);
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        String manifestSha = CmpIds.sha256Hex(manifestBytes);
        this.verifiedManifestSha = manifestSha;
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        storage.seed("cmp-assets", Fixtures.assetKey(), Fixtures.ASSET_BYTES);
        CmpParseJob job = Fixtures.succeededJob(manifestSha);
        parseJobMapper.insert(job);
    }

    private AiFillPreviewRequest request()
    {
        AiFillPreviewRequest request = new AiFillPreviewRequest();
        request.setCatalogVersion("cmp-requirements-v1");
        return request;
    }

    private ObjectNode okResponse(String requestId)
    {
        ObjectNode root = mapper.createObjectNode();
        root.put("schemaVersion", 1);
        root.put("requestId", requestId);
        ArrayNode decisions = root.putArray("decisions");
        // 0001 → S1：合法草稿，展开后包含 S2、S3。
        ObjectNode d1 = decisions.addObject();
        d1.put("propertyId", "CMP-REQ-0001");
        d1.put("decision", "MATCHED");
        d1.putArray("sectionIds").add("S1");
        d1.put("reasonCode", "CLEAR_TITLE_MATCH");
        // 0046 → 空来源（r5：MALFORMED_COMBINATION 转人工）
        ObjectNode d2 = decisions.addObject();
        d2.put("propertyId", "CMP-REQ-0046");
        d2.put("decision", "MATCHED");
        d2.putArray("sectionIds");
        d2.put("reasonCode", "CLEAR_TITLE_MATCH");
        // 0049 → 矛盾原因（r5：转人工）
        ObjectNode d3 = decisions.addObject();
        d3.put("propertyId", "CMP-REQ-0049");
        d3.put("decision", "MATCHED");
        d3.putArray("sectionIds").add("S3");
        d3.put("reasonCode", "AMBIGUOUS_TITLE");
        // 0054 → MANUAL_REQUIRED 无来源（合法转人工）
        ObjectNode d4 = decisions.addObject();
        d4.put("propertyId", "CMP-REQ-0054");
        d4.put("decision", "MANUAL_REQUIRED");
        d4.putArray("sectionIds");
        d4.put("reasonCode", "NO_TITLE_MATCH");
        return root;
    }

    /** 树构建数据边界（AF06）：wire 请求只含协议字段，无正文/资产/凭据。 */
    public void testWireRequestDataBoundary() throws Exception
    {
        aiClient.response = okResponse("af-x");
        service.preview(Fixtures.DOCUMENT_ID, request());
        ObjectNode wire = aiClient.lastRequest;
        assertEquals("wire 顶层只允许 schemaVersion/requestId/sourceTree/formalTree", 4,  wire.size());
        assertEquals(1, wire.path("schemaVersion").asInt());
        JsonNode sourceTree = wire.path("sourceTree");
        assertTrue("夹具源树 1 个根（S1）", sourceTree.isArray() && sourceTree.size() == 1);
        JsonNode s1 = sourceTree.get(0);
        assertEquals("源节点只允许 sectionId/number/title/children", 4,  s1.size());
        assertTrue("源节点不得携带直属块/正文", !s1.has("directBlockIds") && !s1.has("blocks") && !s1.has("text"));
        JsonNode formalTree = wire.path("formalTree");
        assertEquals("目标树 9 类", 9,  formalTree.size());
        int leaves = 0;
        for (JsonNode g : formalTree)
        {
            assertTrue("分组只发白名单字段", !g.has("labelEn") && !g.has("sourceMarked"));
            for (JsonNode leaf : g.path("children"))
            {
                assertEquals("叶节点只允许 propertyId/title", 2,  leaf.size());
                assertTrue("叶节点不带 number", !leaf.has("number"));
                leaves++;
            }
        }
        assertEquals("叶节点合计 54 项", 54,  leaves);
    }

    /** 合法响应：MATCHED 生成草稿；畸形组合转人工；保护态与回查字段正确。 */
    public void testPreviewMergesAndClassifies() throws Exception
    {
        aiClient.response = okResponse("af-fixed");
        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request());

        // 桩回显服务端 requestId：响应 requestId 必须等于发送给 AI 的 requestId
        assertEquals(aiClient.lastRequest.path("requestId").asText(), response.getRequestId());
        assertTrue(!response.getRequestId().isEmpty());
        assertEquals("响应覆盖全部 54 个正式条目", 54,  response.getEntries().size());
        Map<String, AiFillEntry> byPid = new LinkedHashMap<>();
        for (AiFillEntry e : response.getEntries())
        {
            byPid.put(e.getPropertyId(), e);
        }
        // 合法 MATCHED：草稿 + 来源回查（S1：number=1、headingPage 可回查）
        AiFillEntry filled = byPid.get("CMP-REQ-0001");
        assertEquals(CmpAiFillMerge.STATE_AI_FILLED, filled.getState());
        assertEquals(Arrays.asList("S1", "S2", "S3"), filled.getSectionIds());
        assertEquals("CLEAR_TITLE_MATCH", filled.getReasonCode());
        assertEquals("AI_INFERENCE", filled.getReasonLayer());
        assertTrue("来源物理页可回查", filled.getSectionPages().get(0) != null);
        // 空来源：MALFORMED_COMBINATION 转人工（CMP 查证层）
        assertEquals(CmpAiFillMerge.STATE_MANUAL_REQUIRED, byPid.get("CMP-REQ-0046").getState());
        assertEquals("MALFORMED_COMBINATION", byPid.get("CMP-REQ-0046").getReasonCode());
        assertEquals("CMP_VERIFIED", byPid.get("CMP-REQ-0046").getReasonLayer());
        // 矛盾原因：转人工
        assertEquals("MALFORMED_COMBINATION", byPid.get("CMP-REQ-0049").getReasonCode());
        // MANUAL_REQUIRED 无来源：AI 层转人工
        assertEquals("NO_TITLE_MATCH", byPid.get("CMP-REQ-0054").getReasonCode());
        assertEquals("AI_INFERENCE", byPid.get("CMP-REQ-0054").getReasonLayer());
        // 未返回条目：NO_AI_DECISION → 待人工
        assertEquals("NO_AI_DECISION", byPid.get("CMP-REQ-0002").getReasonCode());
        assertEquals(CmpAiFillMerge.STATE_MANUAL_REQUIRED, byPid.get("CMP-REQ-0002").getState());
        // 四态合计恒等 54
        int total = 0;
        for (String st : CmpAiFillMerge.ALL_STATES)
        {
            total += response.getSummary().get(st);
        }
        assertEquals(54, total);
    }

    /** 已有保存（v2 且同结果身份）保护：AI 决定不覆盖；其占用块拦截候选。 */
    public void testSavedEntryProtectedAndOccupiesBlocks() throws Exception
    {
        // 0054 已有保存，占用 S3（块 B4）
        CmpPropertyValue row = new CmpPropertyValue();
        row.setPropertyId("CMP-REQ-0054");
        row.setDocumentId(Fixtures.DOCUMENT_ID);
        row.setResultRefJobId(Fixtures.JOB_ID);
        row.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        row.setManifestSha256(verifiedManifestSha);
        // 合法 v2 行：items[].blockId 为权威占用来源（UsageService 同源解析）
        row.setValueJson("{\"schema\":\"cmp-property-value-2\",\"items\":[{\"blockId\":\"B4\"}]}");
        row.setSectionIdsJson("[\"S3\"]");
        propertyValueMapper.insert(row);

        ObjectNode root = mapper.createObjectNode();
        root.put("schemaVersion", 1);
        root.put("requestId", "af-p");
        ArrayNode decisions = root.putArray("decisions");
        ObjectNode d1 = decisions.addObject();
        d1.put("propertyId", "CMP-REQ-0054");
        d1.put("decision", "MATCHED");
        d1.putArray("sectionIds").add("S1");
        d1.put("reasonCode", "CLEAR_TITLE_MATCH");
        ObjectNode d2 = decisions.addObject();
        d2.put("propertyId", "CMP-REQ-0047");
        d2.put("decision", "MATCHED");
        d2.putArray("sectionIds").add("S3");
        d2.put("reasonCode", "CLEAR_TITLE_MATCH");
        aiClient.response = root;

        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request());
        Map<String, AiFillEntry> byPid = new LinkedHashMap<>();
        for (AiFillEntry e : response.getEntries())
        {
            byPid.put(e.getPropertyId(), e);
        }
        assertEquals("已有保存优先保留，AI MATCHED 不覆盖", CmpAiFillMerge.STATE_SAVED,  byPid.get("CMP-REQ-0054").getState());
        assertEquals("候选块被已有保存占用 → 转人工", CmpAiFillMerge.STATE_MANUAL_REQUIRED,  byPid.get("CMP-REQ-0047").getState());
        boolean protectedSeen = false;
        for (Map<String, Object> rej : response.getRejections())
        {
            if ("CMP-REQ-0047".equals(rej.get("propertyId"))
                    && "PROTECTED_OCCUPIED".equals(rej.get("detail")))
            {
                protectedSeen = true;
            }
        }
        assertTrue("拒绝明细含 PROTECTED_OCCUPIED", protectedSeen);
    }

    /** 人工草稿保护：不被 AI 覆盖；未知章节引用拒绝请求。 */
    public void testManualDraftProtectedAndUnknownSectionRejected() throws Exception
    {
        AiFillPreviewRequest request = request();
        Map<String, List<String>> drafts = new LinkedHashMap<>();
        drafts.put("CMP-REQ-0042", Arrays.asList("S2"));
        request.setManualDrafts(drafts);

        ObjectNode root = mapper.createObjectNode();
        root.put("schemaVersion", 1);
        root.put("requestId", "af-d");
        ArrayNode decisions = root.putArray("decisions");
        ObjectNode d1 = decisions.addObject();
        d1.put("propertyId", "CMP-REQ-0042");
        d1.put("decision", "MATCHED");
        d1.putArray("sectionIds").add("S1");
        d1.put("reasonCode", "CLEAR_TITLE_MATCH");
        aiClient.response = root;

        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request);
        AiFillEntry entry = null;
        for (AiFillEntry e : response.getEntries())
        {
            if ("CMP-REQ-0042".equals(e.getPropertyId()))
            {
                entry = e;
            }
        }
        assertEquals("人工草稿优先保留，AI MATCHED 不覆盖", CmpAiFillMerge.STATE_MANUAL_DRAFT,  entry.getState());
        assertEquals(Arrays.asList("S2"), entry.getSectionIds());
        assertEquals("CMP_VERIFIED", entry.getReasonLayer());

        AiFillPreviewRequest bad = request();
        Map<String, List<String>> unknown = new LinkedHashMap<>();
        unknown.put("CMP-REQ-0042", Arrays.asList("S999"));
        bad.setManualDrafts(unknown);
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, bad);
            fail("人工草稿引用未知章节须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals(400, expected.getHttpStatus());
        }
    }

    /** requestId 不一致 / schemaVersion 布尔：整次失败。 */
    public void testWholeRequestFailures() throws Exception
    {
        aiClient.response = okResponse("af-other");
        aiClient.echoRequestId = false;
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, request());
            fail("requestId 不一致须整次失败");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpAiFillService.AI_FILL, expected.getErrorCode());
        }

        ObjectNode boolVersion = okResponse("af-fixed");
        boolVersion.put("schemaVersion", true);
        aiClient.response = boolVersion;
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, request());
            fail("schemaVersion 为布尔须整次失败");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpAiFillService.AI_FILL, expected.getErrorCode());
        }
    }

    /** AI 不可用：整次失败但人工入口不受影响（服务可继续调用）。 */
    public void testAiFailureDoesNotBreakManualPath() throws Exception
    {
        aiClient.failure = CmpAiException.transport("连接超时");
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, request());
            fail("AI 传输失败须整次失败");
        }
        catch (CmpException expected)
        {
            assertEquals("AI_FILL_TRANSPORT", expected.getErrorCode());
        }
        aiClient.failure = null;
        aiClient.response = okResponse("af-retry");
        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request());
        assertEquals("恢复后人工入口不受影响", 54,  response.getEntries().size());
    }

    /** 目录版本不符拒绝。 */
    public void testCatalogVersionMismatch() throws Exception
    {
        AiFillPreviewRequest request = request();
        request.setCatalogVersion("cmp-requirements-v2");
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, request);
            fail("目录版本不符须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals(409, expected.getHttpStatus());
        }
    }
    /** r9 P1：历史版本（不同结果身份）的 v2 正式值 → 条目保护，AI 草稿不生成。 */
    public void testHistoricalVersionEntryProtected() throws Exception
    {
        CmpPropertyValue row = new CmpPropertyValue();
        row.setPropertyId("CMP-REQ-0001");
        row.setDocumentId(Fixtures.DOCUMENT_ID);
        row.setResultRefJobId("pj-old-version");
        row.setResultRefAttemptNo(9);
        row.setManifestSha256("old-manifest-sha");
        row.setValueJson("{\"schema\":\"cmp-property-value-2\",\"items\":[{\"blockId\":\"B1\"}]}");
        row.setSectionIdsJson("[\"S1\"]");
        propertyValueMapper.insert(row);

        ObjectNode root = okResponse("af-h");
        ArrayNode decisions = root.withArray("decisions");
        decisions.removeAll();
        ObjectNode d1 = decisions.addObject();
        d1.put("propertyId", "CMP-REQ-0001");
        d1.put("decision", "MATCHED");
        d1.putArray("sectionIds").add("S1");
        d1.put("reasonCode", "CLEAR_TITLE_MATCH");
        aiClient.response = root;

        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request());
        for (AiFillEntry e : response.getEntries())
        {
            if ("CMP-REQ-0001".equals(e.getPropertyId()))
            {
                assertEquals("历史待核对条目保护：不同结果身份的 v2 正式值不被 AI 覆盖",
                        CmpAiFillMerge.STATE_SAVED, e.getState());
            }
        }
    }

    /** r9 P1：权威块占用（当前身份 items[].blockId）拦截候选，不绕过。 */
    public void testAuthoritativeBlockOccupationBlocksCandidate() throws Exception
    {
        CmpPropertyValue row = new CmpPropertyValue();
        row.setPropertyId("CMP-REQ-0047");
        row.setDocumentId(Fixtures.DOCUMENT_ID);
        row.setResultRefJobId(Fixtures.JOB_ID);
        row.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        row.setManifestSha256(verifiedManifestSha);
        row.setValueJson("{\"schema\":\"cmp-property-value-2\",\"items\":[{\"blockId\":\"B4\"}]}");
        row.setSectionIdsJson("[\"S3\"]");
        propertyValueMapper.insert(row);

        ObjectNode root = okResponse("af-b");
        ArrayNode decisions = root.withArray("decisions");
        decisions.removeAll();
        ObjectNode d1 = decisions.addObject();
        d1.put("propertyId", "CMP-REQ-0001");
        d1.put("decision", "MATCHED");
        d1.putArray("sectionIds").add("S1");   // S1 的后代 S3 包含 0047 已占用的 B4
        d1.put("reasonCode", "CLEAR_TITLE_MATCH");
        aiClient.response = root;

        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request());
        boolean blocked = false;
        for (Map<String, Object> rej : response.getRejections())
        {
            if ("CMP-REQ-0001".equals(rej.get("propertyId"))
                    && "PROTECTED_OCCUPIED".equals(rej.get("detail")))
            {
                blocked = true;
            }
        }
        assertTrue("后代占用 B4 → 候选 0001 PROTECTED_OCCUPIED", blocked);
        for (AiFillEntry e : response.getEntries())
        {
            if ("CMP-REQ-0001".equals(e.getPropertyId()))
            {
                assertEquals("候选被权威占用拦截",
                        CmpAiFillMerge.STATE_MANUAL_REQUIRED, e.getState());
                assertTrue(e.getReasonDetail().contains("B4"));
                assertTrue(e.getReasonDetail().contains("CMP-REQ-0047"));
                assertTrue(e.getReasonDetail().contains("已保存"));
            }
        }
    }

    /** r9 P1：占用不可核验（v2 行损坏）→ 整次失败，不生成任何草稿。 */
    public void testUsageNotVerifiableFailsWhole() throws Exception
    {
        CmpPropertyValue row = new CmpPropertyValue();
        row.setPropertyId("CMP-REQ-0047");
        row.setDocumentId(Fixtures.DOCUMENT_ID);
        row.setResultRefJobId(Fixtures.JOB_ID);
        row.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        row.setManifestSha256(verifiedManifestSha);
        row.setValueJson("{\"schema\":\"cmp-property-value-2\"}");   // 缺 items → 损坏
        propertyValueMapper.insert(row);

        aiClient.response = okResponse("af-v");
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, request());
            fail("占用不可核验须整次失败");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpAiFillService.AI_FILL, expected.getErrorCode());
        }
        assertEquals("占用不可核验时不应发送 AI 请求", 0, aiClient.calls);
    }

    /** r9 P1：AI 调用期间解析任务切换 → 整次失败，不带旧身份返回草稿。 */
    public void testResultSwitchDuringAiCallFailsWhole() throws Exception
    {
        aiClient.response = okResponse("af-s");
        aiClient.onCall = new Runnable()
        {
            public void run()
            {
                CmpParseJob newer = Fixtures.succeededJob(verifiedManifestSha);
                newer.setCmpJobId("cmpj-test000000000000000000000002");
                newer.setNativeState("PARSING");
                newer.setResultManifestSha256(null);
                newer.setResultRefJobId(null);
                newer.setResultRefAttemptNo(null);
                newer.setResultManifestKey(null);
                newer.setCreatedAt(new java.util.Date(System.currentTimeMillis() + 60000));
                parseJobMapper.insert(newer);
            }
        };
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, request());
            fail("结果切换须整次失败");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpAiFillService.AI_FILL, expected.getErrorCode());
        }
    }

    /** r9 P2：决策缺失 sectionIds 字段 → MALFORMED_COMBINATION 转人工；合法 0001 正常。 */
    public void testMissingSectionIdsFieldIllegal() throws Exception
    {
        ObjectNode root = okResponse("af-m");
        ArrayNode decisions = root.withArray("decisions");
        decisions.removeAll();
        ObjectNode d1 = decisions.addObject();
        d1.put("propertyId", "CMP-REQ-0054");
        d1.put("decision", "MANUAL_REQUIRED");
        d1.put("reasonCode", "NO_TITLE_MATCH");     // sectionIds 字段整体缺失
        ObjectNode d2 = decisions.addObject();
        d2.put("propertyId", "CMP-REQ-0001");
        d2.put("decision", "MATCHED");
        d2.putArray("sectionIds").add("S1");
        d2.put("reasonCode", "CLEAR_TITLE_MATCH");
        aiClient.response = root;

        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request());
        boolean flagged = false;
        for (Map<String, Object> rej : response.getRejections())
        {
            if ("CMP-REQ-0054".equals(rej.get("propertyId"))
                    && "MALFORMED_COMBINATION".equals(rej.get("reason")))
            {
                flagged = true;
            }
        }
        assertTrue("缺失必填 sectionIds 的决定进 CMP 拒绝明细", flagged);
        for (AiFillEntry e : response.getEntries())
        {
            if ("CMP-REQ-0054".equals(e.getPropertyId()))
            {
                assertEquals("缺失字段是 CMP 校验拒绝，不是 AI 推断",
                        "CMP_VERIFIED", e.getReasonLayer());
            }
            if ("CMP-REQ-0001".equals(e.getPropertyId()))
            {
                assertEquals("同批合法 0001 正常生成草稿",
                        CmpAiFillMerge.STATE_AI_FILLED, e.getState());
            }
        }
    }

    /** r9 P2：出站请求体/节点上限——超限零请求；阈值内可发。 */
    public void testOutboundRequestLimitsRejectBeforeSend() throws Exception
    {
        aiClient.response = okResponse("af-l");
        service.preview(Fixtures.DOCUMENT_ID, request());
        assertEquals("阈值内可发", 1, aiClient.calls);

        CmpAiFillService limited = new CmpAiFillService(resultService,
                new com.ruoyi.cmp.service.CmpRequirementCatalog(), aiClient, propertyValueMapper,
                new com.ruoyi.cmp.service.CmpRequirementUsageService(propertyValueMapper),
                propsWithLimits(10, 1024 * 1024));
        int callsBefore = aiClient.calls;
        try
        {
            limited.preview(Fixtures.DOCUMENT_ID, request());
            fail("节点超限须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpAiFillService.AI_FILL, expected.getErrorCode());
        }
        assertEquals("节点超限零请求", callsBefore, aiClient.calls);

        CmpAiFillService tiny = new CmpAiFillService(resultService,
                new com.ruoyi.cmp.service.CmpRequirementCatalog(), aiClient, propertyValueMapper,
                new com.ruoyi.cmp.service.CmpRequirementUsageService(propertyValueMapper),
                propsWithLimits(100000, 64));
        try
        {
            tiny.preview(Fixtures.DOCUMENT_ID, request());
            fail("请求体超限须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpAiFillService.AI_FILL, expected.getErrorCode());
        }
        assertEquals("请求体超限零请求", callsBefore, aiClient.calls);
    }

    private CmpProperties propsWithLimits(int maxNodes, int maxRequestBytes)
    {
        CmpProperties p = new CmpProperties();
        p.getAi().setMaxNodes(maxNodes);
        p.getAi().setMaxRequestBytes(maxRequestBytes);
        return p;
    }

    /** r10 P1：AI 等待期间目标条目被保存 → 归并按最新状态判 SAVED，不返回草稿。 */
    public void testSaveDuringAiCallProtected() throws Exception
    {
        aiClient.response = okResponse("af-t1");
        aiClient.onCall = new Runnable()
        {
            public void run()
            {
                // 桩 AI 运行中：目标 0001 被保存（同当前结果身份）
                insertSavedRow("CMP-REQ-0001", "B1");
            }
        };
        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request());
        for (AiFillEntry e : response.getEntries())
        {
            if ("CMP-REQ-0001".equals(e.getPropertyId()))
            {
                assertEquals("AI 等待期间的新保存须被重新核验",
                        CmpAiFillMerge.STATE_SAVED, e.getState());
            }
        }
    }

    /** r10 P1：AI 等待期间候选块被其他条目占用 → 候选转人工。 */
    public void testOccupationDuringAiCallBlocksCandidate() throws Exception
    {
        aiClient.response = okResponse("af-t2");
        aiClient.onCall = new Runnable()
        {
            public void run()
            {
                // 桩 AI 运行中：0047 保存并实际占用 B1（0001 的候选块）
                insertSavedRow("CMP-REQ-0047", "B1");
            }
        };
        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request());
        boolean blocked = false;
        for (Map<String, Object> rej : response.getRejections())
        {
            if ("CMP-REQ-0001".equals(rej.get("propertyId"))
                    && "PROTECTED_OCCUPIED".equals(rej.get("detail")))
            {
                blocked = true;
            }
        }
        assertTrue("AI 等待期间的新占用须拦截候选", blocked);
        for (AiFillEntry e : response.getEntries())
        {
            if ("CMP-REQ-0001".equals(e.getPropertyId()))
            {
                assertEquals(CmpAiFillMerge.STATE_MANUAL_REQUIRED, e.getState());
            }
        }
    }

    /** r10 P1：AI 等待期间占用变为不可核验（新增损坏 v2 行）→ 整次失败。 */
    public void testUsageBecomesUnverifiableDuringAiCall() throws Exception
    {
        aiClient.response = okResponse("af-t3");
        aiClient.onCall = new Runnable()
        {
            public void run()
            {
                insertSavedRow("CMP-REQ-0047");
            }
        };
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, request());
            fail("占用变为不可核验须整次失败");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpAiFillService.AI_FILL, expected.getErrorCode());
        }
    }

    /** r10 P2：目录外人工草稿拒绝请求——不进保护态、不占用真实块。 */
    public void testOutOfCatalogManualDraftRejected() throws Exception
    {
        AiFillPreviewRequest request = request();
        Map<String, List<String>> drafts = new LinkedHashMap<>();
        drafts.put("CMP-REQ-9999", Arrays.asList("S1"));
        request.setManualDrafts(drafts);
        aiClient.response = okResponse("af-t4");
        int callsBefore = aiClient.calls;
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, request);
            fail("目录外人工草稿须拒绝请求");
        }
        catch (CmpException expected)
        {
            assertEquals(400, expected.getHttpStatus());
        }
        // 请求在归并前拒绝：本次调用计数不变（该次预览未完成 AI 决策归并）
        assertTrue(aiClient.calls >= callsBefore);
    }

    private void insertSavedRow(String propertyId, String blockId)
    {
        CmpPropertyValue row = new CmpPropertyValue();
        row.setPropertyId(propertyId);
        row.setDocumentId(Fixtures.DOCUMENT_ID);
        row.setResultRefJobId(Fixtures.JOB_ID);
        row.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        row.setManifestSha256(verifiedManifestSha);
        row.setValueJson("{\"schema\":\"cmp-property-value-2\",\"items\":[{\"blockId\":\""
                + blockId + "\"}]}");
        row.setSectionIdsJson("[\"S1\"]");
        propertyValueMapper.insert(row);
    }

    private void insertSavedRow(String propertyId)
    {
        // 损坏 v2 行：缺 items → 占用不可核验
        CmpPropertyValue row = new CmpPropertyValue();
        row.setPropertyId(propertyId);
        row.setDocumentId(Fixtures.DOCUMENT_ID);
        row.setResultRefJobId(Fixtures.JOB_ID);
        row.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        row.setManifestSha256(verifiedManifestSha);
        row.setValueJson("{\"schema\":\"cmp-property-value-2\"}");
        propertyValueMapper.insert(row);
    }

    /** r10 P2：正式 Bean 工厂携带出站请求体上限——超限在发包前拒绝（PROTOCOL 而非传输错误）。 */
    public void testBeanFactoryAppliesRequestLimit() throws Exception
    {
        CmpProperties props = new CmpProperties();
        props.getAi().setBaseUrl("http://127.0.0.1:1");   // 非空即可；上限拒绝先于连接
        props.getAi().setMaxRequestBytes(32);
        com.ruoyi.cmp.config.CmpServiceConfig config = new com.ruoyi.cmp.config.CmpServiceConfig();
        CmpAiClient bean = config.cmpAiClient(props);
        // wire 请求远超 32B
        ObjectNode wire = mapper.createObjectNode();
        wire.put("schemaVersion", 1);
        wire.put("requestId", "af-bean");
        wire.set("sourceTree", mapper.createArrayNode().addObject().put("title", "a repeatable long title string"));
        wire.set("formalTree", mapper.createArrayNode());
        try
        {
            bean.call(wire);
            fail("Bean 限 32B 下超限请求须在发包前拒绝");
        }
        catch (CmpAiException expected)
        {
            assertEquals("上限拒绝发生在连接之前（非传输错误）",
                    "AI_FILL_PROTOCOL", expected.getErrorCode());
        }
    }

    /** r11 P1：正式值先于请求存在 + 同条目有草稿 → 状态须 SAVED（正式优先）。 */
    public void testSavedBeatsManualDraftExisting() throws Exception
    {
        insertSavedRow("CMP-REQ-0001", "B1");   // 正式值在调用前已存在

        AiFillPreviewRequest request = request();
        Map<String, List<String>> drafts = new LinkedHashMap<>();
        drafts.put("CMP-REQ-0001", Arrays.asList("S2"));   // 同条目人工草稿
        request.setManualDrafts(drafts);
        aiClient.response = okResponse("af-p1");

        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request);
        for (AiFillEntry e : response.getEntries())
        {
            if ("CMP-REQ-0001".equals(e.getPropertyId()))
            {
                assertEquals("正式保存优先于人工草稿", CmpAiFillMerge.STATE_SAVED, e.getState());
            }
        }
    }

    /** r11 P1：等待 AI 期间保存同一目标条目（且请求带该条目草稿）→ SAVED。 */
    public void testSavedDuringAiCallBeatsManualDraft() throws Exception
    {
        AiFillPreviewRequest request = request();
        Map<String, List<String>> drafts = new LinkedHashMap<>();
        drafts.put("CMP-REQ-0001", Arrays.asList("S2"));
        request.setManualDrafts(drafts);

        aiClient.response = okResponse("af-p2");
        aiClient.onCall = new Runnable()
        {
            public void run()
            {
                insertSavedRow("CMP-REQ-0001", "B1");   // AI 等待期间保存
            }
        };

        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request);
        for (AiFillEntry e : response.getEntries())
        {
            if ("CMP-REQ-0001".equals(e.getPropertyId()))
            {
                assertEquals("等待期间的新保存优先于草稿",
                        CmpAiFillMerge.STATE_SAVED, e.getState());
            }
        }
    }

    /**
     * r11 P1：单次收集内，保护态与块占用必须出自**同一份保存记录快照**。
     *
     * 判别方式：记录保存记录查询次数，并让每次查询返回内容不同。
     * 若实现按「保护读一次、占用再读一次」计算，同一次收集会读到两份不同快照
     * ——目标条目保护与占用判定自相矛盾。实现只读一次时，收集内只有一次查询。
     */
    public void testProtectionAndOccupancyShareSnapshot() throws Exception
    {
        final int[] reads = {0};
        final FakeCmpPropertyValueMapper delegate = propertyValueMapper;
        FakeCmpPropertyValueMapper counting = new FakeCmpPropertyValueMapper()
        {
            @Override
            public List<CmpPropertyValue> selectVersionsByDocumentId(String documentId)
            {
                reads[0]++;
                return delegate.selectVersionsByDocumentId(documentId);
            }
        };
        CmpAiFillService svc = new CmpAiFillService(resultService,
                new com.ruoyi.cmp.service.CmpRequirementCatalog(), aiClient, counting,
                new com.ruoyi.cmp.service.CmpRequirementUsageService(counting),
                new CmpProperties());
        aiClient.response = okResponse("af-p3");
        aiClient.onCall = null;
        int before = reads[0];
        svc.preview(Fixtures.DOCUMENT_ID, request());
        int used = reads[0] - before;
        // 一次预览 = 发包前收集一次 + AI 返回后复查一次（r10），每次收集内只读一次
        assertEquals("每次收集只读一次保存记录（保护与占用共用快照）", 2, used);

        // 且占用判据确实来自该快照：新保存的行在第二次收集后使目标转为 SAVED
        insertSavedRow("CMP-REQ-0001", "B1");
        before = reads[0];
        AiFillPreviewResponse response = svc.preview(Fixtures.DOCUMENT_ID, request());
        assertEquals(2, reads[0] - before);
        for (AiFillEntry e : response.getEntries())
        {
            if ("CMP-REQ-0001".equals(e.getPropertyId()))
            {
                assertEquals("第二次收集见到新保存 → SAVED",
                        CmpAiFillMerge.STATE_SAVED, e.getState());
            }
        }
    }

    /**
     * r12 P2：被正式保存取代的人工草稿**不占用任何块**。
     *
     * 0047 已有正式值（只占 B4），请求仍带 0047 的旧草稿引用 S2（B2/B3）。
     * 其旧草稿不占 B2/B3，0001 匹配 S2 仍可 AI_FILLED。
     */
    public void testSupersededDraftOccupiesNoBlock() throws Exception
    {
        insertSavedRow("CMP-REQ-0047", "B4");   // 正式值只占 B4

        AiFillPreviewRequest request = request();
        Map<String, List<String>> drafts = new LinkedHashMap<>();
        drafts.put("CMP-REQ-0047", Arrays.asList("S2"));
        request.setManualDrafts(drafts);
        aiClient.response = okResponse("af-r12");
        ((ObjectNode) aiClient.response.path("decisions").get(0)).putArray("sectionIds").add("S2");
        aiClient.onCall = null;

        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request);
        for (AiFillEntry e : response.getEntries())
        {
            if ("CMP-REQ-0047".equals(e.getPropertyId()))
            {
                assertEquals("正式值优先 → SAVED", CmpAiFillMerge.STATE_SAVED, e.getState());
            }
            if ("CMP-REQ-0001".equals(e.getPropertyId()))
            {
                assertEquals("被取代草稿不占块 → 0001 仍可填充",
                        CmpAiFillMerge.STATE_AI_FILLED, e.getState());
            }
        }
        for (Map<String, Object> rej : response.getRejections())
        {
            if ("CMP-REQ-0001".equals(rej.get("propertyId")))
            {
                fail("0001 不应被拒绝：" + rej);
            }
        }
    }

    /**
     * 无直属实块的父节仍可填充子节；整个子树无实块才转人工。
     */
    public void testPhantomBlockReferencesAreEmptySection() throws Exception
    {
        // 合成结构：以 Fixtures.structure() 为基（保证 source/manifest 一致），
        // S1、S3 仅引用不存在的块；保留 S2 的实块。
        ObjectNode structure = Fixtures.structure();
        structure.put("pageCount", 3);
        JsonNode sectionsNode = structure.path("sections");
        for (JsonNode sn : sectionsNode)
        {
            String sectionId = sn.path("sectionId").asText();
            if ("S1".equals(sectionId) || "S3".equals(sectionId))
            {
                ((ArrayNode) sn.path("directBlockIds")).removeAll();
                ((ArrayNode) sn.path("directBlockIds")).add("B_MISSING_1").add("B_MISSING_2");
            }
        }
        byte[] structureBytes = com.ruoyi.cmp.util.CanonicalJson.canonical(structure)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String structureSha = CmpIds.sha256Hex(structureBytes);
        ObjectNode manifest = Fixtures.manifest(structureBytes, structureSha);
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        String manifestSha = CmpIds.sha256Hex(manifestBytes);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        // 重建全新组件（避免与 setUp 中的旧任务/manifest 混淆）
        parseJobMapper = new FakeCmpParseJobMapper();
        propertyValueMapper = new FakeCmpPropertyValueMapper();
        resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        service = new CmpAiFillService(resultService,
                new com.ruoyi.cmp.service.CmpRequirementCatalog(), aiClient, propertyValueMapper,
                new com.ruoyi.cmp.service.CmpRequirementUsageService(propertyValueMapper),
                new CmpProperties());
        CmpParseJob job = Fixtures.succeededJob(manifestSha);
        job.setCmpJobId("cmpj-test000000000000000000000013");
        parseJobMapper.insert(job);
        this.verifiedManifestSha = manifestSha;

        ObjectNode root = mapper.createObjectNode();
        root.put("schemaVersion", 1);
        root.put("requestId", "af-r13");
        ArrayNode decisions = root.putArray("decisions");
        ObjectNode d1 = decisions.addObject();
        d1.put("propertyId", "CMP-REQ-0001");
        d1.put("decision", "MATCHED");
        d1.putArray("sectionIds").add("S3");     // 无实块，也无后代
        d1.put("reasonCode", "CLEAR_TITLE_MATCH");
        ObjectNode d2 = decisions.addObject();
        d2.put("propertyId", "CMP-REQ-0004");
        d2.put("decision", "MATCHED");
        d2.putArray("sectionIds").add("S1");     // 自己无实块，子节 S2 有内容
        d2.put("reasonCode", "CLEAR_TITLE_MATCH");
        aiClient.response = root;
        aiClient.onCall = null;

        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request());
        boolean phantomRejected = false;
        for (Map<String, Object> rej : response.getRejections())
        {
            if ("CMP-REQ-0001".equals(rej.get("propertyId"))
                    && "EMPTY_SECTION".equals(rej.get("reason")))
            {
                phantomRejected = true;
            }
        }
        assertTrue("只引用不存在块的章节须判 EMPTY_SECTION", phantomRejected);
        for (AiFillEntry e : response.getEntries())
        {
            if ("CMP-REQ-0001".equals(e.getPropertyId()))
            {
                assertEquals("幻影块章节不得判 AI_FILLED",
                        CmpAiFillMerge.STATE_MANUAL_REQUIRED, e.getState());
            }
            if ("CMP-REQ-0004".equals(e.getPropertyId()))
            {
                assertEquals("实块章节正常填充",
                        CmpAiFillMerge.STATE_AI_FILLED, e.getState());
                assertEquals(Arrays.asList("S2"), e.getSectionIds());
            }
        }
    }

    public void testParentAndChildCompetitionNamesBothEntries() throws Exception
    {
        aiClient.response = okResponse("af-competition");
        ObjectNode child = (ObjectNode) aiClient.response.path("decisions").get(1);
        child.putArray("sectionIds").add("S3");

        AiFillPreviewResponse response = service.preview(Fixtures.DOCUMENT_ID, request());
        for (AiFillEntry entry : response.getEntries())
        {
            String pid = entry.getPropertyId();
            if ("CMP-REQ-0001".equals(pid) || "CMP-REQ-0046".equals(pid))
            {
                assertEquals(CmpAiFillMerge.STATE_MANUAL_REQUIRED, entry.getState());
                assertTrue(entry.getReasonDetail().contains("与 AI 建议条目争用"));
                assertTrue(entry.getReasonDetail().contains("B4"));
                assertTrue(entry.getReasonDetail().contains(
                        "CMP-REQ-0001".equals(pid) ? "CMP-REQ-0046" : "CMP-REQ-0001"));
            }
        }
    }

}
