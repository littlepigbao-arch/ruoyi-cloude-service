package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeObjectStorage;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.nio.charset.StandardCharsets;

/**
 * §4.3 四条硬条件 + RESULT_INTEGRITY / RESULT_UNAVAILABLE 判定
 */
public class CmpResultServiceTest extends TestCase
{
    private FakeCmpParseJobMapper parseJobMapper;
    private FakeObjectStorage storage;
    private CmpResultService resultService;

    @Override
    protected void setUp()
    {
        parseJobMapper = new FakeCmpParseJobMapper();
        storage = new FakeObjectStorage();
        resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
    }

    /** 种子：配套 manifest/structure 入库，返回 job */
    private CmpParseJob seedConsistent()
    {
        byte[] structureBytes = Fixtures.structureBytes();
        String structureSha = CmpIds.sha256Hex(structureBytes);
        ObjectNode manifest = Fixtures.manifest(structureBytes, structureSha);
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        String manifestSha = CmpIds.sha256Hex(manifestBytes);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        // R2-2：结果可用性现在核验资产实物，正例夹具必须包含真实资产字节
        storage.seed("cmp-assets", Fixtures.assetKey(), Fixtures.ASSET_BYTES);
        CmpParseJob job = Fixtures.succeededJob(manifestSha);
        parseJobMapper.insert(job);
        return job;
    }

    public void testAllFourConditionsTrue() throws Exception
    {
        CmpParseJob job = seedConsistent();
        assertTrue("四条同时成立时 resultAvailable=true", resultService.isResultAvailable(job));
        CmpResultService.VerifiedResult verified = resultService.requireVerified(Fixtures.DOCUMENT_ID);
        assertEquals(Fixtures.MANIFEST_KEY, verified.getJob().getResultManifestKey());
        assertEquals("S1", verified.getStructure().path("sections").get(0).path("sectionId").asText());
    }

    public void testFailedJobIsUnavailableIf03() throws Exception
    {
        CmpParseJob job = seedConsistent();
        job.setNativeState("FAILED");
        assertFalse(resultService.isResultAvailable(job));
        try
        {
            resultService.verify(job);
            fail("FAILED 须 RESULT_UNAVAILABLE");
        }
        catch (CmpException expected)
        {
            assertEquals(409, expected.getHttpStatus());
            assertEquals(CmpResultService.UNAVAILABLE, expected.getErrorCode());
        }
    }

