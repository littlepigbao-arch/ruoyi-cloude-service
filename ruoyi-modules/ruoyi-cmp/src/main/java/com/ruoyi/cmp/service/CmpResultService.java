package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import com.ruoyi.cmp.storage.ObjectStorage;
import com.ruoyi.cmp.storage.ObjectStorageException;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 结果核验服务（A7/A8/B1/B2 的 §4.3 四条硬条件）
 *
 * 全部为有界读取；任一核验失败抛 RESULT_INTEGRITY。
 *
 * @author ruoyi
 */
@Service
public class CmpResultService
{
    private static final Logger log = LoggerFactory.getLogger(CmpResultService.class);

    public static final String INTEGRITY = "RESULT_INTEGRITY";
    public static final String UNAVAILABLE = "RESULT_UNAVAILABLE";
    public static final String NOT_READY = "RESULT_NOT_READY";

    /** 核验通过的结构化结果 */
    public static final class VerifiedResult
    {
        private final CmpParseJob job;
        private final byte[] manifestBytes;
        private final ObjectNode manifest;
        private final byte[] structureBytes;
        private final ObjectNode structure;

        public VerifiedResult(CmpParseJob job, byte[] manifestBytes, ObjectNode manifest,
                              byte[] structureBytes, ObjectNode structure)
        {
            this.job = job;
            this.manifestBytes = manifestBytes;
            this.manifest = manifest;
            this.structureBytes = structureBytes;
            this.structure = structure;
        }

        public CmpParseJob getJob()
        {
            return job;
        }

        public byte[] getManifestBytes()
        {
            return manifestBytes;
        }

        public ObjectNode getManifest()
        {
            return manifest;
        }

        public byte[] getStructureBytes()
        {
            return structureBytes;
        }

        public ObjectNode getStructure()
        {
            return structure;
        }
    }

    private final CmpParseJobMapper parseJobMapper;
    private final ObjectStorage storage;
    private final CmpProperties props;

    public CmpResultService(CmpParseJobMapper parseJobMapper, ObjectStorage storage, CmpProperties props)
    {
        this.parseJobMapper = parseJobMapper;
        this.storage = storage;
        this.props = props;
    }

    /**
     * 取文档最新任务
     */
    public CmpParseJob latestJob(String documentId)
    {
        return parseJobMapper.selectLatestByDocumentId(documentId);
    }

    /**
     * §4.3 四条硬条件是否全部成立（视图 resultAvailable 用）
     */
    public boolean isResultAvailable(CmpParseJob job)
    {
        if (job == null)
        {
            return false;
        }
        try
        {
            verify(job);
            return true;
        }
        catch (CmpException e)
        {
            return false;
        }
    }

    /**
     * A7/A8/B1/B2 入口：加载并核验，失败抛 CmpException
     */
    public VerifiedResult requireVerified(String documentId) throws CmpException
    {
        CmpParseJob job = latestJob(documentId);
        if (job == null)
        {
            throw CmpException.conflict(NOT_READY, "尚未提交解析任务");
        }
        return verify(job);
    }

    /**
     * 指定结果版本核验（B1/B2 resultId 场景）
     */
    public VerifiedResult requireVerified(CmpParseJob job) throws CmpException
    {
        if (job == null)
        {
            throw CmpException.conflict(NOT_READY, "结果不存在");
        }
        return verify(job);
    }

    /**
     * §4.3 全量核验
     */
    public VerifiedResult verify(CmpParseJob job) throws CmpException
    {
        // 条件 1：native_state == SUCCEEDED
        if (!"SUCCEEDED".equals(job.getNativeState()))
        {
            if ("FAILED".equals(job.getNativeState()) || "CANCELLED".equals(job.getNativeState()))
            {
                throw CmpException.conflict(UNAVAILABLE, "任务未成功（" + job.getNativeState() + "）");
            }
            throw CmpException.conflict(NOT_READY, "任务尚未成功（" + job.getNativeState() + "）");
        }
        // 条件 2/3：正式引用与发布键
        if (job.getResultRefJobId() == null || job.getResultRefAttemptNo() == null
                || job.getResultManifestKey() == null || job.getResultManifestSha256() == null)
        {
            throw CmpException.conflict(UNAVAILABLE, "缺少正式结果引用");
        }
        return verifyAgainstRefs(job);
    }

