package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.dto.PropertyValueView;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper;
import com.ruoyi.cmp.fakes.FakeObjectStorage;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpFillCoverageService;
import com.ruoyi.cmp.service.CmpFillWorkspaceService;
import com.ruoyi.cmp.service.CmpPropertyValueService;
import com.ruoyi.cmp.service.CmpRequirementCatalog;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

/**
 * TASK-CMP-FILL-WORKSPACE-07 V1.1：旧逐条入口只读回归。
 *
 * <p>覆盖：旧入口收到小类 → {@code FILL_TARGET_NOT_GROUP}；收到大类 → 入口已停止写入
 * （{@code LEGACY_ENTRY_READ_ONLY}）；未知目标 → {@code REQUIREMENT_UNKNOWN}；
 * 小类历史值可回查（精确版本/列表）但**不计入**大类当前覆盖与占用；目录仍保留 9+54。</p>
 *
 * @author ruoyi
 */
public class CmpFillLegacyEntryTest extends TestCase
{
    private static final String DOC = Fixtures.DOCUMENT_ID;
    private static final String LEAF_A = "CMP-REQ-0001";
    private static final String LEAF_B = "CMP-REQ-0002";

    private FakeCmpPropertyValueMapper valueMapper;
    private CmpPropertyValueService legacyService;
    private CmpFillWorkspaceService workspaceService;
    private String manifestSha;

    @Override
    protected void setUp()
    {
        FakeCmpDocumentMapper documentMapper = new FakeCmpDocumentMapper();
        FakeCmpParseJobMapper parseJobMapper = new FakeCmpParseJobMapper();
        FakeObjectStorage storage = new FakeObjectStorage();
        valueMapper = new FakeCmpPropertyValueMapper();

        byte[] structureBytes = Fixtures.structureBytes();
        ObjectNode manifest = Fixtures.manifest(structureBytes, CmpIds.sha256Hex(structureBytes));
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        storage.seed("cmp-assets", Fixtures.assetKey(), Fixtures.ASSET_BYTES);
        manifestSha = CmpIds.sha256Hex(manifestBytes);
        CmpParseJob job = Fixtures.succeededJob(manifestSha);
        parseJobMapper.insert(job);
        documentMapper.insert(Fixtures.storedDocument());

        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        legacyService = new CmpPropertyValueService(documentMapper, parseJobMapper, valueMapper, resultService);
        CmpRequirementCatalog catalog = new CmpRequirementCatalog();
        workspaceService = new CmpFillWorkspaceService(resultService, catalog, valueMapper,
                new CmpFillCoverageService(catalog));
    }

    private PropertyValueRequest request(String propertyId, boolean shared, Integer expectedVersion)
    {
        PropertyValueRequest request = new PropertyValueRequest();
        request.setPropertyId(propertyId);
        request.setSectionIds(java.util.Arrays.asList("S1"));
        request.setIncludeDescendants(true);
        request.setSharedReferences(shared);
        request.setExpectedVersion(expectedVersion);
        ResultIdentity identity = new ResultIdentity();
        identity.setJobId(Fixtures.JOB_ID);
        identity.setAttemptNo(Fixtures.ATTEMPT_NO);
        identity.setManifestSha256(manifestSha);
        request.setResultIdentity(identity);
        return request;
    }

    private void seedLegacyLeafRow(String propertyId, String blockId)
    {
        ObjectNode value = CanonicalJson.obj();
        value.put("schemaVersion", "cmp-property-value-2");
        value.put("propertyId", propertyId);
        com.fasterxml.jackson.databind.node.ArrayNode items = value.putArray("items");
        items.addObject().put("blockId", blockId);
        value.putObject("selection").putArray("sectionIds").add("S1");
        CmpPropertyValue row = new CmpPropertyValue();
        row.setBusinessObjectId(DOC);
        row.setPropertyId(propertyId);
        row.setDocumentId(DOC);
        row.setResultRefJobId(Fixtures.JOB_ID);
        row.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        row.setManifestSha256(manifestSha);
        row.setSectionIdsJson("[\"S1\"]");
        row.setIncludeDescendants(true);
        row.setValueJson(CanonicalJson.canonical(value));
        row.setValueSha256(CanonicalJson.canonicalJsonSha256(value));
        row.setVersionNo(1);
        valueMapper.insert(row);
    }

