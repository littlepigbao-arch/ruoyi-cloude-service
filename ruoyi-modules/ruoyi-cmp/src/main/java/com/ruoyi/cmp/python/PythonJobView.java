package com.ruoyi.cmp.python;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Python ParseJobView 原始视图（§5，只取 CMP 需要的字段，未知字段忽略）
 *
 * @author ruoyi
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PythonJobView
{
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class JobError
    {
        private String code;
        private String message;
        private String traceId;

        public String getCode()
        {
            return code;
        }

        public void setCode(String code)
        {
            this.code = code;
        }

        public String getMessage()
        {
            return message;
        }

        public void setMessage(String message)
        {
            this.message = message;
        }

        public String getTraceId()
        {
            return traceId;
        }

        public void setTraceId(String traceId)
        {
            this.traceId = traceId;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class JobResultRef
    {
        private String jobId;
        private Integer attemptNo;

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
    }

    private String jobId;
    private String state;
    private Integer attemptNo;
    private String documentId;
    private JobError error;
    private JobResultRef resultRef;
    private String publishedManifestKey;
    private String publishedManifestSha256;
    private String traceId;

    public String getJobId()
    {
        return jobId;
    }

    public void setJobId(String jobId)
    {
        this.jobId = jobId;
    }

    public String getState()
    {
        return state;
    }

    public void setState(String state)
    {
        this.state = state;
    }

    public Integer getAttemptNo()
    {
        return attemptNo;
    }

    public void setAttemptNo(Integer attemptNo)
    {
        this.attemptNo = attemptNo;
    }

    public String getDocumentId()
    {
        return documentId;
    }

    public void setDocumentId(String documentId)
    {
        this.documentId = documentId;
    }

    public JobError getError()
    {
        return error;
    }

    public void setError(JobError error)
    {
        this.error = error;
    }

    public JobResultRef getResultRef()
    {
        return resultRef;
    }

    public void setResultRef(JobResultRef resultRef)
    {
        this.resultRef = resultRef;
    }

    public String getPublishedManifestKey()
    {
        return publishedManifestKey;
    }

    public void setPublishedManifestKey(String publishedManifestKey)
    {
        this.publishedManifestKey = publishedManifestKey;
    }

    public String getPublishedManifestSha256()
    {
        return publishedManifestSha256;
    }

    public void setPublishedManifestSha256(String publishedManifestSha256)
    {
        this.publishedManifestSha256 = publishedManifestSha256;
    }

    public String getTraceId()
    {
        return traceId;
    }

    public void setTraceId(String traceId)
    {
        this.traceId = traceId;
    }
}
