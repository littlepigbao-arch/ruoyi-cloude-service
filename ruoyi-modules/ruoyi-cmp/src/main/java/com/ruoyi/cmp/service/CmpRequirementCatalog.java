package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.util.CanonicalJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 正式提取条目目录（TASK-CMP-ITEMS-01 §4.2）——**后端单源加载**。
 *
 * 目录来自 classpath 资源 {@code cmp/requirement-items-v1.json}，一次性加载并做完整结构校验；
 * 校验失败即抛错并在启动期暴露，**绝不回落到演示属性或空目录**。
 * 前端不再维护第二份 54 项常量。
 *
 * 星号仅作为 {@code sourceMarked} 保留，不推导必填/评分/审查结论。
 *
 * @author ruoyi
 */
@Service
public class CmpRequirementCatalog
{
    private static final Logger log = LoggerFactory.getLogger(CmpRequirementCatalog.class);

    public static final String RESOURCE = "cmp/requirement-items-v1.json";
    public static final String CATALOG_VERSION = "cmp-requirements-v1";
    /** V1.1：写入目标收敛为 9 个 A. 顶层大类，协议版本随之升级。 */
    public static final String FILL_CONTRACT_VERSION = "cmp-fill-workspace-v2";
    /** 小类目标被拒绝写入（HTTP 422）；两个入口共用同一码。 */
    public static final String FILL_TARGET_NOT_GROUP = "FILL_TARGET_NOT_GROUP";
    /** 任务书固定的 9 类条目数（按原表顺序）。 */
    private static final int[] EXPECTED_GROUP_COUNTS = {4, 1, 3, 15, 18, 4, 3, 0, 6};
    private static final int EXPECTED_ITEMS = 54;
    private static final int EXPECTED_MARKED = 13;
    /** 原表实算 SHA-256（任务书 §2.1 绑定值）。 */
    private static final String EXPECTED_SOURCE_SHA =
            "02388c72849c1b6b5bd7790a5e2ca3a08fa51a33f671b918d243e7b85d0ee9fb";

    private final ObjectNode root;
    private final List<JsonNode> groups;
    private final List<JsonNode> items;
    private final Map<String, JsonNode> byPropertyId;
    private final Map<String, List<JsonNode>> byGroupId;
    private final String sourceSha256;

    public CmpRequirementCatalog()
    {
        this.root = load();
        this.groups = immutableList(root.path("groups"));
        this.items = immutableList(root.path("items"));
        Map<String, JsonNode> index = new HashMap<>();
        Map<String, List<JsonNode>> grouped = new HashMap<>();
        for (JsonNode item : items)
        {
            index.put(item.path("propertyId").asText(), item);
            grouped.computeIfAbsent(item.path("groupId").asText(), k -> new ArrayList<>()).add(item);
        }
        this.byPropertyId = Collections.unmodifiableMap(index);
        this.byGroupId = Collections.unmodifiableMap(grouped);
        this.sourceSha256 = root.path("source").path("sha256").asText("");
        validate();
        log.info("CMP 正式条目目录已加载 version={} groups={} items={} marked={}",
                version(), groups.size(), items.size(), markedCount());
    }

    // ---------------------------------------------------------------- 加载与校验