    /** V1.1 §4.4：旧逐条入口收到小类目标 → 明确业务错误，不写入任何值。 */
    public void testLegacyLeafSaveAndPreviewRejected() throws Exception
    {
        for (int i = 0; i < 2; i++)
        {
            try
            {
                if (i == 0)
                {
                    legacyService.preview(DOC, request(LEAF_A, false, null));
                }
                else
                {
                    legacyService.save(DOC, request(LEAF_A, false, null));
                }
                fail("旧入口小类写入必须拒绝");
            }
            catch (CmpException e)
            {
                assertEquals(422, e.getHttpStatus());
                assertEquals(CmpRequirementCatalog.FILL_TARGET_NOT_GROUP, e.getErrorCode());
            }
        }
        assertEquals("拒绝后不得写入任何值", 0, valueMapper.count());
    }

    /** V1.1：即使请求的是大类，旧逐条入口也不再承担写入（两个入口同一校验点后再按入口语义拒绝）。 */
    public void testLegacyGroupRequestIsReadOnly() throws Exception
    {
        try
        {
            legacyService.save(DOC, request("CMP-G05", false, null));
            fail("旧逐条入口已停止写入");
        }
        catch (CmpException e)
        {
            assertEquals(422, e.getHttpStatus());
            assertEquals("LEGACY_ENTRY_READ_ONLY", e.getErrorCode());
        }
        assertEquals(0, valueMapper.count());
    }

    /** 未知目标仍按目录校验拒绝（不是 FILL_TARGET_NOT_GROUP，也不是写入）。 */
    public void testLegacyUnknownTargetRejected() throws Exception
    {
        try
        {
            legacyService.save(DOC, request("CMP-REQ-9999", false, null));
            fail("未知目标必须拒绝");
        }
        catch (CmpException e)
        {
            assertEquals(422, e.getHttpStatus());
            assertEquals("REQUIREMENT_UNKNOWN", e.getErrorCode());
        }
        assertEquals(0, valueMapper.count());
    }

    /** V1.1：小类历史值可回查（精确版本 + 历史列表），但不计入大类当前覆盖。 */
    public void testLegacyLeafHistoryReadableButNotCounted() throws Exception
    {
        seedLegacyLeafRow(LEAF_A, "B1");

        // 历史列表/精确版本仍可用（AC22）
        java.util.List<PropertyValueView> versions =
                legacyService.list(DOC, DOC, LEAF_A, null);
        assertEquals(1, versions.size());
        assertEquals(1, versions.get(0).getVersionNo().intValue());
        CmpPropertyValue row = valueMapper.selectByVersion(DOC, LEAF_A, 1);
        assertNotNull(row);
        assertTrue(row.getValueJson().contains("cmp-property-value-2"));

        // 工作台：小类节点可读（归类说明），但不进可写目标索引、不计入当前覆盖
        ObjectNode workspace = workspaceService.workspace(DOC);
        assertTrue(workspace.path("targets").path(LEAF_A).isMissingNode());
        JsonNode leaf = null;
        for (JsonNode group : workspace.path("formalTree"))
        {
            for (JsonNode child : group.path("children"))
            {
                if (LEAF_A.equals(child.path("propertyId").asText()))
                {
                    leaf = child;
                }
            }
        }
        assertNotNull("小类节点必须在 formalTree.children 中可回查", leaf);
        assertEquals(1, leaf.path("versionNo").asInt());
        assertEquals("ITEM", leaf.path("targetKind").asText());
        assertEquals("V1.1：小类历史值不计入当前覆盖", 0,
                ((ObjectNode) workspace.path("coverage")).path("linkedBlocks").asInt());
        assertEquals(0, ((ObjectNode) workspace.path("coverage")).path("owners").size());
    }

    /** 目录仍保留 54 小类（说明入口）与 9 大类（写入目标）。 */
    public void testLegacyEntryStillReadsFullCatalog()
    {
        CmpRequirementCatalog catalog = new CmpRequirementCatalog();
        assertEquals(54, catalog.items().size());
        assertEquals(9, catalog.groups().size());
        assertEquals(9, catalog.fillTargets().size());
    }
}
