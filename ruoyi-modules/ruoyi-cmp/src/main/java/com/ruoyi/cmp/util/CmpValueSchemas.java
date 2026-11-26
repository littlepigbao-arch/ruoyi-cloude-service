package com.ruoyi.cmp.util;

/**
 * 属性值 JSON 的版本判定**单一定义点**（TASK-CMP-FILL-WORKSPACE-07 FW04）。
 *
 * <p>背景：判定散落在 {@code CmpRequirementUsageService}、{@code CmpRequirementOverviewService}、
 * {@code CmpAiFillService} 三处（都用 {@code contains("\"cmp-property-value-2\"")}）。
 * 保存值升级到 v3 后，任何一处漏改都会导致该处**完全不认新数据**——
 * 最严重的是占用服务：新保存行不参与占用计算 → 占用恒空 → 跨目标静默抢占。
 * 因此把判定收敛到这里，其余三处只能调用本类，不得再出现版本字面量。</p>
 *
 * <p>判定语义（与既有 contains 口径保持兼容）：</p>
 * <ul>
 *   <li>v3：包含 {@code "cmp-property-value-3"}</li>
 *   <li>v2：包含 {@code "cmp-property-value-2"}（既有测试夹具用 {@code "schema"} 键而非
 *       {@code schemaVersion}，contains 口径能同时容纳，故不改为解析判定）</li>
 *   <li>v1：包含 {@code "cmp-property-value-1"}</li>
 *   <li>其余（含 null / 空 / 无版本标记）：UNKNOWN</li>
 * </ul>
 *
 * <p><b>判定顺序必须先 v3 再 v2 再 v1</b>：v3 文本里不含 v2 字面量，但顺序写死的意义在于
 * 后续若引入 v4 时不会因为"前缀包含"关系误判，且测试用 v3 值断言"不得判成 V2"。</p>
 *
 * @author ruoyi
 */
public final class CmpValueSchemas
{
    /** v1（演示时代）：只读兼容，不再写入。 */
    public static final String V1 = "cmp-property-value-1";
    /** v2（正式条目 / 旧 B2 写入）：叶子条目、无 targetKind。 */
    public static final String V2 = "cmp-property-value-2";
    /** v3（填充工作台写入）：含 targetKind / sharedBlockIds / cleared。 */
    public static final String V3 = "cmp-property-value-3";
    /** 无法判定（null、空、缺版本标记、损坏 JSON 但文本仍可读）。 */
    public static final String UNKNOWN = "UNKNOWN";

    private CmpValueSchemas()
    {
    }

    /** 判定 value JSON 的版本；入参可为 null。 */
    public static String kindOf(String json)
    {
        if (json == null || json.trim().isEmpty())
        {
            return UNKNOWN;
        }
        if (json.contains("\"" + V3 + "\""))
        {
            return V3;
        }
        if (json.contains("\"" + V2 + "\""))
        {
            return V2;
        }
        if (json.contains("\"" + V1 + "\""))
        {
            return V1;
        }
        return UNKNOWN;
    }

    /** 是否为参与正式写入/占用的结构化值（v2 或 v3）；v1 与未知一律不参与。 */
    public static boolean isStructured(String json)
    {
        String kind = kindOf(json);
        return V2.equals(kind) || V3.equals(kind);
    }

    /** 是否为新工作台值（v3）。 */
    public static boolean isV3(String json)
    {
        return V3.equals(kindOf(json));
    }
}
