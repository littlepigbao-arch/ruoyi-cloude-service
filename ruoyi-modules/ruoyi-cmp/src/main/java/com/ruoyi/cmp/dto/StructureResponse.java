package com.ruoyi.cmp.dto;

/**
 * A7 结构响应 {structure, manifest:{key,sha256}, warnings}
 *
 * @author ruoyi
 */
public class StructureResponse
{
    /** manifest 摘要 */
    public static class ManifestRef
    {
        private String key;
        private String sha256;

        public ManifestRef()
        {
        }

        public ManifestRef(String key, String sha256)
        {
            this.key = key;
            this.sha256 = sha256;
        }

        public String getKey()
        {
            return key;
        }

        public void setKey(String key)
        {
            this.key = key;
        }

        public String getSha256()
        {
            return sha256;
        }

        public void setSha256(String sha256)
        {
            this.sha256 = sha256;
        }
    }

    /** DocumentStructure v1（解析后的 JSON 对象） */
    private Object structure;
    private ManifestRef manifest;
    private Object warnings;

    /**
     * 结果身份（TASK-CMP-ITEMS-01 §5）：前端保存当前浏览结构时携带的版本标识。
     * 预览/保存必须原样带回，服务端据此判定是否发生版本变化。
     */
    private ResultIdentity resultIdentity;

    public StructureResponse()
    {
    }

    public StructureResponse(Object structure, ManifestRef manifest, Object warnings,
                             ResultIdentity resultIdentity)
    {
        this.structure = structure;
        this.manifest = manifest;
        this.warnings = warnings;
        this.resultIdentity = resultIdentity;
    }

    public ResultIdentity getResultIdentity()
    {
        return resultIdentity;
    }

    public void setResultIdentity(ResultIdentity resultIdentity)
    {
        this.resultIdentity = resultIdentity;
    }

    public Object getStructure()
    {
        return structure;
    }

    public void setStructure(Object structure)
    {
        this.structure = structure;
    }

    public ManifestRef getManifest()
    {
        return manifest;
    }

    public void setManifest(ManifestRef manifest)
    {
        this.manifest = manifest;
    }

    public Object getWarnings()
    {
        return warnings;
    }

    public void setWarnings(Object warnings)
    {
        this.warnings = warnings;
    }
}
