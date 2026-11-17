package com.ruoyi.cmp.fakes;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;

import java.nio.charset.StandardCharsets;
import java.util.Date;

/**
 * 核验测试夹具：构造配套的 manifest / structure / job / document
 */
public final class Fixtures
{
    public static final String DOCUMENT_ID = "cmp-mvp-0123456789abcdef0123456789abcdef";
    public static final String PARSER_VERSION = "parser-1.0.0";
    public static final String JOB_ID = "pj-0123456789abcdef0123456789abcdef";
    public static final int ATTEMPT_NO = 1;
    public static final String STRUCTURE_KEY = DOCUMENT_ID + "/" + PARSER_VERSION + "/jobs/" + JOB_ID + "/a1/structure.json";
    public static final String MANIFEST_KEY = DOCUMENT_ID + "/" + PARSER_VERSION + "/jobs/" + JOB_ID + "/a1/manifest.json";
    public static final String SOURCE_KEY = DOCUMENT_ID + "/source.pdf";

    private Fixtures()
    {
    }

    /** 结构：S1{B1,B2} S2(parent=S1){B2,B3} S3(parent=S1){B4}；含 text/table/image 三型 */
    public static ObjectNode structure()
    {
        ObjectNode root = CanonicalJson.obj();
        root.put("schemaVersion", "1.0");
        root.put("documentId", DOCUMENT_ID);
        root.put("parserVersion", PARSER_VERSION);
        ObjectNode source = CanonicalJson.obj();
        source.put("bucket", "cmp-source");
        source.put("objectKey", SOURCE_KEY);
        source.put("sha256", CmpIds.sha256Hex("%PDF-fake".getBytes(StandardCharsets.UTF_8)));
        root.set("source", source);
        root.put("pageCount", 3);

        ArrayNode sections = root.putArray("sections");
        sections.add(section("S1", null, 0, new String[]{"B1", "B2"}));
        sections.add(section("S2", "S1", 1, new String[]{"B2", "B3"}));
        sections.add(section("S3", "S1", 2, new String[]{"B4"}));

        ArrayNode blocks = root.putArray("blocks");
        blocks.add(textBlock("B1", "S1", 0, 1, "标题文本 verbatim"));
        blocks.add(tableBlock("B2", "S1", 1, 2));
        blocks.add(textBlock("B3", "S2", 2, 2, "子章节 文本 & <特殊> \"字符\""));
        blocks.add(imageBlock("B4", "S3", 3, 3, "IM1"));

        ArrayNode assets = root.putArray("assets");
        ObjectNode asset = CanonicalJson.obj();
        asset.put("assetId", "IM1");
        asset.put("type", "embedded_image");
        asset.put("page", 3);
        asset.put("objectKey", DOCUMENT_ID + "/" + PARSER_VERSION + "/jobs/" + JOB_ID + "/a1/assets/IM1.png");
        asset.put("extractionStatus", "SUCCESS");
        assets.add(asset);

        ArrayNode warnings = root.putArray("warnings");
        ObjectNode warning = CanonicalJson.obj();
        warning.put("code", "TABLE_PARTIAL");
        warning.put("message", "表格部分识别");
        warning.put("sectionId", "S2");
        warnings.add(warning);
        return root;
    }

    public static byte[] structureBytes()
    {
        return CanonicalJson.canonical(structure()).getBytes(StandardCharsets.UTF_8);
    }