    public void testRunningJobIsNotReady() throws Exception
    {
        CmpParseJob job = seedConsistent();
        job.setNativeState("RUNNING");
        assertFalse(resultService.isResultAvailable(job));
        try
        {
            resultService.verify(job);
            fail("RUNNING 须 RESULT_NOT_READY");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.NOT_READY, expected.getErrorCode());
        }
    }

    public void testMissingRefsIsUnavailable() throws Exception
    {
        CmpParseJob job = seedConsistent();
        job.setResultRefJobId(null);
        job.setResultRefAttemptNo(null);
        assertFalse(resultService.isResultAvailable(job));
        try
        {
            resultService.verify(job);
            fail("无正式引用须 RESULT_UNAVAILABLE");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.UNAVAILABLE, expected.getErrorCode());
        }
    }

    public void testManifestShaMismatchIsIntegrity() throws Exception
    {
        CmpParseJob job = seedConsistent();
        StringBuilder zeros = new StringBuilder();
        for (int i = 0; i < 64; i++)
        {
            zeros.append('0');
        }
        job.setResultManifestSha256(zeros.toString());
        assertFalse(resultService.isResultAvailable(job));
        try
        {
            resultService.verify(job);
            fail("manifest 哈希漂移须 RESULT_INTEGRITY");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.INTEGRITY, expected.getErrorCode());
        }
    }

    public void testManifestJobIdMismatchIsIntegrity() throws Exception
    {
        byte[] structureBytes = Fixtures.structureBytes();
        String structureSha = CmpIds.sha256Hex(structureBytes);
        ObjectNode manifest = Fixtures.manifest(structureBytes, structureSha);
        manifest.put("jobId", "pj-ffffffffffffffffffffffffffffffff");
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        // R2-2：结果可用性现在核验资产实物，正例夹具必须包含真实资产字节
        storage.seed("cmp-assets", Fixtures.assetKey(), Fixtures.ASSET_BYTES);
        CmpParseJob job = Fixtures.succeededJob(CmpIds.sha256Hex(manifestBytes));
        parseJobMapper.insert(job);

        assertFalse(resultService.isResultAvailable(job));
        try
        {
            resultService.verify(job);
            fail("manifest.jobId 不符须 RESULT_INTEGRITY");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.INTEGRITY, expected.getErrorCode());
        }
    }

    public void testManifestKeyNamespaceMismatchIsIntegrity() throws Exception
    {
        CmpParseJob job = seedConsistent();
        job.setResultManifestKey("cmp-mvp-0123456789abcdef0123456789abcdef/parser-9.9.9/jobs/"
                + Fixtures.JOB_ID + "/a2/manifest.json");
        assertFalse(resultService.isResultAvailable(job));
        try
        {
            resultService.verify(job);
            fail("键命名空间不符须 RESULT_INTEGRITY");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.INTEGRITY, expected.getErrorCode());
        }
    }

    public void testStructureSourceMismatchIsIntegrity() throws Exception
    {
        ObjectNode structure = Fixtures.structure();
        ((ObjectNode) structure.path("source")).put("bucket", "evil-bucket");
        byte[] structureBytes = com.ruoyi.cmp.util.CanonicalJson.canonical(structure)
                .getBytes(StandardCharsets.UTF_8);
        String structureSha = CmpIds.sha256Hex(structureBytes);
        ObjectNode manifest = Fixtures.manifest(structureBytes, structureSha);
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        // R2-2：结果可用性现在核验资产实物，正例夹具必须包含真实资产字节
        storage.seed("cmp-assets", Fixtures.assetKey(), Fixtures.ASSET_BYTES);
        CmpParseJob job = Fixtures.succeededJob(CmpIds.sha256Hex(manifestBytes));
        parseJobMapper.insert(job);

        assertFalse(resultService.isResultAvailable(job));
        try
        {
            resultService.verify(job);
            fail("structure.source 与 manifest.input 不符须 RESULT_INTEGRITY");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.INTEGRITY, expected.getErrorCode());
        }
    }

    public void testAssetKeyNotInManifestIsIntegrity() throws Exception
    {
        ObjectNode structure = Fixtures.structure();
        ObjectNode rogue = com.ruoyi.cmp.util.CanonicalJson.obj();
        rogue.put("assetId", "IM9");
        rogue.put("type", "embedded_image");
        rogue.put("page", 3);
        rogue.put("objectKey", "cmp-mvp-0123456789abcdef0123456789abcdef/rogue.png");
        rogue.put("extractionStatus", "SUCCESS");
        ((com.fasterxml.jackson.databind.node.ArrayNode) structure.path("assets")).add(rogue);
        byte[] structureBytes = com.ruoyi.cmp.util.CanonicalJson.canonical(structure)
                .getBytes(StandardCharsets.UTF_8);
        String structureSha = CmpIds.sha256Hex(structureBytes);
        ObjectNode manifest = Fixtures.manifest(structureBytes, structureSha);
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        // R2-2：结果可用性现在核验资产实物，正例夹具必须包含真实资产字节
        storage.seed("cmp-assets", Fixtures.assetKey(), Fixtures.ASSET_BYTES);
        CmpParseJob job = Fixtures.succeededJob(CmpIds.sha256Hex(manifestBytes));
        parseJobMapper.insert(job);

        assertFalse(resultService.isResultAvailable(job));
        try
        {
            resultService.verify(job);
            fail("资产键未列入 manifest 须 RESULT_INTEGRITY");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.INTEGRITY, expected.getErrorCode());
        }
    }

    public void testMissingManifestObjectIsIntegrity() throws Exception
    {
        byte[] structureBytes = Fixtures.structureBytes();
        String structureSha = CmpIds.sha256Hex(structureBytes);
        ObjectNode manifest = Fixtures.manifest(structureBytes, structureSha);
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        // 故意不 seed manifest，只 seed structure
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        CmpParseJob job = Fixtures.succeededJob(CmpIds.sha256Hex(manifestBytes));
        parseJobMapper.insert(job);
        assertFalse(resultService.isResultAvailable(job));
    }

    public void testNoJobIsNotReady() throws Exception
    {
        try
        {
            resultService.requireVerified(Fixtures.DOCUMENT_ID);
            fail("无任务须 RESULT_NOT_READY");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.NOT_READY, expected.getErrorCode());
        }
    }
}
