package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import com.ruoyi.cmp.storage.ObjectStorage;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * **目标资产读取证据**（TASK-CMP-READ-PERFORMANCE-04 §6.1）。
 *
 * <h3>它证明什么</h3>
 * 只证明「<b>这份结果身份下，这一个 assetId 对应的对象可读、且字节与 manifest 声明一致</b>」。
 *
 * <h3>它<b>不</b>证明什么（硬约束）</h3>
 * <ul>
 *   <li><b>不</b>证明其他资产可读或完好——本类只读取目标对象的字节；</li>
 *   <li><b>不</b>得出「结果可用」结论——不返回 {@code VerifiedResult}，不参与
 *       {@code isResultAvailable} / 保存 / 概览 / full 的完整性判断；</li>
 *   <li>因此「目标图正确、无关图损坏」时本类成功，而 full/结构/概览/保存仍按原契约拒绝。</li>
 * </ul>
 *
 * <h3>读取次数上界（单次目标资产响应）</h3>
 * manifest 至多 1 次、structure 至多 1 次、目标资产至多 1 次；<b>其他资产的字节读取为 0 次</b>。
 * Content-Type 来自同一次已验证上下文中 manifest 记录的 objectKey，不额外读取。
 *
 * <h3>与 {@link CmpResultService} 的关系</h3>
 * 本类是**不同返回类型**的独立路径（编译期即可区分），不接受布尔开关——
 * 避免「弱证据」被一个参数传播到保存/概览/full 等强边界。
 *
 * @author ruoyi
 */
public class CmpAssetReadContext
{
    private static final Logger log = LoggerFactory.getLogger(CmpAssetReadContext.class);

    /** 一次已验证的目标资产上下文（**不是** VerifiedResult；不表达全局可用性）。 */
    public static final class TargetAsset
    {
        private final String documentId;
        private final String cmpJobId;
        private final String assetId;
        private final String objectKey;
        private final byte[] bytes;
        private final String contentType;

        TargetAsset(String documentId, String cmpJobId, String assetId, String objectKey,
                    byte[] bytes, String contentType)
        {
            this.documentId = documentId;
            this.cmpJobId = cmpJobId;
            this.assetId = assetId;
            this.objectKey = objectKey;
            this.bytes = bytes;
            this.contentType = contentType;
        }

        public String getDocumentId()
        {
            return documentId;
        }

        public String getCmpJobId()
        {
            return cmpJobId;
        }

        public String getAssetId()
        {
            return assetId;
        }

        public String getObjectKey()
        {
            return objectKey;
        }

        public byte[] getBytes()
        {
            return bytes;
        }

        public String getContentType()
        {
            return contentType;
        }
    }

    private final CmpParseJobMapper parseJobMapper;
    private final ObjectStorage storage;
    private final CmpProperties props;
    /** 复用完整核验的结构/资产元数据校验器（同一包内可见），保证判据一致。 */
    private final CmpResultService resultService;

    public CmpAssetReadContext(CmpParseJobMapper parseJobMapper, ObjectStorage storage,
                               CmpProperties props, CmpResultService resultService)
    {
        this.parseJobMapper = parseJobMapper;
        this.storage = storage;
        this.props = props;
        this.resultService = resultService;
    }

    /**
     * 按**最新任务**读取目标资产（普通资产路由用）。
     */
    public TargetAsset readLatest(String documentId, String assetId) throws CmpException
    {
        CmpParseJob job = parseJobMapper.selectLatestByDocumentId(documentId);
        if (job == null)
        {
            throw CmpException.conflict(CmpResultService.NOT_READY, "尚未提交解析任务");
        }
        return read(job, assetId);
    }