    /**
     * 字节级核验（独立于状态机，便于测试与复用）
     */
    public VerifiedResult verifyAgainstRefs(CmpParseJob job) throws CmpException
    {
        String documentId = job.getDocumentId();
        String structureBucket = props.getBuckets().getStructure();

        // 4a. manifest 有界读取 + 字节哈希
        byte[] manifestBytes = read(structureBucket, job.getResultManifestKey(),
                props.getResult().getMaxManifestBytes());
        String actualSha = CmpIds.sha256Hex(manifestBytes);
        if (!actualSha.equalsIgnoreCase(job.getResultManifestSha256()))
        {
            log.warn("CMP manifest 哈希不符 job={}", job.getCmpJobId());
            throw CmpException.conflict(INTEGRITY, "manifest 哈希不符");
        }

        ObjectNode manifest;
        try
        {
            manifest = (ObjectNode) CanonicalJson.parseObject(new String(manifestBytes, java.nio.charset.StandardCharsets.UTF_8));
        }
        catch (Exception e)
        {
            throw CmpException.conflict(INTEGRITY, "manifest 非法");
        }

        // 4b. 身份：jobId / attemptNo / documentId
        requireEquals(manifest.path("jobId").asText(null), job.getResultRefJobId(), "manifest.jobId 不符");
        requireEquals(manifest.path("attemptNo").asText(null), String.valueOf(job.getResultRefAttemptNo()),
                "manifest.attemptNo 不符");
        requireEquals(manifest.path("documentId").asText(null), documentId, "manifest.documentId 不符");

        // 4c. 键命名空间：{documentId}/{parserVersion}/jobs/{jobId}/a{n}/manifest.json
        String parserVersion = manifest.path("parserVersion").asText(null);
        String expectedKey = documentId + "/" + parserVersion + "/jobs/" + job.getResultRefJobId()
                + "/a" + job.getResultRefAttemptNo() + "/manifest.json";
        if (!expectedKey.equals(job.getResultManifestKey()))
        {
            log.warn("CMP manifest 键命名空间不符 expected={} actual={}", expectedKey, job.getResultManifestKey());
            throw CmpException.conflict(INTEGRITY, "manifest 键命名空间不符");
        }

        // 4d. structure 有界读取 + 哈希 + 身份
        JsonNode structureRef = manifest.path("structure");
        JsonNode input = manifest.path("input");
        String structureBucketActual = structureRef.path("bucket").asText(structureBucket);
        String structureKey = structureRef.path("objectKey").asText(null);
        if (structureKey == null)
        {
            throw CmpException.conflict(INTEGRITY, "manifest.structure 缺失");
        }
        byte[] structureBytes = read(structureBucketActual, structureKey, props.getResult().getMaxStructureBytes());
        String structureSha = structureRef.path("sha256").asText(null);
        if (structureSha != null && !CmpIds.sha256Hex(structureBytes).equalsIgnoreCase(structureSha))
        {
            log.warn("CMP structure 哈希不符 job={}", job.getCmpJobId());
            throw CmpException.conflict(INTEGRITY, "structure 哈希不符");
        }
        ObjectNode structure;
        try
        {
            structure = (ObjectNode) CanonicalJson.parseObject(new String(structureBytes, java.nio.charset.StandardCharsets.UTF_8));
        }
        catch (Exception e)
        {
            throw CmpException.conflict(INTEGRITY, "structure 非法");
        }
        JsonNode structureSource = structure.path("source");
        requireEquals(structureSource.path("bucket").asText(null), input.path("bucket").asText(null),
                "structure.source.bucket 与 manifest.input 不符");
        requireEquals(structureSource.path("objectKey").asText(null), input.path("objectKey").asText(null),
                "structure.source.objectKey 与 manifest.input 不符");
        String inputSha = input.path("sha256").asText(null);
        if (inputSha != null && inputSha.length() == 64)
        {
            requireEquals(structureSource.path("sha256").asText(null), inputSha,
                    "structure.source.sha256 与 manifest.input 不符");
        }

        // 4e-1. structure 完整性（R3）：必需字段、版本与身份，不能只校验 source。
        requireStructureComplete(structure, manifest);

        // 4e-2. 资产集合：structure 与 manifest 必须完全一致（双向），不能只做子集判定。
        Map<String, JsonNode> manifestByKey = new HashMap<>();
        for (JsonNode asset : manifest.path("assets"))
        {
            String key = asset.path("objectKey").asText("");
            if (key.isEmpty())
            {
                throw CmpException.conflict(INTEGRITY, "manifest 资产缺少 objectKey");
            }
            if (manifestByKey.put(key, asset) != null)
            {
                throw CmpException.conflict(INTEGRITY, "manifest 资产键重复");
            }
            requireAssetMetadata(asset, "manifest");
        }
        Set<String> structureKeys = new HashSet<>();
        for (JsonNode asset : structure.path("assets"))
        {
            String key = asset.path("objectKey").asText("");
            if (key.isEmpty() || !manifestByKey.containsKey(key))
            {
                log.warn("CMP 资产键未列入 manifest key={}", key);
                throw CmpException.conflict(INTEGRITY, "资产键未列入 manifest");
            }
            structureKeys.add(key);
        }
        if (structureKeys.size() != manifestByKey.size())
        {
            throw CmpException.conflict(INTEGRITY, "structure 资产集合与 manifest 不一致");
        }

        // 4f. 资产**实物**核验（R2-2）：缺失或字节漂移的资产不得让结果判为可用，
        // 也不得进入属性装配。此前的核验只做键集合比对，且实物核验仅接在下载接口上，
        // 导致"结果可用=true / 属性保存成功"而图片实际已损坏。这里下沉到统一边界，
        // 使 可用性 / 属性预览 / 属性保存 三者共享同一次完整核验。
        requireAssetsPresent(manifestByKey);

        return new VerifiedResult(job, manifestBytes, manifest, structureBytes, structure);
    }

