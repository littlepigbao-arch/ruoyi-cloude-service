package com.ruoyi.inventory.domain.dto;

import java.util.LinkedHashMap;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 909 统一错误体：{"error":{"code","message","role","details"}}（契约 §3）。
 *
 * @author ruoyi
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.ALWAYS)
public class Inventory909ErrorResponse
{
    @JsonProperty("error")
    private Inventory909Error error;

    public Inventory909ErrorResponse()
    {
    }

    public Inventory909ErrorResponse(Inventory909Error error)
    {
        this.error = error;
    }

    public Inventory909Error getError()
    {
        return error;
    }

    public void setError(Inventory909Error error)
    {
        this.error = error;
    }

    public static Inventory909ErrorResponse of(String code, String message, String role,
                                               Map<String, Object> details)
    {
        return new Inventory909ErrorResponse(new Inventory909Error(code, message, role,
                details == null ? new LinkedHashMap<String, Object>() : details));
    }
}
