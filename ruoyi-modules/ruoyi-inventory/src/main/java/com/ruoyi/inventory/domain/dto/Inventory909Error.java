package com.ruoyi.inventory.domain.dto;

import java.util.Map;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 909 错误对象（契约 §3）：{"code","message","role","details"}。
 *
 * 上游 4xx 的 InventoryError 原样透传；Java 侧合成的错误使用同一形状。
 *
 * @author ruoyi
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.ALWAYS)
public class Inventory909Error
{
    @JsonProperty("code")
    private String code;

    @JsonProperty("message")
    private String message;

    @JsonProperty("role")
    private String role;

    @JsonProperty("details")
    private Map<String, Object> details;

    public Inventory909Error()
    {
    }

    public Inventory909Error(String code, String message, String role, Map<String, Object> details)
    {
        this.code = code;
        this.message = message;
        this.role = role;
        this.details = details;
    }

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

    public String getRole()
    {
        return role;
    }

    public void setRole(String role)
    {
        this.role = role;
    }

    public Map<String, Object> getDetails()
    {
        return details;
    }

    public void setDetails(Map<String, Object> details)
    {
        this.details = details;
    }
}
