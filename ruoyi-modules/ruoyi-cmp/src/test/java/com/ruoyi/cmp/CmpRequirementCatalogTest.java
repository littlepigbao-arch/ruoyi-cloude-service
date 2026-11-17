package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.JsonNode;
import com.ruoyi.cmp.service.CmpRequirementCatalog;
import junit.framework.TestCase;

import java.util.HashMap;
import java.util.Map;

/**
 * 正式条目目录（TASK-CMP-ITEMS-01 §4.2）——CI01/CI02 的目录侧判据。
 *
 * 断言真实运行资源：54 项 / 9 类 / 13 星号 / ID 连续 / 两个 A.5 独立 / A.7 为空 / 中英文齐全。
 */
public class CmpRequirementCatalogTest extends TestCase
{
    private CmpRequirementCatalog catalog;

    @Override
    protected void setUp()
    {
        catalog = new CmpRequirementCatalog();
    }

    /** CI01：总量与来源摘要。 */
    public void testCatalogTotals()
    {
        assertEquals("cmp-requirements-v1", catalog.version());
        assertEquals(54, catalog.items().size());
        assertEquals(9, catalog.groups().size());
        assertEquals(13, catalog.markedCount());
        assertEquals("原表 SHA 必须与任务书绑定值一致",
                "02388c72849c1b6b5bd7790a5e2ca3a08fa51a33f671b918d243e7b85d0ee9fb",
                catalog.sourceSha256());
    }

    /** CI01：propertyId 连续且唯一。 */
    public void testPropertyIdsAreContiguous()
    {
        for (int i = 0; i < 54; i++)
        {
            assertEquals(String.format("CMP-REQ-%04d", i + 1),
                    catalog.items().get(i).path("propertyId").asText());
        }
    }

    /** CI01：分组条目数等于固定值 [4,1,3,15,18,4,3,0,6]。 */
    public void testGroupItemCounts()
    {
        int[] expected = {4, 1, 3, 15, 18, 4, 3, 0, 6};
        Map<String, Integer> actual = new HashMap<>();
        for (JsonNode item : catalog.items())
        {
            actual.merge(item.path("groupId").asText(), 1, Integer::sum);
        }
        for (int i = 0; i < catalog.groups().size(); i++)
        {
            String gid = catalog.groups().get(i).path("groupId").asText();
            assertEquals("分组 " + gid + " 条目数", expected[i], (int) actual.getOrDefault(gid, 0));
        }
    }

    /** CI01：星号只作为 sourceMarked 保留（13 项），且与条目布尔值一致。 */
    public void testSourceMarkedCount()
    {
        int marked = 0;
        for (JsonNode item : catalog.items())
        {
            assertTrue(item.path("sourceMarked").isBoolean());
            if (item.path("sourceMarked").asBoolean())
            {
                marked++;
            }
        }
        assertEquals(13, marked);
    }

    /** CI02：两个 A.5 必须是不同 groupId，且都可查到。 */
    public void testTwoA5GroupsAreDistinct()
    {
        int a5 = 0;
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (JsonNode g : catalog.groups())
        {
            if ("A.5".equals(g.path("sourceCode").asText()))
            {
                a5++;
                ids.add(g.path("groupId").asText());
            }
        }
        assertEquals(2, a5);
        assertEquals(2, ids.size());
        assertTrue(ids.contains("CMP-G05"));
        assertTrue(ids.contains("CMP-G06"));
    }

    /** CI02：A.7(CMP-G08) 无具体条目，不得伪造。 */
    public void testA7HasNoItems()
    {
        for (JsonNode item : catalog.items())
        {
            assertNotSame("CMP-G08 不应包含任何条目",
                    "CMP-G08", item.path("groupId").asText());
        }
        JsonNode g08 = null;
        for (JsonNode g : catalog.groups())
        {
            if ("CMP-G08".equals(g.path("groupId").asText()))
            {
                g08 = g;
            }
        }
        assertNotNull("CMP-G08 分组必须存在（显示为空分类）", g08);
        assertEquals(0, g08.path("itemCount").asInt(-1));
    }

    /** CI01：中英文齐全。 */
    public void testBilingualComplete()
    {
        for (JsonNode item : catalog.items())
        {
            assertFalse(item.path("labelZh").asText("").trim().isEmpty());
            assertFalse(item.path("labelEn").asText("").trim().isEmpty());
        }
    }

    /** 任务书示例：CMP-REQ-0010 = 产品标识号编号规则，属于 G04。 */
    public void testKnownItemMatchesTaskBook()
    {
        JsonNode item = catalog.find("CMP-REQ-0010");
        assertNotNull(item);
        assertEquals("CMP-G04", item.path("groupId").asText());
        assertTrue(item.path("labelZh").asText().startsWith("产品标识号编号规则"));
        assertTrue(item.path("sourceMarked").asBoolean());
    }

    /** 未知 ID 必须查不到（调用方据此 422）。 */
    public void testUnknownIdNotFound()
    {
        assertFalse(catalog.contains("CMP-REQ-0099"));
        assertFalse(catalog.contains("BO-DEMO-1"));
        assertFalse(catalog.contains(null));
        assertNull(catalog.find("CMP-REQ-0055"));
    }

    /** 目录响应不含文档业务对象 ID。 */
    public void testDescribeHasNoBusinessObjectId()
    {
        String json = catalog.describe().toString();
        assertFalse(json.contains("businessObjectId"));
        assertEquals(9, catalog.describe().path("groups").size());
        assertEquals(54, catalog.describe().path("items").size());
    }

    /** requirement 快照由服务端填写，字段完整。 */
    public void testRequirementSnapshotIsServerFilled()
    {
        JsonNode snap = catalog.requirementSnapshot("CMP-REQ-0010");
        assertNotNull(snap);
        assertEquals("cmp-requirements-v1", snap.path("catalogVersion").asText());
        assertEquals("CMP-G04", snap.path("groupId").asText());
        assertEquals("CMP-REQ-0010", snap.path("propertyId").asText());
        assertTrue(snap.path("sourceMarked").asBoolean());
        assertEquals(catalog.sourceSha256(), snap.path("sourceSha256").asText());
        assertNull("未知条目不得生成快照", catalog.requirementSnapshot("CMP-REQ-0099"));
    }
}
