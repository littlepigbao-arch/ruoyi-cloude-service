package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeObjectStorage;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpAssetService;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

/**
 * A8 资产字节 / A9 源文件 Range（200/206/416）
 */
public class CmpAssetServiceTest extends TestCase
{
    private static final byte[] SOURCE_BYTES = buildSourceBytes(1000);
    /** 与 Fixtures.manifest() 中 IM1 声明完全一致的资产字节。 */
    private static final byte[] ASSET_BYTES = new byte[] {1, 2, 3, 4};

    private FakeCmpDocumentMapper documentMapper;
    private FakeObjectStorage storage;
    private CmpAssetService assetService;

    private static byte[] buildSourceBytes(int n)
    {
        byte[] bytes = new byte[n];
        for (int i = 0; i < n; i++)
        {
            bytes[i] = (byte) (i % 251);
        }
        return bytes;
    }

    @Override
    protected void setUp()
    {
        documentMapper = new FakeCmpDocumentMapper();
        FakeCmpParseJobMapper parseJobMapper = new FakeCmpParseJobMapper();
        storage = new FakeObjectStorage();
        CmpProperties props = new CmpProperties();

        byte[] structureBytes = Fixtures.structureBytes();
        ObjectNode manifest = Fixtures.manifest(structureBytes, CmpIds.sha256Hex(structureBytes));
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        CmpParseJob job = Fixtures.succeededJob(CmpIds.sha256Hex(manifestBytes));
        parseJobMapper.insert(job);
        documentMapper.insert(Fixtures.storedDocument());
        storage.seed("cmp-source", Fixtures.SOURCE_KEY, SOURCE_BYTES);
        storage.seed("cmp-assets",
                Fixtures.DOCUMENT_ID + "/" + Fixtures.PARSER_VERSION + "/jobs/" + Fixtures.JOB_ID + "/a1/assets/IM1.png",
                // R3 整改：夹具字节必须与 Fixtures.manifest 声明的 sizeBytes=4 / sha256 一致，
                // 占位夹具不得充当正式结果完整性正例。
                ASSET_BYTES);

        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, props);
        assetService = new CmpAssetService(documentMapper, resultService, storage, props);
        // TASK-CMP-READ-PERFORMANCE-04：资产读取改走目标证据路径，需要 parseJobMapper（生产由 Spring setter 注入）
        assetService.setHistoryDependencies(null, parseJobMapper);
    }

    // ---------------- A8 ----------------

    public void testAssetBytesServedFromManifestKey() throws Exception
    {
        CmpAssetService.FileBytes file = assetService.asset(Fixtures.DOCUMENT_ID, "IM1");
        assertEquals(200, file.getHttpStatus());
        assertEquals(ASSET_BYTES.length, file.getBody().length);
        assertEquals(ASSET_BYTES[0], file.getBody()[0]);
    }

    public void testUnknownAssetNotFound() throws Exception
    {
        try
        {
            assetService.asset(Fixtures.DOCUMENT_ID, "IM404");
            fail("未知 assetId 须 404");
        }
        catch (CmpException expected)
        {
            assertEquals(404, expected.getHttpStatus());
            assertEquals("ASSET_NOT_FOUND", expected.getErrorCode());
        }
    }

    // ---------------- A9 ----------------

    public void testSourceFullResponse() throws Exception
    {
        CmpAssetService.FileBytes file = assetService.source(Fixtures.DOCUMENT_ID, null);
        assertEquals("无 Range 须 200", 200, file.getHttpStatus());
        assertEquals(1000, file.getBody().length);
        assertFalse(file.isPartial());
        java.util.Arrays.equals(SOURCE_BYTES, file.getBody());
    }

    public void testSourceRangeResponse206() throws Exception
    {
        CmpAssetService.FileBytes file = assetService.source(Fixtures.DOCUMENT_ID, "bytes=0-99");
        assertEquals("Range 须 206", 206, file.getHttpStatus());
        assertTrue(file.isPartial());
        assertEquals(100, file.getBody().length);
        assertEquals(0, file.getRangeStart());
        assertEquals(99, file.getRangeEnd());
        assertEquals(1000, file.getTotalSize());
        assertEquals(SOURCE_BYTES[99], file.getBody()[99]);

        CmpAssetService.FileBytes openEnd = assetService.source(Fixtures.DOCUMENT_ID, "bytes=500-");
        assertEquals(206, openEnd.getHttpStatus());
        assertEquals(500, openEnd.getRangeStart());
        assertEquals(999, openEnd.getRangeEnd());
        assertEquals(500, openEnd.getBody().length);

        CmpAssetService.FileBytes clamped = assetService.source(Fixtures.DOCUMENT_ID, "bytes=900-2000");
        assertEquals("end 越界须收敛", 999, clamped.getRangeEnd());
        assertEquals(100, clamped.getBody().length);
    }

    public void testSourceInvalidRange416() throws Exception
    {
        String[] bad = {"bytes=1000-2000", "bytes=abc", "bytes=-10", "bytes=50-40", "bytes=0-1,5-6", "items=0-1"};
        for (String header : bad)
        {
            try
            {
                assetService.source(Fixtures.DOCUMENT_ID, header);
                fail("非法 Range 须 416: " + header);
            }
            catch (CmpException expected)
            {
                assertEquals("header=" + header, 416, expected.getHttpStatus());
                assertEquals("RANGE_NOT_SATISFIABLE", expected.getErrorCode());
            }
        }
    }

    public void testSourceUnknownDocument404() throws Exception
    {
        try
        {
            assetService.source("cmp-mvp-ffffffffffffffffffffffffffffffff", null);
            fail("未知文档须 404");
        }
        catch (CmpException expected)
        {
            assertEquals(404, expected.getHttpStatus());
        }
    }
}