    /** manifest：structure 指向夹具结构；资产含 IM1 */
    public static ObjectNode manifest(byte[] structureBytes, String structureSha)
    {
        ObjectNode root = CanonicalJson.obj();
        root.put("manifestVersion", "1.0");
        root.put("documentId", DOCUMENT_ID);
        root.put("jobId", JOB_ID);
        root.put("attemptNo", ATTEMPT_NO);
        root.put("parserVersion", PARSER_VERSION);
        root.put("schemaVersion", "1.0");
        root.put("contentKey", "ck-" + CmpIds.sha256Hex("content".getBytes(StandardCharsets.UTF_8)));
        ObjectNode input = CanonicalJson.obj();
        input.put("bucket", "cmp-source");
        input.put("objectKey", SOURCE_KEY);
        input.put("sha256", CmpIds.sha256Hex("%PDF-fake".getBytes(StandardCharsets.UTF_8)));
        root.set("input", input);
        ObjectNode options = CanonicalJson.obj();
        ObjectNode canonical = CanonicalJson.obj();
        canonical.put("exportProfile", "standard");
        canonical.putArray("figureRegions");
        canonical.putArray("pageRenderPages");
        canonical.put("renderDpi", 150);
        options.put("sha256", CmpIds.sha256Hex("{}".getBytes(StandardCharsets.UTF_8)));
        options.set("canonical", canonical);
        root.set("options", options);
        ObjectNode structure = CanonicalJson.obj();
        structure.put("bucket", "cmp-structured");
        structure.put("objectKey", STRUCTURE_KEY);
        structure.put("sizeBytes", structureBytes.length);
        structure.put("sha256", structureSha);
        root.set("structure", structure);
        ArrayNode assets = root.putArray("assets");
        ObjectNode asset = CanonicalJson.obj();
        asset.put("assetId", "IM1");
        asset.put("type", "embedded_image");
        asset.put("page", 3);
        asset.put("bucket", "cmp-assets");
        asset.put("objectKey", DOCUMENT_ID + "/" + PARSER_VERSION + "/jobs/" + JOB_ID + "/a1/assets/IM1.png");
        asset.put("sizeBytes", 4);
        asset.put("sha256", CmpIds.sha256Hex(new byte[]{1, 2, 3, 4}));
        assets.add(asset);
        return root;
    }

    /** 与 manifest 中 IM1 声明完全一致的资产字节（占位夹具不得充当完整性正例）。 */
    public static final byte[] ASSET_BYTES = new byte[] {1, 2, 3, 4};

    /** 资产对象键（与 manifest 声明一致）。 */
    public static String assetKey()
    {
        return DOCUMENT_ID + "/" + PARSER_VERSION + "/jobs/" + JOB_ID + "/a1/assets/IM1.png";
    }