    private byte[] read(String bucket, String key, long maxBytes) throws CmpException
    {
        try
        {
            return storage.readAll(bucket, key, maxBytes);
        }
        catch (Exception e)
        {
            log.warn("CMP 结果读取失败 bucket={} key={}", bucket, key, e);
            throw CmpException.conflict(INTEGRITY, "结果对象读取失败");
        }
    }

    private static void requireEquals(String actual, String expected, String message) throws CmpException
    {
        if (actual == null || expected == null || !actual.equals(expected))
        {
            throw CmpException.conflict(INTEGRITY, message);
        }
    }

    /**
     * structure 完整性（R3）：仅含 source 的残缺 JSON 不得被视为可用正式结果。
     */
    void requireStructureComplete(ObjectNode structure, JsonNode manifest) throws CmpException
    {
        requireEquals(structure.path("schemaVersion").asText(null), "1.0",
                "structure.schemaVersion 必须为 1.0");
        String structureDoc = structure.path("documentId").asText(null);
        if (structureDoc == null || structureDoc.isEmpty())
        {
            throw CmpException.conflict(INTEGRITY, "structure.documentId 缺失");
        }
        requireEquals(structureDoc, manifest.path("documentId").asText(null),
                "structure.documentId 与 manifest 不符");
        String structureParser = structure.path("parserVersion").asText(null);
        if (structureParser == null || !structureParser.matches("^parser-[0-9]+[.][0-9]+[.][0-9]+$"))
        {
            throw CmpException.conflict(INTEGRITY, "structure.parserVersion 非法");
        }
        requireEquals(structureParser, manifest.path("parserVersion").asText(null),
                "structure.parserVersion 与 manifest 不符");
        if (!structure.path("pageCount").isInt() || structure.path("pageCount").asInt() < 1)
        {
            throw CmpException.conflict(INTEGRITY, "structure.pageCount 非法");
        }
        for (String field : new String[] {"sections", "blocks", "assets", "warnings"})
        {
            if (!structure.path(field).isArray())
            {
                throw CmpException.conflict(INTEGRITY, "structure." + field + " 必须为数组");
            }
        }
        for (JsonNode block : structure.path("blocks"))
        {
            if (block.path("blockId").asText("").isEmpty() || !block.path("order").isInt())
            {
                throw CmpException.conflict(INTEGRITY, "structure.blocks 含缺 blockId/order 的块");
            }
        }
    }

