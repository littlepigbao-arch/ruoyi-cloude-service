package com.ruoyi.inventory.domain.dto;

import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 909 GET /jobs/{job_id} 响应（契约 §2.3）。
 *
 * MI 有问题仍 status=succeeded、has_issues=true；
 * 错误保留 InventoryError 的 code/message/role/details。
 *
 * @author ruoyi
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Inventory909JobStatus
{
    @JsonProperty("job_id")
    private String jobId;

    /** queued / running / succeeded / failed */
    @JsonProperty("status")
    private String status;

    /** queued / materialize / sspl / mi / disposal / word / package / upload / done / failed */
    @JsonProperty("phase")
    private String phase;

    @JsonProperty("phases")
    private List<Inventory909JobPhase> phases;

    @JsonProperty("attempt")
    private Integer attempt;

    /** complete / partial / single（未定可为 null） */
    @JsonProperty("package_kind")
    private String packageKind;

    @JsonProperty("outputs")
    private List<String> outputs;

    @JsonProperty("sspl_groups")
    private List<String> ssplGroups;

    @JsonProperty("has_issues")
    private Boolean hasIssues;

    /** sheet2_rows / sheet3_rows / sheet4_rows 等 */
    @JsonProperty("issue_counts")
    private Map<String, Integer> issueCounts;

    @JsonProperty("params")
    private Inventory909JobParams params;

    @JsonProperty("zip_name")
    private String zipName;

    @JsonProperty("warnings")
    private List<String> warnings;

    @JsonProperty("notes")
    private List<String> notes;

    @JsonProperty("errors")
    private List<Inventory909Error> errors;

    @JsonProperty("downloadable")
    private Boolean downloadable;

    @JsonProperty("download_url")
    private String downloadUrl;

    @JsonProperty("created_at")
    private String createdAt;

    @JsonProperty("updated_at")
    private String updatedAt;

    @JsonProperty("started_at")
    private String startedAt;

    @JsonProperty("finished_at")
    private String finishedAt;

    public String getJobId()
    {
        return jobId;
    }

    public void setJobId(String jobId)
    {
        this.jobId = jobId;
    }

    public String getStatus()
    {
        return status;
    }

    public void setStatus(String status)
    {
        this.status = status;
    }

    public String getPhase()
    {
        return phase;
    }

    public void setPhase(String phase)
    {
        this.phase = phase;
    }

    public List<Inventory909JobPhase> getPhases()
    {
        return phases;
    }

    public void setPhases(List<Inventory909JobPhase> phases)
    {
        this.phases = phases;
    }

    public Integer getAttempt()
    {
        return attempt;
    }

    public void setAttempt(Integer attempt)
    {
        this.attempt = attempt;
    }

    public String getPackageKind()
    {
        return packageKind;
    }

    public void setPackageKind(String packageKind)
    {
        this.packageKind = packageKind;
    }

    public List<String> getOutputs()
    {
        return outputs;
    }

    public void setOutputs(List<String> outputs)
    {
        this.outputs = outputs;
    }

    public List<String> getSsplGroups()
    {
        return ssplGroups;
    }

    public void setSsplGroups(List<String> ssplGroups)
    {
        this.ssplGroups = ssplGroups;
    }

    public Boolean getHasIssues()
    {
        return hasIssues;
    }

    public void setHasIssues(Boolean hasIssues)
    {
        this.hasIssues = hasIssues;
    }

    public Map<String, Integer> getIssueCounts()
    {
        return issueCounts;
    }

    public void setIssueCounts(Map<String, Integer> issueCounts)
    {
        this.issueCounts = issueCounts;
    }

    public Inventory909JobParams getParams()
    {
        return params;
    }

    public void setParams(Inventory909JobParams params)
    {
        this.params = params;
    }

    public String getZipName()
    {
        return zipName;
    }

    public void setZipName(String zipName)
    {
        this.zipName = zipName;
    }

    public List<String> getWarnings()
    {
        return warnings;
    }

    public void setWarnings(List<String> warnings)
    {
        this.warnings = warnings;
    }

    public List<String> getNotes()
    {
        return notes;
    }

    public void setNotes(List<String> notes)
    {
        this.notes = notes;
    }

    public List<Inventory909Error> getErrors()
    {
        return errors;
    }

    public void setErrors(List<Inventory909Error> errors)
    {
        this.errors = errors;
    }

    public Boolean getDownloadable()
    {
        return downloadable;
    }

    public void setDownloadable(Boolean downloadable)
    {
        this.downloadable = downloadable;
    }

    public String getDownloadUrl()
    {
        return downloadUrl;
    }

    public void setDownloadUrl(String downloadUrl)
    {
        this.downloadUrl = downloadUrl;
    }

    public String getCreatedAt()
    {
        return createdAt;
    }

    public void setCreatedAt(String createdAt)
    {
        this.createdAt = createdAt;
    }

    public String getUpdatedAt()
    {
        return updatedAt;
    }

    public void setUpdatedAt(String updatedAt)
    {
        this.updatedAt = updatedAt;
    }

    public String getStartedAt()
    {
        return startedAt;
    }

    public void setStartedAt(String startedAt)
    {
        this.startedAt = startedAt;
    }

    public String getFinishedAt()
    {
        return finishedAt;
    }

    public void setFinishedAt(String finishedAt)
    {
        this.finishedAt = finishedAt;
    }
}