    /**
     * 播种一份**完整且真实**的发布结果到存储（manifest/structure/资产实物三者一致）。
     * 需要"结果可用"的正例必须走这里，不得只写 manifest 与 structure。
     */
    public static byte[] seedCompletePublication(FakeObjectStorage storage, ObjectNode manifest)
    {
        byte[] manifestBytes = manifestBytes(manifest);
        storage.seed("cmp-structured", MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", STRUCTURE_KEY, structureBytes());
        storage.seed("cmp-assets", assetKey(), ASSET_BYTES);
        return manifestBytes;
    }

    public static byte[] manifestBytes(ObjectNode manifest)
    {
        return CanonicalJson.canonical(manifest).getBytes(StandardCharsets.UTF_8);
    }

    /** SUCCEEDED + 正式引用的任务记录（manifestSha 须与入库 manifest 字节一致） */
    public static CmpParseJob succeededJob(String manifestSha)
    {
        CmpParseJob job = new CmpParseJob();
        job.setCmpJobId("cmpj-test000000000000000000000001");
        job.setDocumentId(DOCUMENT_ID);
        job.setIdempotencyKey("idem-key-0001");
        job.setSyncState("SYNCED");
        job.setNativeState("SUCCEEDED");
        job.setPythonJobId(JOB_ID);
        job.setResultRefJobId(JOB_ID);
        job.setResultRefAttemptNo(ATTEMPT_NO);
        job.setResultManifestKey(MANIFEST_KEY);
        job.setResultManifestSha256(manifestSha);
        job.setCreatedAt(new Date());
        job.setUpdatedAt(new Date());
        return job;
    }

    public static CmpDocument storedDocument()
    {
        CmpDocument document = new CmpDocument();
        document.setDocumentId(DOCUMENT_ID);
        document.setDisplayName("demo.pdf");
        document.setSourceBucket("cmp-source");
        document.setSourceObjectKey(SOURCE_KEY);
        document.setSizeBytes(9L);
        document.setSha256(CmpIds.sha256Hex("%PDF-fake".getBytes(StandardCharsets.UTF_8)));
        document.setUploadStatus("STORED");
        document.setCreatedAt(new Date());
        return document;
    }

    private static ObjectNode section(String id, String parentId, int order, String[] blockIds)
    {
        ObjectNode section = CanonicalJson.obj();
        section.put("sectionId", id);
        section.put("number", "1");
        section.put("title", "章节" + id);
        section.put("normalizedTitle", "章节" + id);
        section.put("level", parentId == null ? 1 : 2);
        if (parentId == null)
        {
            section.putNull("parentId");
        }
        else
        {
            section.put("parentId", parentId);
        }
        ArrayNode breadcrumb = section.putArray("breadcrumb");
        breadcrumb.add("章节" + id);
        section.put("headingPage", 1);
        section.put("pageStart", 1);
        section.put("pageEnd", 1);
        section.put("order", order);
        section.put("headingConfidence", 0.9);
        ArrayNode direct = section.putArray("directBlockIds");
        for (String blockId : blockIds)
        {
            direct.add(blockId);
        }
        section.putArray("warnings");
        return section;
    }

    private static void baseBlock(ObjectNode block, String id, String sectionId, int order, int page)
    {
        block.put("blockId", id);
        block.put("sectionId", sectionId);
        block.put("order", order);
        block.put("page", page);
        ArrayNode bbox = block.putArray("bbox");
        bbox.add(0).add(0).add(100).add(50);
    }

    public static ObjectNode textBlock(String id, String sectionId, int order, int page, String text)
    {
        ObjectNode block = CanonicalJson.obj();
        baseBlock(block, id, sectionId, order, page);
        block.put("type", "text");
        block.put("text", text);
        return block;
    }

    public static ObjectNode tableBlock(String id, String sectionId, int order, int page)
    {
        ObjectNode block = CanonicalJson.obj();
        baseBlock(block, id, sectionId, order, page);
        block.put("type", "table");
        ArrayNode rows = block.putArray("rows");
        ArrayNode row = rows.addArray();
        row.add("A1");
        row.add("B1");
        block.put("extractionStatus", "SUCCESS");
        return block;
    }

    public static ObjectNode imageBlock(String id, String sectionId, int order, int page, String assetId)
    {
        ObjectNode block = CanonicalJson.obj();
        baseBlock(block, id, sectionId, order, page);
        block.put("type", "image");
        block.put("assetId", assetId);
        return block;
    }

    // ---------------- TASK-CMP-ITEMS-01：正式条目夹具 ----------------

    /** 正式条目 ID（目录内真实条目，CMP-G01 A.1）。 */
    public static final String REQUIREMENT_ID = "CMP-REQ-0001";

    /** 另一个正式条目（CMP-G04），用于"不同条目"隔离用例。 */
    public static final String REQUIREMENT_ID_2 = "CMP-REQ-0010";

    /**
     * 与服务端当前核验结果一致的结果身份（§5）。
     * 判据全部来自 {@link #succeededJob(String)} 的 resultRef。
     */
    public static com.ruoyi.cmp.dto.ResultIdentity resultIdentity(String manifestSha)
    {
        com.ruoyi.cmp.dto.ResultIdentity identity = new com.ruoyi.cmp.dto.ResultIdentity();
        identity.setJobId(JOB_ID);
        identity.setAttemptNo(ATTEMPT_NO);
        identity.setManifestSha256(manifestSha);
        identity.setCmpJobId("cmpj-test000000000000000000000001");
        return identity;
    }
}