    /** manifest 资产必须携带可核验的 sizeBytes 与 sha256（R3）。 */
    void requireAssetMetadata(JsonNode asset, String source) throws CmpException
    {
        if (!asset.path("sizeBytes").isIntegralNumber() || asset.path("sizeBytes").asLong() < 0)
        {
            throw CmpException.conflict(INTEGRITY, source + " 资产缺少合法 sizeBytes");
        }
        String sha = asset.path("sha256").asText("");
        if (!sha.matches("^[0-9a-f]{64}$"))
        {
            throw CmpException.conflict(INTEGRITY, source + " 资产缺少合法 sha256");
        }
    }

    /**
     * 资产实物核验（R3）：实算 size/sha 必须与 manifest 声明一致。
     * 损坏/被替换的资产不得呈现为核验成功，也不得填入属性。
     */
    void requireAssetMatchesManifest(JsonNode manifestAsset, String bucket, String key,
                                     byte[] bytes) throws CmpException
    {
        long declaredSize = manifestAsset.path("sizeBytes").asLong(-1);
        String declaredSha = manifestAsset.path("sha256").asText("");
        if (declaredSize != bytes.length)
        {
            log.warn("CMP 资产大小不符 bucket={} key={} 实际={} 声明={}",
                    bucket, key, bytes.length, declaredSize);
            throw CmpException.conflict(INTEGRITY, "资产大小与 manifest 不符");
        }
        if (!CmpIds.sha256Hex(bytes).equalsIgnoreCase(declaredSha))
        {
            log.warn("CMP 资产哈希不符 bucket={} key={}", bucket, key);
            throw CmpException.conflict(INTEGRITY, "资产哈希与 manifest 不符");
        }
    }

    /** 单个资产实物核验上限（有界读取，避免整包无界加载）。 */
    private static final long MAX_ASSET_VERIFY_BYTES = 16L * 1024 * 1024;

    /**
     * 逐个资产核验实物（R2-2）：存在、大小、SHA-256 均须与 manifest 声明一致。
     * 任一不符即 RESULT_INTEGRITY——保证"可用结果"必然每个资产都可读且未被替换。
     */
    void requireAssetsPresent(Map<String, JsonNode> manifestByKey) throws CmpException
    {
        for (Map.Entry<String, JsonNode> entry : manifestByKey.entrySet())
        {
            JsonNode asset = entry.getValue();
            String bucket = asset.path("bucket").asText(props.getBuckets().getAssets());
            String key = entry.getKey();
            long maxBytes = Math.min(MAX_ASSET_VERIFY_BYTES,
                    Math.max(props.getResult().getMaxAssetBytes(), 1));
            byte[] bytes;
            try
            {
                bytes = storage.readAll(bucket, key, maxBytes);
            }
            catch (Exception e)
            {
                log.warn("CMP 资产实物核验失败（读取） bucket={} key={}", bucket, key, e);
                throw CmpException.conflict(INTEGRITY, "资产不存在或不可读");
            }
            requireAssetMatchesManifest(asset, bucket, key, bytes);
        }
    }
}