    private static ObjectNode load()
    {
        try (InputStream in = new ClassPathResource(RESOURCE).getInputStream())
        {
            // JDK 8：InputStream 无 readAllBytes()，用缓冲流读取
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) != -1)
            {
                buffer.write(chunk, 0, read);
            }
            String text = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            JsonNode node = CanonicalJson.parseObject(text);
            if (!(node instanceof ObjectNode))
            {
                throw new IllegalStateException("CMP 条目目录根必须是 JSON 对象");
            }
            return (ObjectNode) node;
        }
        catch (Exception e)
        {
            // 目录缺失/不可读 → 启动期失败，不回落任何默认值
            throw new IllegalStateException("CMP 条目目录加载失败：" + RESOURCE, e);
        }
    }

    private static List<JsonNode> immutableList(JsonNode array)
    {
        List<JsonNode> out = new ArrayList<>();
        if (array != null && array.isArray())
        {
            array.forEach(out::add);
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * 结构校验：任一项不满足即抛错（启动期 fail-fast，拒绝提供正式写入）。
     */
    void validate()
    {
        require(root.path("catalogVersion").asText("").equals(CATALOG_VERSION),
                "catalogVersion 必须为 " + CATALOG_VERSION);
        require(EXPECTED_SOURCE_SHA.equals(root.path("source").path("sha256").asText("")),
                "source.sha256 与任务书绑定值不一致（原表可能被改动）");
        require(groups.size() == 9, "分组数必须为 9（实际 " + groups.size() + "）");
        require(items.size() == EXPECTED_ITEMS, "条目数必须为 54（实际 " + items.size() + "）");

        // 分组：ID 唯一、条目数与固定值一致、G08(A.7) 必须为 0
        Set<String> groupIds = new HashSet<>();
        for (int i = 0; i < groups.size(); i++)
        {
            JsonNode g = groups.get(i);
            String gid = g.path("groupId").asText("");
            require(!gid.isEmpty() && groupIds.add(gid), "分组 ID 重复或为空：" + gid);
            require(g.path("labelZh").asText("").trim().length() > 0, "分组缺 labelZh：" + gid);
            require(g.path("labelEn").asText("").trim().length() > 0, "分组缺 labelEn：" + gid);
            require(g.path("itemCount").asInt(-1) == EXPECTED_GROUP_COUNTS[i],
                    "分组 " + gid + " 声明条目数与固定值不一致");
        }
        // 两个 A.5 必须使用不同 groupId（原表 A.5 出现两次）
        int a5 = 0;
        Set<String> a5Ids = new HashSet<>();
        for (JsonNode g : groups)
        {
            if ("A.5".equals(g.path("sourceCode").asText()))
            {
                a5++;
                a5Ids.add(g.path("groupId").asText());
            }
        }
        require(a5 == 2 && a5Ids.size() == 2, "两个 A.5 必须存在且 groupId 不同");

        // 条目：propertyId 连续 0001-0054、group 归属有效、中英文非空、实际条数与声明一致
        Set<String> seen = new HashSet<>();
        Map<String, Integer> actualByGroup = new HashMap<>();
        for (int i = 0; i < items.size(); i++)
        {
            JsonNode it = items.get(i);
            String pid = it.path("propertyId").asText("");
            require(pid.equals(String.format("CMP-REQ-%04d", i + 1)),
                    "propertyId 必须连贯为 CMP-REQ-0001..0054（第 " + (i + 1) + " 项为 " + pid + "）");
            require(seen.add(pid), "propertyId 重复：" + pid);
            String gid = it.path("groupId").asText("");
            require(groupIds.contains(gid), "条目 " + pid + " 的 groupId 不在分组表中：" + gid);
            require(it.path("labelZh").asText("").trim().length() > 0, "条目缺 labelZh：" + pid);
            require(it.path("labelEn").asText("").trim().length() > 0, "条目缺 labelEn：" + pid);
            require(it.path("sourceMarked").isBoolean(), "条目 sourceMarked 必须为布尔：" + pid);
            actualByGroup.merge(gid, 1, Integer::sum);
        }
        for (JsonNode g : groups)
        {
            String gid = g.path("groupId").asText();
            require(actualByGroup.getOrDefault(gid, 0) == g.path("itemCount").asInt(-1),
                    "分组 " + gid + " 实际条目数与声明不一致");
        }
        require(markedCount() == EXPECTED_MARKED,
                "sourceMarked 计数必须为 13（实际 " + markedCount() + "）");
        require(byGroupId.getOrDefault("CMP-G08", Collections.<JsonNode>emptyList()).isEmpty(),
                "CMP-G08(A.7) 原表未列具体条目，不得伪造条目");
    }

    private static void require(boolean condition, String message)
    {
        if (!condition)
        {
            throw new IllegalStateException("CMP 条目目录校验失败：" + message);
        }
    }

    // ---------------------------------------------------------------- 查询

    public String version()
    {
        return root.path("catalogVersion").asText();
    }

    public String sourceSha256()
    {
        return sourceSha256;
    }

    public int markedCount()
    {
        int count = 0;
        for (JsonNode item : items)
        {
            if (item.path("sourceMarked").asBoolean(false))
            {
                count++;
            }
        }
        return count;
    }

    public List<JsonNode> groups()
    {
        return groups;
    }

    public List<JsonNode> items()
    {
        return items;
    }

    /**
     * 目录内**叶子条目**；未知 ID（含大类 {@code CMP-Gxx}）返回 null。
     *
     * <p>FW03：大类目标是新能力，但**不能**混进本方法——旧 B2/preview 的合法性校验与
     * 快照语义都以"54 个正式条目"为前提。大类请用 {@link #findTarget(String)}。</p>
     */
    public JsonNode find(String propertyId)
    {
        return propertyId == null ? null : byPropertyId.get(propertyId);
    }

    public boolean contains(String propertyId)
    {
        return find(propertyId) != null;
    }

    // ------------------------------------------------------------ 填充目标（FW03）

    /** 目标类型：大类（正式目录分组）。 */
    public static final String TARGET_KIND_GROUP = "GROUP";
    /** 目标类型：叶子（正式条目）。 */
    public static final String TARGET_KIND_ITEM = "ITEM";

    /**
     * 可写填充目标（V1.1 §3.1）：**仅 9 个 A. 顶层大类**。
     *
     * <p>小类（{@code CMP-REQ-*}）只用于归类说明与历史回查，不是写入目标；
     * 写入前应先经 {@link #requireWritableFillTarget(String)} 得到明确业务错误。</p>
     */
    public JsonNode fillTarget(String propertyId)
    {
        return groupTarget(propertyId);
    }

    public boolean isWritableFillTarget(String propertyId)
    {
        return groupTarget(propertyId) != null;
    }

    /**
     * 写入目标校验（工作台与旧逐条入口**同一执行点**）。
     *
     * @return 大类目标节点（已带 {@code targetKind=GROUP}）
     * @throws CmpException 小类 → {@code FILL_TARGET_NOT_GROUP}（422）；
     *                      未知 → {@code REQUIREMENT_UNKNOWN}（422）
     */
    public JsonNode requireWritableFillTarget(String propertyId) throws CmpException
    {
        JsonNode group = groupTarget(propertyId);
        if (group != null)
        {
            return findTarget(propertyId);
        }
        if (find(propertyId) != null)
        {
            throw CmpException.unprocessable(FILL_TARGET_NOT_GROUP,
                    "小类 " + propertyId + " 只用于归类说明与历史回查，不能作为写入目标；请写入其所属大类");
        }
        throw CmpException.unprocessable("REQUIREMENT_UNKNOWN", "目录中不存在该目标: " + propertyId);
    }

    /** 按目标 ID 查大类分组；不是大类返回 null。 */
    public JsonNode groupTarget(String propertyId)
    {
        if (propertyId == null)
        {
            return null;
        }
        for (JsonNode group : groups)
        {
            if (propertyId.equals(group.path("groupId").asText()))
            {
                return group;
            }
        }
        return null;
    }

    /**
     * 解析填充目标：叶子优先（{@code CMP-REQ-*}），其次大类（{@code CMP-G*}）；未知返回 null。
     *
     * <p>两者前缀空间不相交，因此结果唯一。返回节点统一带 {@code propertyId} 与
     * {@code targetKind}（叶子为 ITEM，大类为 GROUP），供上层直接使用，**不需要**
     * 再自行判断类型。</p>
     */
    public JsonNode findTarget(String propertyId)
    {
        if (propertyId == null || propertyId.trim().isEmpty())
        {
            return null;
        }
        JsonNode leaf = byPropertyId.get(propertyId);
        if (leaf != null)
        {
            ObjectNode item = leaf.deepCopy();
            item.put("targetKind", TARGET_KIND_ITEM);
            return item;
        }
        JsonNode group = groupTarget(propertyId);
        if (group != null)
        {
            ObjectNode target = group.deepCopy();
            target.put("propertyId", propertyId);
            target.put("targetKind", TARGET_KIND_GROUP);
            // 大类本身不携带星号语义：星号只属于原表 54 个条目
            target.put("sourceMarked", false);
            return target;
        }
        return null;
    }

    public boolean containsTarget(String propertyId)
    {
        return findTarget(propertyId) != null;
    }

    /**
     * 全部可写填充目标（V1.1）：**仅 9 个顶层大类**，按目录顺序。
     *
     * <p>54 个小类不再是目标；它们通过 {@link #items()} 作为大类的归类说明与历史回查入口
     * 返回，且不出现在 {@code fillTargets}。</p>
     */
    public List<JsonNode> fillTargets()
    {
        List<JsonNode> targets = new ArrayList<>();
        for (JsonNode group : groups)
        {
            targets.add(findTarget(group.path("groupId").asText()));
        }
        return targets;
    }

    /**
     * 目录全部节点（9 大类 + 54 小类），**只读**用途：目录说明、历史回查、formalTree 展示。
     * 不得作为写入目标集合使用。
     */
    public List<JsonNode> allTargets()
    {
        List<JsonNode> targets = new ArrayList<>();
        for (JsonNode group : groups)
        {
            targets.add(findTarget(group.path("groupId").asText()));
        }
        for (JsonNode item : items)
        {
            targets.add(findTarget(item.path("propertyId").asText()));
        }
        return targets;
    }

    /** 全部可写目标 ID（9 个），供契约与前端做写入白名单。 */
    public List<String> writableTargetIds()
    {
        List<String> ids = new ArrayList<>();
        for (JsonNode group : groups)
        {
            ids.add(group.path("groupId").asText());
        }
        return ids;
    }

    /**
     * 填充目标快照（写入 v3 的 {@code requirement} 字段）——**服务端生成，不信任前端**。
     *
     * <p>与 {@link #requirementSnapshot(String)} 的区别：本方法接受大类目标，并按目标类型
     * 填不同字段；叶子快照保持 v2 形状并追加 {@code targetKind}。未知目标返回 null。</p>
     */
    public ObjectNode fillTargetSnapshot(String propertyId)
    {
        JsonNode target = findTarget(propertyId);
        if (target == null)
        {
            return null;
        }
        ObjectNode out = CanonicalJson.obj();
        out.put("catalogVersion", version());
        out.put("propertyId", target.path("propertyId").asText());
        out.put("targetKind", target.path("targetKind").asText());
        out.put("groupId", target.path("groupId").asText());
        out.put("labelZh", target.path("labelZh").asText());
        out.put("labelEn", target.path("labelEn").asText());
        out.put("sourceCode", target.path("sourceCode").asText(""));
        out.put("sourceMarked", target.path("sourceMarked").asBoolean(false));
        out.put("sourceSha256", sourceSha256);
        out.put("itemCount", target.path("itemCount").asInt(0));
        return out;
    }

    /**
     * 完整目录响应（GET /requirement-catalog）。**不含**文档业务对象 ID。
     */
    public ObjectNode describe()
    {
        ObjectNode out = CanonicalJson.obj();
        out.put("catalogVersion", version());
        ObjectNode source = CanonicalJson.obj();
        JsonNode src = root.path("source");
        source.put("file", src.path("file").asText(""));
        source.put("format", src.path("format").asText(""));
        source.put("sha256", src.path("sha256").asText(""));
        source.put("recordNumbering", src.path("recordNumbering").asText(""));
        out.set("source", source);
        out.put("groupCount", groups.size());
        out.put("itemCount", items.size());
        out.put("sourceMarkedCount", markedCount());
        out.set("groups", root.path("groups").deepCopy());
        out.set("items", root.path("items").deepCopy());
        // V1.1：fillTargets 只含 9 个 A. 大类；54 小类仅出现在 items（归类说明/历史回查）
        out.set("fillTargets", CanonicalJson.mapper().valueToTree(fillTargets()));
        out.put("fillContractVersion", FILL_CONTRACT_VERSION);
        out.put("writableTargetCount", groups.size());
        return out;
    }

    /**
     * 服务端填写的条目快照（写入 v2 的 requirement 字段），不信任前端传来的任何标题。
     */
    public ObjectNode requirementSnapshot(String propertyId)
    {
        JsonNode item = find(propertyId);
        if (item == null)
        {
            return null;
        }
        ObjectNode out = CanonicalJson.obj();
        out.put("catalogVersion", version());
        out.put("groupId", item.path("groupId").asText());
        out.put("propertyId", item.path("propertyId").asText());
        out.put("labelZh", item.path("labelZh").asText());
        out.put("labelEn", item.path("labelEn").asText());
        out.put("sourceMarked", item.path("sourceMarked").asBoolean(false));
        out.put("sourceSha256", sourceSha256);
        return out;
    }
}
