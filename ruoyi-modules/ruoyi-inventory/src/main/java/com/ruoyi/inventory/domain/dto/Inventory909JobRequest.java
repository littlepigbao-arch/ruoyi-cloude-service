package com.ruoyi.inventory.domain.dto;

import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 909 POST /jobs 请求体（契约 §2.2）。
 *
 * files 的值是服务生成的 file_id，不是路径/对象键/URL；
 * owner 不在请求体里，操作者只取若依登录态。
 *
 * @author ruoyi
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Inventory909JobRequest
{
    /** 成果能力，非空且 ⊆ {sspl,mi,disposal,word} */
    @JsonProperty("outputs")
    private List<String> outputs;

    /** 选 sspl 时非空且 ⊆ {cpc,ideal} */
    @JsonProperty("sspl_groups")
    private List<String> ssplGroups;

    /** complete / partial / single */
    @JsonProperty("package_kind")
    private String packageKind;

    /** independent / linked（选了 disposal 时适用） */
    @JsonProperty("disposal_mode")
    private String disposalMode;

    /** SSPL 成果页名，如 SSPL(IDEAL) */
    @JsonProperty("sspl_result_sheet")
    private String ssplResultSheet;

    /** 编制参数 */
    @JsonProperty("params")
    private Inventory909JobParams params;

    /** 角色 → file_id */
    @JsonProperty("files")
    private Map<String, String> files;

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

    public String getPackageKind()
    {
        return packageKind;
    }

    public void setPackageKind(String packageKind)
    {
        this.packageKind = packageKind;
    }

    public String getDisposalMode()
    {
        return disposalMode;
    }

    public void setDisposalMode(String disposalMode)
    {
        this.disposalMode = disposalMode;
    }

    public String getSsplResultSheet()
    {
        return ssplResultSheet;
    }

    public void setSsplResultSheet(String ssplResultSheet)
    {
        this.ssplResultSheet = ssplResultSheet;
    }

    public Inventory909JobParams getParams()
    {
        return params;
    }

    public void setParams(Inventory909JobParams params)
    {
        this.params = params;
    }

    public Map<String, String> getFiles()
    {
        return files;
    }

    public void setFiles(Map<String, String> files)
    {
        this.files = files;
    }
}
