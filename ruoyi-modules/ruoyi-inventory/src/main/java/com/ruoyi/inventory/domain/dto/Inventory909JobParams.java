package com.ruoyi.inventory.domain.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 909 编制参数（契约 §2.2）：msn 前导零保留、eff 为空保持为空，不在 Java 层做规范化。
 *
 * @author ruoyi
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Inventory909JobParams
{
    @JsonProperty("file_no")
    private String fileNo;

    @JsonProperty("version")
    private String version;

    @JsonProperty("msn")
    private String msn;

    @JsonProperty("eff")
    private String eff;

    @JsonProperty("config_as_of")
    private String configAsOf;

    public String getFileNo()
    {
        return fileNo;
    }

    public void setFileNo(String fileNo)
    {
        this.fileNo = fileNo;
    }

    public String getVersion()
    {
        return version;
    }

    public void setVersion(String version)
    {
        this.version = version;
    }

    public String getMsn()
    {
        return msn;
    }

    public void setMsn(String msn)
    {
        this.msn = msn;
    }

    public String getEff()
    {
        return eff;
    }

    public void setEff(String eff)
    {
        this.eff = eff;
    }

    public String getConfigAsOf()
    {
        return configAsOf;
    }

    public void setConfigAsOf(String configAsOf)
    {
        this.configAsOf = configAsOf;
    }
}
