package com.ruoyi.cmp.dto;

/**
 * 结果身份（TASK-CMP-ITEMS-01 §5）：前端浏览结构时拿到的版本标识。
 *
 * 预览与保存必须原样带回；服务端据此判定是否与自己当前核验结果一致，
 * 不一致返回 409 RESULT_VERSION_CONFLICT，**不静默换新内容**。
 *
 * 仅凭 jobId 或"文档最新任务"不得代表浏览版本，因此 attemptNo 与
 * manifestSha256 同为必要判据。
 *
 * @author ruoyi
 */
public class ResultIdentity
{
    /** 正式结果 jobId（resultRef 语义，可能与请求任务 ID 不同）。 */
    private String jobId;

    /** attempt 序号。 */
    private Integer attemptNo;

    /** manifest 字节 SHA-256。 */
    private String manifestSha256;

    /** CMP 任务身份（定位用，可选）。 */
    private String cmpJobId;

    public String getJobId()
    {
        return jobId;
    }

    public void setJobId(String jobId)
    {
        this.jobId = jobId;
    }

    public Integer getAttemptNo()
    {
        return attemptNo;
    }

    public void setAttemptNo(Integer attemptNo)
    {
        this.attemptNo = attemptNo;
    }

    public String getManifestSha256()
    {
        return manifestSha256;
    }

    public void setManifestSha256(String manifestSha256)
    {
        this.manifestSha256 = manifestSha256;
    }

    public String getCmpJobId()
    {
        return cmpJobId;
    }

    public void setCmpJobId(String cmpJobId)
    {
        this.cmpJobId = cmpJobId;
    }
}