    /**
     * 按**已定位的任务**读取目标资产（按 resultIdentity / 历史保存行定位，
     * 调用方负责保证 job 就是目标身份，不得回退最新）。
     */
    public TargetAsset read(CmpParseJob job, String assetId) throws CmpException
    {
        if (assetId == null || assetId.trim().isEmpty())
        {
            throw CmpException.notFound("ASSET_NOT_FOUND", "资产不存在");
        }
        verifyJobIdentity(job);
        // R1-1 [P1]：**成功状态前置**——终态非 SUCCEEDED 的记录没有"可读的目标资产"。
        // 原先 FAILED 但残留结果引用的记录会被接受（复核反例）。
        if (!"SUCCEEDED".equals(job.getNativeState()))
        {
            throw CmpException.conflict(CmpResultService.UNAVAILABLE,
                    "任务未成功（" + job.getNativeState() + "）");
        }

        String structureBucket = props.getBuckets().getStructure();

        // ---- 1) manifest：有界读取 + 与已保存摘要比对（唯一一次）
        byte[] manifestBytes = read(structureBucket, job.getResultManifestKey(),
                props.getResult().getMaxManifestBytes());
        if (!CmpIds.sha256Hex(manifestBytes).equalsIgnoreCase(job.getResultManifestSha256()))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "manifest 哈希不符");
        }
        ObjectNode manifest;
        try
        {
            manifest = (ObjectNode) CanonicalJson.parseObject(
                    new String(manifestBytes, StandardCharsets.UTF_8));
        }
        catch (Exception e)
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "manifest 非法");
        }

        // ---- 2) manifest 身份与键命名空间（只看与"这份身份"有关的部分）
        requireEquals(manifest.path("jobId").asText(null), job.getResultRefJobId(),
                "manifest.jobId 不符");
        requireEquals(manifest.path("attemptNo").asText(null),
                String.valueOf(job.getResultRefAttemptNo()), "manifest.attemptNo 不符");
        requireEquals(manifest.path("documentId").asText(null), job.getDocumentId(),
                "manifest.documentId 不符");
        String parserVersion = manifest.path("parserVersion").asText(null);
        String expectedManifestKey = job.getDocumentId() + "/" + parserVersion + "/jobs/"
                + job.getResultRefJobId() + "/a" + job.getResultRefAttemptNo() + "/manifest.json";
        if (!expectedManifestKey.equals(job.getResultManifestKey()))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "manifest 键命名空间不符");
        }

        // ---- 3) structure：有界读取 + 大小/SHA + 身份（唯一一次）
        JsonNode structureRef = manifest.path("structure");
        JsonNode input = manifest.path("input");
        String structureKey = structureRef.path("objectKey").asText(null);
        if (structureKey == null)
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "manifest.structure 缺失");
        }
        // R1-2 [P1]：**桶/键范围先验后读**——structure 桶必须是配置的结构桶，
        // 键必须落在当前结果命名空间内；否则零读取直接拒绝。
        String structureBucketActual = structureRef.path("bucket").asText(structureBucket);
        if (!structureBucket.equals(structureBucketActual))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "structure 桶越界");
        }
        requireKeyInNamespace(structureKey, job.getDocumentId(), parserVersionOf(manifest),
                job.getResultRefJobId(), job.getResultRefAttemptNo());
        byte[] structureBytes = read(structureBucketActual, structureKey,
                props.getResult().getMaxStructureBytes());
        String structureSha = structureRef.path("sha256").asText(null);
        // R1-1 [P1]：structure SHA 缺失不再是"可跳过"——没有摘要就没有可信依据。
        if (structureSha == null
                || !CmpIds.sha256Hex(structureBytes).equalsIgnoreCase(structureSha))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "structure 哈希不符");
        }
        // R2-1 [P1]：structureRef.sizeBytes **声明即必须合法**——存在则必须为非负整数，
        // 且实算字节数必须一致。字符串 INVALID / 负数 / 与实际不符一律拒绝，
        // 不再以"字段合法才检查"跳过（复核反例：INVALID/-1 均被接受）。
        if (structureRef.has("sizeBytes"))
        {
            JsonNode sz = structureRef.path("sizeBytes");
            if (!sz.isIntegralNumber() || sz.asLong() < 0)
            {
                throw CmpException.conflict(CmpResultService.INTEGRITY, "structure 大小声明非法");
            }
            if (structureBytes.length != sz.asLong())
            {
                throw CmpException.conflict(CmpResultService.INTEGRITY, "structure 大小不符");
            }
        }
        ObjectNode structure;
        try
        {
            structure = (ObjectNode) CanonicalJson.parseObject(
                    new String(structureBytes, StandardCharsets.UTF_8));
        }
        catch (Exception e)
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "structure 非法");
        }
        // R1-1 [P1]：复用完整核验的结构完整性校验（schema/身份/版本/必需字段），
        // 不读任何资产字节。覆盖复核反例：structure.documentId/parserVersion 不符。
        resultService.requireStructureComplete(structure, manifest);
        JsonNode structureSource = structure.path("source");
        requireEquals(structureSource.path("bucket").asText(null),
                input.path("bucket").asText(null), "structure.source.bucket 与 manifest.input 不符");
        requireEquals(structureSource.path("objectKey").asText(null),
                input.path("objectKey").asText(null), "structure.source.objectKey 与 manifest.input 不符");
        // R1-1 [P1]：structure.source.sha256 与 manifest.input 也必须一致（原实现漏掉）。
        // R2-1 [P1]：source 摘要**缺失即拒**——按可信结构/manifest 契约，两边都必须
        // 携带 64 位小写十六进制摘要且一致；缺失不再被解释为"不用检查"
        // （复核反例：任一侧缺失均被接受）。
        String sourceShaInStructure = structureSource.path("sha256").asText(null);
        String sourceShaInManifest = input.path("sha256").asText(null);
        if (sourceShaInStructure == null || !sourceShaInStructure.matches("^[0-9a-f]{64}$"))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY,
                    "structure.source.sha256 缺失或非法");
        }
        if (sourceShaInManifest == null || !sourceShaInManifest.matches("^[0-9a-f]{64}$"))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY,
                    "manifest.input.sha256 缺失或非法");
        }
        if (!sourceShaInStructure.equalsIgnoreCase(sourceShaInManifest))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY,
                    "structure.source.sha256 与 manifest.input 不符");
        }

        // ---- 4) 目标 assetId 必须在**这份**可信清单中唯一定位
        Map<String, JsonNode> manifestByKey = new LinkedHashMap<>();
        JsonNode target = null;
        for (JsonNode asset : manifest.path("assets"))
        {
            String key = asset.path("objectKey").asText("");
            if (key.isEmpty())
            {
                throw CmpException.conflict(CmpResultService.INTEGRITY, "manifest 资产缺少 objectKey");
            }
            if (manifestByKey.put(key, asset) != null)
            {
                throw CmpException.conflict(CmpResultService.INTEGRITY, "manifest 资产键重复");
            }
            // R1-1 [P1]：每个 manifest 资产都做元数据一致性校验（size 类型 / sha 格式），
            // 不是只查目标——manifest 是这份身份的权威清单，任何声明不规范都不可信。
            resultService.requireAssetMetadata(asset, "manifest");
            if (assetId.equals(asset.path("assetId").asText(null)))
            {
                if (target != null)
                {
                    throw CmpException.conflict(CmpResultService.INTEGRITY,
                            "manifest 中 assetId 不唯一: " + assetId);
                }
                target = asset;
            }
        }
        if (target == null)
        {
            throw CmpException.notFound("ASSET_NOT_FOUND", "资产不存在: " + assetId);
        }
        // R1-1 [P1]：structure 资产集合与 manifest **双向一致**（不读字节，只对键集合），
        // 复核反例"structure 少声明一个 manifest 资产"由此拒绝。
        java.util.Set<String> structureKeys = new java.util.HashSet<>();
        for (JsonNode asset : structure.path("assets"))
        {
            String key = asset.path("objectKey").asText("");
            if (key.isEmpty() || !manifestByKey.containsKey(key))
            {
                throw CmpException.conflict(CmpResultService.INTEGRITY, "资产键未列入 manifest");
            }
            structureKeys.add(key);
        }
        if (structureKeys.size() != manifestByKey.size())
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY,
                    "structure 资产集合与 manifest 不一致");
        }
        // 目标资产元数据（R1-1：size 必须是整数且 >= 0，字符串 INVALID 不再静默 asLong）
        resultService.requireAssetMetadata(target, "manifest");

        // ---- 5) 目标字节：唯一一次读取，实算 size/SHA
        String bucket = target.path("bucket").asText(props.getBuckets().getAssets());
        String key = target.path("objectKey").asText(null);
        // R1-2 [P1]：**桶/键范围先验后读**——目标桶必须是配置的资产桶、
        // 键必须落在当前结果命名空间内；否则零读取直接拒绝。
        // 复核反例：target_foreign_bucket / target_foreign_key 在拒绝前已经发生读取。
        if (!props.getBuckets().getAssets().equals(bucket))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "目标资产桶越界");
        }
        requireKeyInNamespace(key, job.getDocumentId(), parserVersionOf(manifest),
                job.getResultRefJobId(), job.getResultRefAttemptNo());
        long declaredSize = target.path("sizeBytes").asLong(-1L);
        String declaredSha = target.path("sha256").asText(null);
        byte[] bytes;
        try
        {
            bytes = storage.readAll(bucket, key, props.getResult().getMaxAssetBytes());
        }
        catch (Exception e)
        {
            log.warn("CMP 目标资产读取失败 documentId={} assetId={}", job.getDocumentId(), assetId, e);
            throw CmpException.conflict(CmpResultService.INTEGRITY, "资产读取失败");
        }
        if (declaredSize >= 0 && bytes.length != declaredSize)
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "目标资产大小不符");
        }
        if (declaredSha == null || !CmpIds.sha256Hex(bytes).equalsIgnoreCase(declaredSha))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "目标资产哈希不符");
        }

        // ---- 6) Content-Type 来自同一上下文（不再为它做第二轮核验）
        return new TargetAsset(job.getDocumentId(), job.getCmpJobId(), assetId, key, bytes,
                CmpAssetService.contentTypeByKey(key));
    }

    /** 任务必须具备完整结果身份（否则没有"目标资产"可读）。 */
    private static void verifyJobIdentity(CmpParseJob job) throws CmpException
    {
        if (job.getResultRefJobId() == null || job.getResultRefAttemptNo() == null
                || job.getResultManifestKey() == null || job.getResultManifestSha256() == null)
        {
            throw CmpException.conflict(CmpResultService.NOT_READY, "缺少正式结果引用");
        }
    }

    /** 从 manifest 取解析器版本（在 structure 读取之前就要用于键范围校验）。 */
    private static String parserVersionOf(ObjectNode manifest)
    {
        return manifest.path("parserVersion").asText(null);
    }

    /**
     * R1-2 [P1]：对象键必须落在**当前结果命名空间**内，否则零读取拒绝。
     * 拒绝路径遍历（".."）与指向前缀但属于其他文档/任务/attempt 的键。
     */
    private static void requireKeyInNamespace(String key, String documentId,
                                              String parserVersion, String jobId,
                                              Integer attemptNo) throws CmpException
    {
        if (key == null || key.contains(".."))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "对象键非法");
        }
        String prefix = documentId + "/" + parserVersion + "/jobs/" + jobId + "/a" + attemptNo + "/";
        if (!key.startsWith(prefix))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "对象键越界");
        }
    }

    private static void requireEquals(String actual, String expected, String message)
            throws CmpException
    {
        if (actual == null || expected == null || !actual.equals(expected))
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, message);
        }
    }

    private byte[] read(String bucket, String key, long maxBytes) throws CmpException
    {
        if (key == null)
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "对象键缺失");
        }
        try
        {
            return storage.readAll(bucket, key, maxBytes);
        }
        catch (Exception e)
        {
            throw CmpException.conflict(CmpResultService.INTEGRITY, "对象读取失败");
        }
    }
}
